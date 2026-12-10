import os
from pathlib import Path
import subprocess
import tempfile
import unittest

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


if __name__ == "__main__":
    unittest.main()
