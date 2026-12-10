import os
from pathlib import Path
import subprocess
import tempfile
import unittest
import json
import sys
from pathlib import Path

from tools.guardrails.tests.test_slice5 import SliceFiveBudgetTests


class SliceSixHistoryTests(unittest.TestCase):
    def setUp(self):
        self.fixture = SliceFiveBudgetTests()
        self.fixture.setUp()
        self.addCleanup(self.fixture.tearDown)
        self.root = self.fixture.root
        self.env = self.fixture.env

    def git(self, *args, check=True, input=None):
        return self.fixture.git(*args, check=check, input=input)

    def blob_tree(self, path, content):
        oid = self.git("hash-object", "-w", "--stdin", input=content).stdout.decode().strip()
        parts = path.split("/")
        for directory in reversed(parts[:-1]):
            mode_type = "040000 tree" if oid.startswith("tree:") else "100644 blob"
            tree_input = f"{mode_type} {oid.removeprefix("tree:")}\t{parts[-1]}\n"
            oid = "tree:" + self.git("mktree", input=tree_input.encode()).stdout.decode().strip()
            parts.pop()
        mode_type = "040000 tree" if oid.startswith("tree:") else "100644 blob"
        return self.git("mktree", input=f"{mode_type} {oid.removeprefix("tree:")}\t{parts[-1]}\n".encode()).stdout.decode().strip()

    def commit(self, tree, parent=None, message=b"chore: fixture history\n"):
        parents = () if parent is None else (parent,)
        return self.fixture.commit_tree(tree, *parents, message=message)

    def run_checker(self, *args):
        return subprocess.run(
            [sys.executable, str(Path(__file__).resolve().parents[3] / "tools/guardrails/check.py"), *args],
            cwd=self.root, env=self.env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )

    def enroll_checker(self):
        info = self.root / ".git" / "info"
        info.mkdir(parents=True, exist_ok=True)
        (info / "tvlink-enrollment.json").write_text(json.dumps({
            "private_terms": ["private-unique-marker"],
            "public_ident_names": ["Fixture Builder"],
        }), encoding="utf-8")
        self.git("config", "user.name", "Fixture Builder")
        self.git("config", "--unset", "user.name")
        self.git("config", "user.email", "123+fixture@users.noreply.github.com")
        self.env["GIT_AUTHOR_NAME"] = "Fixture Builder"
        self.env["GIT_COMMITTER_NAME"] = "Fixture Builder"

    def test_range_excludes_upstream_commits(self):
        from tools.guardrails.history import range_commits

        upstream = self.fixture.empty_commit
        boundary_tree = self.blob_tree("boundary.txt", b"boundary fixture\n")
        boundary = self.commit(boundary_tree, upstream, message=b"docs: fixture boundary\n")
        fork_tree = self.blob_tree("fork.txt", b"fork fixture\n")
        fork_commit = self.commit(fork_tree, boundary, message=b"chore: fork change\n")
        self.assertEqual(range_commits(self.root, boundary, fork_commit, upstream), (fork_commit,))

    def test_message_prefix_and_size(self):
        from tools.guardrails.history import validate_message_shape

        self.assertEqual(validate_message_shape(b"feat: fixture change\n", (b"tools/x.py",), 200, 150), ())
        self.assertIn("P_MESSAGE", validate_message_shape(b"untyped fixture\n", (), 0, 0))
        paths = tuple(("path-" + str(index)).encode() for index in range(13))
        self.assertIn("P_BUDGET", validate_message_shape(b"feat: fixture change\n", paths, 0, 0))
        self.assertIn("P_BUDGET", validate_message_shape(b"feat: fixture change\n", (), 176, 175))

    def test_legacy_scan_privacy_only(self):
        from tools.guardrails.history import scan_legacy_history

        private_ip = ".".join(("10", "77", "88", "99"))
        boundary_tree = self.blob_tree("tools/boundary-fixture.txt", b"clean boundary\n")
        boundary = self.commit(boundary_tree, self.fixture.empty_commit, message=b"docs: fixture boundary\n")
        leaking_tree = self.blob_tree("tools/history-fixture.txt", f"hidden endpoint {private_ip}\n".encode())
        introducing = self.commit(leaking_tree, boundary, message=b"chore: fixture leak\n")
        clean_tree = self.blob_tree("tools/history-fixture.txt", b"clean endpoint\n")
        head = self.commit(clean_tree, introducing, message=b"chore: cleanup fixture\n")
        result = scan_legacy_history(
            self.root, boundary, head, self.fixture.empty_commit,
            configured_terms=("fixture-only-term",),
        )
        self.assertEqual(result, ("P_IDENT", "P_IP"))

    def test_history_cleanup_delta_passes_range_fails_introducer(self):
        from tools.guardrails.history import check_commit, scan_commit_delta

        private_ip = ".".join(("10", "111", "122", "133"))
        boundary = self.fixture.empty_commit
        source_tree = self.blob_tree("tools/source.txt", f"private endpoint {private_ip}\n".encode())
        source = self.commit(source_tree, boundary, message=b"chore: fixture source\n")
        destination_tree = self.blob_tree("tools/copied.txt", f"private endpoint {private_ip}\n".encode())
        destination = self.commit(destination_tree, source, message=b"chore: fixture transfer\n")
        clean_tree = self.blob_tree("tools/copied.txt", b"clean endpoint\n")
        cleanup = self.commit(clean_tree, destination, message=b"chore: fixture cleanup\n")
        self.assertEqual(scan_commit_delta(self.root, cleanup, ("fixture-term",)), ())
        self.assertIn("P_IP", check_commit(self.root, destination, ("fixture-term",)))
        self.assertIn("P_IP", check_commit(self.root, source, ("fixture-term",)))

    def test_history_scrubbed_upstream_rename_passes_privacy_fails_hook_budget(self):
        from tools.guardrails.history import scan_commit_delta
        from tools.guardrails.budget import evaluate_upstream_hooks

        private_ip = ".".join(("10", "121", "132", "143"))
        forbidden = "upstream-private.txt"
        upstream_tree = self.blob_tree(forbidden, f"private endpoint {private_ip}\n".encode())
        base = self.commit(upstream_tree, self.fixture.empty_commit, message=b"docs: synthetic upstream fixture\n")
        self.write_unused = None
        fork_tree = self.blob_tree("tools/scrubbed.txt", b"clean endpoint\n")
        fork_commit = self.commit(fork_tree, base, message=b"chore: fixture scrubbed move\n")
        self.assertEqual(scan_commit_delta(self.root, fork_commit, ("fixture-term",)), ())
        upstream_tree_id = self.git("rev-parse", base + "^{tree}").stdout.decode().strip()
        report = evaluate_upstream_hooks(self.root, upstream_tree_id, fork_tree)
        self.assertIn("P_BUDGET", report.findings)

    def test_commit_entrypoint_scans_recorded_delta_and_identity(self):
        self.enroll_checker()
        self.git("update-ref", "refs/remotes/upstream/master", self.fixture.empty_commit)
        self.git("config", "remote.upstream.url", "https://github.com/recloudstream/cloudstream.git")
        private_ip = ".".join(("10", "181", "192", "203"))
        tree = self.blob_tree("tools/commit-fixture.txt", f"private endpoint {private_ip}\n".encode())
        commit = self.commit(tree, self.fixture.empty_commit, message=b"chore: fixture commit\n")
        result = self.run_checker("commit", commit)
        self.assertEqual(result.returncode, 1)
        self.assertIn(b"P_IP count=1", result.stderr)
        self.assertNotIn(private_ip.encode(), result.stderr)

    def test_range_entrypoint_checks_each_fork_delta_after_boundary(self):
        self.enroll_checker()
        upstream_tree = self.blob_tree("tools/upstream-fixture.txt", b"clean upstream fixture\n")
        upstream = self.commit(upstream_tree, self.fixture.empty_commit, message=b"chore: upstream fixture\n")
        self.git("update-ref", "refs/remotes/upstream/master", upstream)
        self.git("config", "remote.upstream.url", "https://github.com/recloudstream/cloudstream.git")
        boundary_tree = self.blob_tree("tools/boundary-fixture.txt", b"clean boundary fixture\n")
        boundary = self.commit(boundary_tree, upstream, message=b"docs: fixture boundary\n")
        private_ip = ".".join(("10", "191", "202", "213"))
        fork_tree = self.blob_tree("tools/fork-fixture.txt", f"endpoint {private_ip}\n".encode())
        fork_commit = self.commit(fork_tree, boundary, message=b"chore: fork fixture\n")
        result = self.run_checker("range", boundary, fork_commit)
        self.assertEqual(result.returncode, 1)
        self.assertIn(b"P_IP count=1", result.stderr)
        self.assertNotIn(private_ip.encode(), result.stderr)

    def test_message_entrypoint_scans_privacy_terms(self):
        self.enroll_checker()
        private_ip = ".".join(("10", "201", "212", "223"))
        message = self.root / ".git" / "message-fixture"
        message.write_text(f"chore: fixture {private_ip}\n", encoding="utf-8")
        result = self.run_checker("message", str(message))
        self.assertEqual(result.returncode, 1)
        self.assertIn(b"P_IP count=1", result.stderr)
        self.assertNotIn(private_ip.encode(), result.stderr)

    def test_commit_and_range_entrypoints_enforce_hook_budget(self):
        self.enroll_checker()
        self.git("config", "remote.upstream.url", "https://github.com/recloudstream/cloudstream.git")
        base_tree = self.blob_tree("settings.gradle.kts", b"base\n")
        base = self.commit(base_tree, self.fixture.empty_commit, message=b"docs: budget base\n")
        self.git("update-ref", "refs/remotes/upstream/master", base)
        changed_tree = self.blob_tree("settings.gradle.kts", b"base\n" + b"extra\n" * 41)
        candidate = self.commit(changed_tree, base, message=b"chore: over budget fixture\n")
        for mode, operands in (("commit", (candidate,)), ("range", (base, candidate))):
            result = self.run_checker(mode, *operands)
            with self.subTest(mode=mode):
                self.assertEqual(result.returncode, 1)
                self.assertIn(b"P_BUDGET count=1", result.stderr)

    def test_range_entrypoint_enforces_fork_path_inventory(self):
        self.enroll_checker()
        self.git("config", "remote.upstream.url", "https://github.com/recloudstream/cloudstream.git")
        upstream = self.fixture.empty_commit
        self.git("update-ref", "refs/remotes/upstream/master", upstream)
        boundary_tree = self.blob_tree("tools/boundary.txt", b"boundary\n")
        boundary = self.commit(boundary_tree, upstream, message=b"docs: fixture boundary\n")
        fork_tree = self.blob_tree("outside/path.txt", b"new fork path\n")
        head = self.commit(fork_tree, boundary, message=b"chore: unallowed path fixture\n")
        result = self.run_checker("range", boundary, head)
        self.assertEqual(result.returncode, 1)
        self.assertIn(b"P_PATH count=1", result.stderr)

    def test_staged_unmerged_index_is_policy_failure(self):
        self.git("config", "tvlink.bootstrap", "false")
        self.git("config", "remote.upstream.url", "https://github.com/recloudstream/cloudstream.git")
        self.git("update-ref", "refs/remotes/upstream/master", self.fixture.empty_commit)
        oid = self.git("hash-object", "-w", "--stdin", input=b"fixture stage\n").stdout.decode().strip()
        records = "".join(f"100644 {oid} {stage}\ttools/staged-fixture.txt\n" for stage in (1, 2, 3))
        self.git("update-index", "--index-info", input=records.encode())
        result = self.run_checker("staged")
        self.assertEqual(result.returncode, 1)
        self.assertIn(b"P_INDEX_UNMERGED count=1", result.stderr)

    def test_legacy_cli_uses_boundary_and_ignores_unchanged_upstream_binary(self):
        self.enroll_checker()
        self.git("config", "remote.upstream.url", "https://github.com/recloudstream/cloudstream.git")
        upstream_tree = self.blob_tree("app/assets/fixture.png", b"opaque fixture binary\x00")
        upstream = self.commit(upstream_tree, self.fixture.empty_commit, message=b"upstream fixture asset\n")
        self.git("update-ref", "refs/remotes/upstream/master", upstream)
        boundary_tree = self.blob_tree("tools/legacy-fixture.txt", b"clean boundary snapshot\n")
        boundary = self.commit(boundary_tree, upstream, message=b"docs: clean boundary\n")
        private_ip = ".".join(("10", "231", "242", "253"))
        later_tree = self.blob_tree("tools/later-fixture.txt", f"later endpoint {private_ip}\n".encode())
        later = self.commit(later_tree, boundary, message=b"chore: later fixture leak\n")
        self.git("update-ref", "HEAD", later)
        result = self.run_checker("legacy", boundary)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn(private_ip.encode(), result.stderr)

    def test_legacy_cli_accepts_case_insensitive_canonical_url(self):
        self.enroll_checker()
        self.git("config", "remote.upstream.url", "HTTPS://GITHUB.COM/ReCloudStream/CloudStream.git")
        upstream = self.commit(self.fixture.empty_tree, self.fixture.empty_commit, message=b"upstream fixture\n")
        self.git("update-ref", "refs/remotes/upstream/master", upstream)
        boundary = self.commit(self.fixture.empty_tree, upstream, message=b"docs: fixture boundary\n")
        self.git("update-ref", "HEAD", boundary)
        result = self.run_checker("legacy", boundary)
        self.assertEqual(result.returncode, 0, result.stderr)


if __name__ == "__main__":
    unittest.main()
