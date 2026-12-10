import os
import json
import io
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch


class SliceSevenPrePushTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name) / "repo"
        self.root.mkdir()
        home = Path(self.temporary.name) / "home"
        home.mkdir()
        self.env = dict(
            os.environ, HOME=str(home), GIT_CONFIG_GLOBAL=os.devnull,
            GIT_CONFIG_SYSTEM=os.devnull, GIT_CONFIG_NOSYSTEM="1",
            PYTHONDONTWRITEBYTECODE="1",
        )
        self.git("init", "-q", "-b", "fixture")
        self.git("config", "user.name", "Fixture Builder")
        self.git("config", "user.email", "123+fixture@users.noreply.github.com")
        self.git("commit", "--allow-empty", "-qm", "chore: fixture root")
        self.root_sha = self.git("rev-parse", "HEAD").stdout.decode().strip()

    def tearDown(self):
        self.temporary.cleanup()

    def git(self, *args, input=None):
        result = subprocess.run(
            ["git", *args], cwd=self.root, env=self.env, input=input,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        self.assertEqual(result.returncode, 0, result.stderr.decode("utf-8", "replace"))
        return result

    def commit_tree(self, path, content, parent, message=b"chore: fixture change\n", email="123+fixture@users.noreply.github.com"):
        blob = self.git("hash-object", "-w", "--stdin", input=content).stdout.decode().strip()
        parts = path.split("/")
        for directory in reversed(parts[:-1]):
            entry = f"100644 blob {blob}\t{parts[-1]}\n" if not blob.startswith("tree:") else f"040000 tree {blob[5:]}\t{parts[-1]}\n"
            blob = "tree:" + self.git("mktree", input=entry.encode()).stdout.decode().strip()
            parts.pop()
        entry = f"100644 blob {blob}\t{parts[-1]}\n" if not blob.startswith("tree:") else f"040000 tree {blob[5:]}\t{parts[-1]}\n"
        tree = self.git("mktree", input=entry.encode()).stdout.decode().strip()
        env = dict(self.env, GIT_AUTHOR_NAME="Fixture Builder", GIT_COMMITTER_NAME="Fixture Builder",
                   GIT_AUTHOR_EMAIL=email, GIT_COMMITTER_EMAIL=email)
        return subprocess.run(
            ["git", "commit-tree", tree, "-p", parent], cwd=self.root, env=env,
            input=message, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True,
        ).stdout.decode().strip()

    def enrollment(self, boundary=None):
        return {
            "fork_url": "https://tv.example/fork.git",
            "protected_ref": "refs/heads/lan-mobile-control",
            "audited_boundary": boundary or self.root_sha,
            "private_terms": ["fixture-private-term"],
            "public_ident_names": ["Fixture Builder"],
            "trusted_bot_names": [],
            "trusted_bot_emails": [],
        }

    def run_checker(self, *args, input=b""):
        checker = Path(__file__).resolve().parents[3] / "tools/guardrails/check.py"
        return subprocess.run(
            [sys.executable, str(checker), *args], cwd=self.root, env=self.env, input=input,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )

    def test_prepush_wrong_remote(self):
        from tools.guardrails.prepush import PushPolicyError, validate_push_destination

        with self.assertRaises(PushPolicyError):
            validate_push_destination("https://tv.example/wrong.git", "https://tv.example/fork.git")

    def test_prepush_ref_name_leak(self):
        from tools.guardrails.prepush import check_ref_names

        private_ip = ".".join(("10", "41", "52", "63"))
        self.assertIn("P_IP", check_ref_names("refs/heads/tvlink/" + private_ip, "refs/heads/main"))

    def test_prepush_protected_non_ff_refused(self):
        from tools.guardrails.prepush import protected_update_is_fast_forward

        old = self.root_sha
        new = self.git("commit-tree", self.git("rev-parse", "HEAD^{tree}").stdout.strip(), "-p", old,
                       input=b"chore: descendant\n").stdout.decode().strip()
        other = self.git("commit-tree", self.git("rev-parse", "HEAD^{tree}").stdout.strip(),
                         input=b"chore: replacement\n").stdout.decode().strip()
        self.assertTrue(protected_update_is_fast_forward(self.root, old, new))
        self.assertFalse(protected_update_is_fast_forward(self.root, old, other))

    def test_prepush_parses_all_ref_records(self):
        from tools.guardrails.prepush import parse_ref_records

        raw = f"refs/heads/a {self.root_sha} refs/heads/a {self.root_sha}\n".encode()
        self.assertEqual(len(parse_ref_records(raw)), 1)

    def test_prepush_requires_strict_enrollment(self):
        from tools.guardrails.prepush import PushPolicyError, validate_enrollment

        with self.assertRaises(PushPolicyError):
            validate_enrollment(self.root, {"private_terms": ["fixture-private-term"]})

    def test_prepush_enrollment_accepts_scp_ssh_url(self):
        from tools.guardrails.prepush import validate_enrollment

        enrollment = self.enrollment()
        enrollment["fork_url"] = "git@tv.example:fixture/fork.git"
        self.assertEqual(validate_enrollment(self.root, enrollment), enrollment)

    def test_prepush_cli_requires_enrollment(self):
        result = self.run_checker("pre-push", "fixture", "https://tv.example/fork.git")
        self.assertEqual(result.returncode, 2)
        self.assertIn(b"E_TERMS count=1", result.stderr)

    def test_staged_missing_enrollment_fails_closed_outside_bootstrap(self):
        self.git("config", "remote.upstream.url", "https://github.com/recloudstream/cloudstream.git")
        self.git("update-ref", "refs/remotes/upstream/master", self.root_sha)

        normal = self.run_checker("staged")
        self.assertEqual(normal.returncode, 2)
        self.assertEqual(normal.stderr, b"E_TERMS count=1\n")

        self.git("config", "tvlink.bootstrap", "true")
        bootstrap = self.run_checker("staged")
        self.assertEqual(bootstrap.returncode, 0, bootstrap.stderr.decode("utf-8", "replace"))

    def test_prepush_checks_recorded_git_identity(self):
        from tools.guardrails.prepush import RefUpdate, audit_push_updates

        commit = self.commit_tree("tools/identity.txt", b"clean fixture\n", self.root_sha,
                                  email="fixture@tv.example")
        update = RefUpdate("refs/heads/topic", commit, "refs/heads/tvlink/topic", "0" * 40)
        self.assertIn("P_IDENT", audit_push_updates(self.root, (update,), self.enrollment(), self.root_sha))

    def test_prepush_blocks_no_verify_commit(self):
        from tools.guardrails.prepush import RefUpdate, audit_push_updates

        private_ip = ".".join(("10", "71", "82", "93"))
        commit = self.commit_tree("tools/fixture.txt", f"endpoint {private_ip}\n".encode(), self.root_sha)
        update = RefUpdate("refs/heads/topic", commit, "refs/heads/tvlink/topic", "0" * 40)
        self.assertIn("P_IP", audit_push_updates(self.root, (update,), self.enrollment(), self.root_sha))

    def test_prepush_blocks_rebased_commit(self):
        from tools.guardrails.prepush import RefUpdate, audit_push_updates

        private_ip = ".".join(("10", "81", "92", "103"))
        introduced = self.commit_tree("tools/history.txt", f"endpoint {private_ip}\n".encode(), self.root_sha)
        cleaned = self.commit_tree("tools/history.txt", b"clean endpoint\n", introduced)
        update = RefUpdate("refs/heads/tvlink/task", cleaned, "refs/heads/tvlink/task", self.root_sha)
        self.assertIn("P_IP", audit_push_updates(self.root, (update,), self.enrollment(), self.root_sha))

    def test_prepush_checks_all_refs_and_history(self):
        from tools.guardrails.prepush import RefUpdate, audit_push_updates

        clean = self.commit_tree("tools/clean.txt", b"clean fixture\n", self.root_sha)
        private_ip = ".".join(("10", "91", "102", "113"))
        hidden = self.commit_tree("tools/hidden.txt", f"endpoint {private_ip}\n".encode(), self.root_sha)
        clean_tip = self.commit_tree("tools/clean.txt", b"clean final\n", clean)
        hidden_tip = self.commit_tree("tools/hidden.txt", b"removed\n", hidden)
        updates = (
            RefUpdate("refs/heads/main", clean_tip, "refs/heads/lan-mobile-control", "0" * 40),
            RefUpdate("refs/heads/topic", hidden_tip, "refs/heads/tvlink/topic", "0" * 40),
        )
        self.assertIn("P_IP", audit_push_updates(self.root, updates, self.enrollment(), self.root_sha))

    def test_prepush_task_branch_rebase_rescanned(self):
        from tools.guardrails.prepush import RefUpdate, audit_push_updates

        private_ip = ".".join(("10", "101", "112", "123"))
        old = self.commit_tree("tools/task-history.txt", b"old clean branch\n", self.root_sha)
        introduced = self.commit_tree("tools/task-history.txt", f"endpoint {private_ip}\n".encode(), self.root_sha)
        rebased = self.commit_tree("tools/task-history.txt", b"clean replacement\n", introduced)
        update = RefUpdate("refs/heads/tvlink/task", rebased, "refs/heads/tvlink/task", old)
        self.assertIn("P_IP", audit_push_updates(self.root, (update,), self.enrollment(), self.root_sha))

    def make_bare_destination(self, old_sha):
        destination = Path(self.temporary.name) / "fixture-destination.git"
        subprocess.run(["git", "init", "--bare", "-q", str(destination)], env=self.env, check=True)
        self.git("push", str(destination), f"{old_sha}:refs/heads/lan-mobile-control")
        return destination

    def test_prepush_remediation_exact_lease(self):
        from tools.guardrails.prepush import (
            PushPolicyError, remediation_confirmation, remediate_push,
        )

        old = self.commit_tree("tools/old.txt", b"old fixture\n", self.root_sha)
        replacement = self.commit_tree("tools/replacement.txt", b"new fixture\n", self.root_sha)
        destination = self.make_bare_destination(old)
        url = destination.as_uri()
        confirmation = remediation_confirmation(url, "refs/heads/lan-mobile-control", old, replacement)
        with patch("tools.guardrails.prepush.validate_push_destination"):
            with self.assertRaises(PushPolicyError):
                remediate_push(self.root, url, "refs/heads/lan-mobile-control", self.root_sha,
                               replacement, remediation_confirmation(url, "refs/heads/lan-mobile-control", self.root_sha, replacement),
                               self.enrollment(), self.root_sha)
            remediate_push(self.root, url, "refs/heads/lan-mobile-control", old, replacement,
                           confirmation, self.enrollment(), self.root_sha)
        actual = self.git("ls-remote", url, "refs/heads/lan-mobile-control").stdout.decode().split()[0]
        self.assertEqual(actual, replacement)

    def test_prepush_remediation_rescans_history(self):
        from tools.guardrails.prepush import (
            PushPolicyError, remediation_confirmation, remediate_push,
        )

        old = self.commit_tree("tools/old.txt", b"old fixture\n", self.root_sha)
        private_ip = ".".join(("10", "121", "132", "143"))
        introduced = self.commit_tree("tools/recorded.txt", f"endpoint {private_ip}\n".encode(), self.root_sha)
        replacement = self.commit_tree("tools/recorded.txt", b"clean endpoint\n", introduced)
        destination = self.make_bare_destination(old)
        url = destination.as_uri()
        confirmation = remediation_confirmation(url, "refs/heads/lan-mobile-control", old, replacement)
        with patch("tools.guardrails.prepush.validate_push_destination"):
            with self.assertRaisesRegex(PushPolicyError, "P_IP"):
                remediate_push(self.root, url, "refs/heads/lan-mobile-control", old, replacement,
                               confirmation, self.enrollment(), self.root_sha)
        actual = self.git("ls-remote", url, "refs/heads/lan-mobile-control").stdout.decode().split()[0]
        self.assertEqual(actual, old)

    def test_prepush_forged_environment_cannot_authorize_protected_rewrite(self):
        import sys

        from tools.guardrails.prepush import RefUpdate

        tree = self.git("rev-parse", "HEAD^{tree}").stdout.decode().strip()
        old = self.git("commit-tree", tree, "-p", self.root_sha,
                       input=b"chore: prior protected tip\n").stdout.decode().strip()
        replacement = self.git("commit-tree", tree, "-p", self.root_sha,
                               input=b"chore: replacement protected tip\n").stdout.decode().strip()
        destination = "https://tv.example/fork.git"
        info = Path(self.git("rev-parse", "--git-path", "info").stdout.decode().strip())
        if not info.is_absolute():
            info = self.root / info
        info.mkdir(parents=True, exist_ok=True)
        enrollment = self.enrollment()
        (info / "tvlink-enrollment.json").write_text(json.dumps(enrollment), encoding="utf-8")
        update = RefUpdate("refs/heads/replacement", replacement,
                           "refs/heads/lan-mobile-control", old)
        records = (f"{update.local_ref} {update.local_sha} {update.remote_ref} {update.remote_sha}\n").encode()
        forged = json.dumps({
            "destination": destination, "ref": update.remote_ref,
            "old": update.remote_sha, "new": update.local_sha,
        })
        guardrail_dir = str(Path(__file__).resolve().parents[1])
        sys.path.insert(0, guardrail_dir)
        import check as check_entry
        import prepush

        old_cwd = os.getcwd()
        stderr, stdout = io.StringIO(), io.StringIO()
        try:
            os.chdir(self.root)
            with patch("prepush.fetch_upstream_snapshot", return_value=self.root_sha), \
                    patch.dict(os.environ, {"TVLINK_REMEDIATION_AUTH": forged}), \
                    patch("sys.stdin", io.TextIOWrapper(io.BytesIO(records))), redirect_stderr(stderr), redirect_stdout(stdout):
                result = check_entry.main(["pre-push", "fixture", destination])
        finally:
            os.chdir(old_cwd)
        self.assertEqual(result, 1)
        self.assertEqual(stderr.getvalue(), "P_NON_FF count=1\n")

    def test_prepush_remediation_uses_private_one_time_authorization(self):
        from tools.guardrails.prepush import (
            PushPolicyError, remediation_confirmation, remediate_push,
        )

        old = self.commit_tree("tools/old.txt", b"old fixture\n", self.root_sha)
        replacement = self.commit_tree("tools/replacement.txt", b"new fixture\n", self.root_sha)
        destination = self.make_bare_destination(old)
        url = destination.as_uri()
        marker = Path(self.temporary.name) / "hook-result"
        guardrail_dir = str(Path(__file__).resolve().parents[1])
        hook_dir = Path(self.git("rev-parse", "--git-path", "hooks").stdout.decode().strip())
        if not hook_dir.is_absolute():
            hook_dir = self.root / hook_dir
        hook_dir.mkdir(parents=True, exist_ok=True)
        hook = hook_dir / "pre-push"
        hook.write_text(
            "#!/usr/bin/env python3\n"
            "import glob, json, os, stat, sys\n"
            f"sys.path.insert(0, {guardrail_dir!r})\n"
            "from prepush import parse_ref_records\n"
            "try:\n"
            "    from prepush import consume_remediation_authorization\n"
            "except ImportError:\n"
            "    consume_remediation_authorization = None\n"
            f"marker = {str(marker)!r}\n"
            "records = parse_ref_records(sys.stdin.buffer.read())\n"
            "token = os.environ.get('TVLINK_REMEDIATION_AUTH', '')\n"
            "files = glob.glob(os.path.join(os.path.dirname(os.path.dirname(__file__)), 'info', 'tvlink-remediation*.json'))\n"
            "mode = stat.S_IMODE(os.stat(files[0]).st_mode) if len(files) == 1 else 0\n"
            "accepted = consume_remediation_authorization(os.getcwd(), token, sys.argv[2], records[0]) if consume_remediation_authorization else None\n"
            "again = consume_remediation_authorization(os.getcwd(), token, sys.argv[2], records[0]) if consume_remediation_authorization else None\n"
            "expected = (records[0].remote_ref, records[0].remote_sha, records[0].local_sha)\n"
            "with open(marker, 'w', encoding='utf-8') as output:\n"
            "    json.dump({'accepted': accepted == expected, 'second_denied': again is None, 'mode': mode}, output)\n"
            "raise SystemExit(1)\n",
            encoding="utf-8",
        )
        hook.chmod(0o755)
        confirmation = remediation_confirmation(url, "refs/heads/lan-mobile-control", old, replacement)
        with patch("tools.guardrails.prepush.validate_push_destination"):
            with self.assertRaisesRegex(PushPolicyError, "E_PUSH"):
                remediate_push(self.root, url, "refs/heads/lan-mobile-control", old, replacement,
                               confirmation, self.enrollment(), self.root_sha)
        result = json.loads(marker.read_text(encoding="utf-8"))
        self.assertEqual(result, {"accepted": True, "second_denied": True, "mode": 0o600})
        info = Path(self.git("rev-parse", "--git-path", "info").stdout.decode().strip())
        if not info.is_absolute():
            info = self.root / info
        self.assertEqual(list(info.glob("tvlink-remediation*.json")), [])

    def test_privacy_explain_local_only(self):
        from tools.guardrails.privacy import format_local_explanations

        private_ip = ".".join(("10", "131", "142", "153"))
        findings = (("P_IP", "tools/fixture.txt", 4, private_ip),)
        self.assertEqual(format_local_explanations(findings, tty=False), "")
        explanation = format_local_explanations(findings, tty=True)
        self.assertIn("tools/fixture.txt:4", explanation)
        self.assertIn("value masked", explanation)
        self.assertNotIn(private_ip, explanation)

    def test_prepush_malformed_sync_is_policy_finding(self):
        from tools.guardrails.prepush import RefUpdate, audit_push_updates

        tree = self.git("rev-parse", "HEAD^{tree}").stdout.decode().strip()
        unrelated = self.git("commit-tree", tree, "-p", self.root_sha,
                             input=b"unrelated fixture\n").stdout.decode().strip()
        env = dict(self.env, GIT_AUTHOR_NAME="Fixture Builder", GIT_COMMITTER_NAME="Fixture Builder",
                   GIT_AUTHOR_EMAIL="123+fixture@users.noreply.github.com",
                   GIT_COMMITTER_EMAIL="123+fixture@users.noreply.github.com")
        merge = subprocess.run(
            ["git", "commit-tree", tree, "-p", self.root_sha, "-p", unrelated],
            cwd=self.root, env=env, input=b"chore: sync upstream 1234567\n",
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True,
        ).stdout.decode().strip()
        update = RefUpdate("refs/heads/topic", merge, "refs/heads/tvlink/topic", "0" * 40)
        self.assertIn("P_MERGE", audit_push_updates(self.root, (update,), self.enrollment(), self.root_sha))


if __name__ == "__main__":
    unittest.main()
