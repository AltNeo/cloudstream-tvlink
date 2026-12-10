import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

import ci
from ci import CiError, run_policy, run_protected_push
class SyncFixture:
    def __init__(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.repo = Path(self.temporary.name) / "fixture"
        self.repo.mkdir()
        self.env = dict(os.environ, GIT_CONFIG_GLOBAL=os.devnull,
                        GIT_CONFIG_SYSTEM=os.devnull, GIT_CONFIG_NOSYSTEM="1",
                        PYTHONDONTWRITEBYTECODE="1")
        self.git("init", "-q", "-b", "fixture")
        self.git("config", "user.name", "Fixture Builder")
        self.git("config", "user.email", "123+fixture@users.noreply.github.com")
        self.git("commit", "--allow-empty", "-qm", "chore: fixture root")

    def close(self):
        self.temporary.cleanup()

    def git(self, *args):
        result = subprocess.run(["git", *args], cwd=self.repo, env=self.env,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        if result.returncode:
            raise AssertionError(result.stderr.decode("utf-8", "replace"))
        return result.stdout.decode().strip()

    def write(self, path, value):
        target = self.repo / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(value, encoding="utf-8")

    def commit(self, paths, subject, trailer=None):
        self.git("add", *paths)
        message_path = Path(self.temporary.name) / "message.txt"
        message_path.write_text(subject + ("\n\n" + trailer + "\n" if trailer else "\n"), encoding="utf-8")
        self.git("commit", "-F", str(message_path))
        return self.git("rev-parse", "HEAD")

    def build(self):
        common = self.git("rev-parse", "HEAD")
        self.git("checkout", "-qb", "upstream")
        self.write(".github/workflows/tvlink-guardrails.yml", "name: fixture workflow\n")
        upstream = self.commit([".github/workflows/tvlink-guardrails.yml"], "ci: upstream workflow")
        self.git("checkout", "-qb", "fork", common)
        self.write("design/lanlink/tasks/T00a-fixture.md",
                   "# Fixture\n\nStatus: approved\n\nScope: `app/src/main/java/com/lagradost/cloudstream3/tvlink/**`\n")
        self.write("tools/guardrails/ci.py", "trusted policy bytes\n")
        base = self.commit(["design/lanlink/tasks/T00a-fixture.md", "tools/guardrails/ci.py"],
                           "docs: trusted policy fixture")
        self.write("app/src/main/java/com/lagradost/cloudstream3/tvlink/Feature.kt", "package fixture\n")
        head = self.commit(["app/src/main/java/com/lagradost/cloudstream3/tvlink/Feature.kt"],
                           "feat: fixture feature", "TvLink-Task: T00a")
        automatic = self.git("merge-tree", "--write-tree", head, upstream).splitlines()[0]
        sync_message = f"chore: sync upstream {upstream}\n\nTvLink-Task: T00a\n"
        sync = subprocess.run(
            ["git", "commit-tree", automatic, "-p", head, "-p", upstream], cwd=self.repo,
            env=self.env, input=sync_message.encode(), stdout=subprocess.PIPE,
            stderr=subprocess.PIPE, check=True,
        ).stdout.decode().strip()
        merge = subprocess.run(
            ["git", "commit-tree", automatic, "-p", base, "-p", sync], cwd=self.repo,
            env=self.env, input=b"Merge pull request #14\n", stdout=subprocess.PIPE,
            stderr=subprocess.PIPE, check=True,
        ).stdout.decode().strip()
        self.git("checkout", "-q", "--detach", base)
        owner, created = "fixture-owner", "2026-01-01T00:00:00Z"
        pull = {"number": 14, "state": "open", "merged_at": "2026-01-01T00:02:00Z",
                "merge_commit_sha": merge, "title": "Fixture PR", "body": "Clean body.",
                "base": {"ref": "lan-mobile-control", "sha": base},
                "head": {"sha": sync}, "labels": [{"name": "opus-approved"}]}
        comments = [{"body": f"Opus-Reviewed-Head: {sync}",
                     "user": {"login": owner, "type": "User"},
                     "created_at": created, "updated_at": created}]
        timeline = [{"event": "labeled", "label": {"name": "opus-approved"},
                     "actor": {"login": owner, "type": "User"},
                     "created_at": "2026-01-01T00:01:00Z"}]

        class Client:
            def get_pull(self, number): return pull
            def list_comments(self, number): return comments
            def list_timeline(self, number): return timeline
            def list_closed_pulls(self, base_ref): return [dict(pull, state="closed")]

        event = Path(self.temporary.name) / "event.json"
        event.write_text(json.dumps({"action": "synchronize", "number": 14,
                                     "repository": {"full_name": "fixture/repository"},
                                     "pull_request": pull}), encoding="utf-8")
        push = Path(self.temporary.name) / "push.json"
        push.write_text(json.dumps({"before": base, "after": merge,
                                    "ref": "refs/heads/lan-mobile-control",
                                    "repository": {"full_name": "fixture/repository"}}), encoding="utf-8")
        return base, upstream, merge, event, push, Client(), owner


class SliceEightG4Tests(unittest.TestCase):
    def make_sync_fixture(self):
        fixture = SyncFixture()
        self.addCleanup(fixture.close)
        return fixture, fixture.build()

    def deny_variable_api(self, client):
        def denied(_name):
            raise CiError("E_GITHUB")
        client.get_repository_variable = denied

    def test_ci_pr_public_ident_names_from_workflow_env(self):
        harness, (base, upstream, merge, event, _, client, owner) = self.make_sync_fixture()
        self.deny_variable_api(client)
        with mock.patch.dict(os.environ, {"TVLINK_PUBLIC_IDENT_NAMES": '["Fixture Builder"]'}):
            result = run_policy(harness.repo, str(event), client=client, upstream_sha=upstream,
                                merge_sha=merge, fetch_objects=False,
                                selfscan_boundary=base, owner_login=owner)
        self.assertEqual(result["policy_state"], "success")

    def test_ci_push_public_ident_names_from_workflow_env(self):
        harness, (base, upstream, _, _, push, client, owner) = self.make_sync_fixture()
        self.deny_variable_api(client)
        with mock.patch.dict(os.environ, {"TVLINK_PUBLIC_IDENT_NAMES": '["Fixture Builder"]'}):
            result = run_protected_push(harness.repo, str(push), client=client,
                                        upstream_sha=upstream, fetch_objects=False,
                                        selfscan_boundary=base, owner_login=owner)
        self.assertEqual(result["policy_state"], "success")

    def test_ci_missing_or_malformed_public_names_fail_closed(self):
        harness, (_, upstream, merge, event, _, client, owner) = self.make_sync_fixture()
        self.deny_variable_api(client)
        with mock.patch.dict(os.environ, {}, clear=True):
            with self.assertRaises(CiError):
                run_policy(harness.repo, str(event), client=client, upstream_sha=upstream,
                           merge_sha=merge, fetch_objects=False, owner_login=owner)
        with mock.patch.dict(os.environ, {"TVLINK_PUBLIC_IDENT_NAMES": "not-json-or-name"}):
            with self.assertRaisesRegex(CiError, "E_IDENT"):
                run_policy(harness.repo, str(event), client=client, upstream_sha=upstream,
                           merge_sha=merge, fetch_objects=False, owner_login=owner)

    def test_ci_push_audit_failure_fails_workflow(self):
        event = {"before": "a" * 40, "after": "b" * 40,
                 "ref": "refs/heads/lan-mobile-control",
                 "repository": {"full_name": "fixture/repository"}}
        with tempfile.TemporaryDirectory() as temporary:
            event_path = Path(temporary) / "event.json"
            output_path = Path(temporary) / "output.txt"
            event_path.write_text(json.dumps(event), encoding="utf-8")
            with mock.patch.object(ci, "run_protected_push", side_effect=CiError("P_REF")):
                status = ci.main(["push", "--event", str(event_path), "--output", str(output_path)])
            self.assertEqual(status, 1)
            self.assertIn("policy_state=failure", output_path.read_text(encoding="utf-8"))

        workflow = (Path(__file__).resolve().parents[3] /
                    ".github/workflows/tvlink-guardrails.yml").read_text(encoding="utf-8")
        self.assertIn("steps.push-policy.outcome != 'success'", workflow)
        self.assertRegex(workflow, r"(?s)Fail protected push audit.*?run: exit 1")


if __name__ == "__main__":
    unittest.main()
