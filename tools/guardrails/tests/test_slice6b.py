import unittest
import json
import sys
from pathlib import Path
import subprocess

from tools.guardrails.tests.test_slice6 import SliceSixHistoryTests


class SliceSixBSyncTests(SliceSixHistoryTests):
    def tree_from_files(self, files):
        self.git("read-tree", "--empty")
        for path, content in files.items():
            oid = self.git("hash-object", "-w", "--stdin", input=content).stdout.decode().strip()
            self.git("update-index", "--add", "--cacheinfo", f"100644,{oid},{path}")
        return self.git("write-tree").stdout.decode().strip()

    def test_merge_non_upstream_parent_rejected(self):
        from tools.guardrails.sync import SyncError, validate_sync_shape

        upstream = self.fixture.empty_commit
        first_tree = self.blob_tree("fork.txt", b"fork baseline\n")
        first = self.commit(first_tree, upstream, message=b"chore: fork baseline\n")
        second_tree = self.blob_tree("upstream.txt", b"upstream baseline\n")
        unrelated = self.commit(second_tree, message=b"upstream root fixture\n")
        merge = self.fixture.commit_tree(
            first_tree, first, unrelated, message=b"chore: sync upstream fixture\n",
        )
        with self.assertRaises(SyncError):
            validate_sync_shape(self.root, merge, upstream)

    def test_merge_conflict_smuggle_counted(self):
        from tools.guardrails.sync import scan_sync_privacy, sync_resolution_delta

        private_ip = ".".join(("10", "150", "161", "172"))
        automatic = self.blob_tree("tools/conflict.txt", b"clean line\n")
        recorded = self.blob_tree(
            "tools/conflict.txt",
            b"clean line\n" + b"stable line\n" * 8 + f"retained endpoint {private_ip}\n".encode(),
        )
        self.assertEqual(sync_resolution_delta(self.root, automatic, recorded), (9, 0))
        self.assertEqual(scan_sync_privacy(self.root, automatic, recorded, ("fixture-term",)), ("P_IP",))

    def test_merge_presync_collision(self):
        from tools.guardrails.sync import validate_presync_collisions

        fork_tree = self.blob_tree("tools/upstream-collision.py", b"fork inventory\n")
        upstream_tree = self.blob_tree("tools/upstream-collision.py", b"upstream incoming\n")
        self.assertEqual(
            validate_presync_collisions(self.root, self.fixture.empty_tree, fork_tree, upstream_tree),
            ("P_COLLISION",),
        )

    def test_merge_size_counts_resolution_only(self):
        from tools.guardrails.sync import sync_resolution_delta

        automatic = self.blob_tree("tools/large-fork.kt", b"large upstream-neutral fork file\n")
        recorded = automatic
        self.assertEqual(sync_resolution_delta(self.root, automatic, recorded), (0, 0))
        changed = self.blob_tree("tools/large-fork.kt", b"large upstream-neutral fork file\nresolved line\n")
        self.assertEqual(sync_resolution_delta(self.root, automatic, changed), (1, 0))

    def test_merge_clean_sync_large_fork_passes(self):
        from tools.guardrails.sync import scan_sync_privacy, sync_resolution_delta

        automatic = self.blob_tree("tools/fork-large.kt", b"fixture clean\n")
        recorded = automatic
        self.assertEqual(sync_resolution_delta(self.root, automatic, recorded), (0, 0))
        self.assertEqual(scan_sync_privacy(self.root, automatic, recorded, ("fixture-term",)), ())

    def test_range_real_sync_merge_tree_scans_retained_distant_leak(self):
        info = self.root / ".git" / "info"
        info.mkdir(parents=True, exist_ok=True)
        (info / "tvlink-enrollment.json").write_text(json.dumps({
            "private_terms": ["private-unique-marker"],
            "public_ident_names": ["Fixture Builder"],
        }), encoding="utf-8")
        self.git("config", "user.name", "Fixture Builder")
        self.git("config", "user.email", "123+fixture@users.noreply.github.com")

        private_ip = ".".join(("10", "211", "222", "233"))
        base_tree = self.blob_tree(
            "tools/conflict-fixture.txt",
            (b"base row\n" + b"stable row\n" * 16 + f"endpoint {private_ip}\n".encode()),
        )
        base = self.commit(base_tree, self.fixture.empty_commit, message=b"docs: merge fixture base\n")
        fork_tree = self.blob_tree(
            "tools/conflict-fixture.txt",
            (b"fork row\n" + b"stable row\n" * 16 + f"endpoint {private_ip}\n".encode()),
        )
        fork = self.commit(fork_tree, base, message=b"chore: fork fixture\n")
        upstream_tree = self.blob_tree(
            "tools/conflict-fixture.txt",
            (b"upstream row\n" + b"stable row\n" * 16 + f"endpoint {private_ip}\n".encode()),
        )
        upstream = self.commit(upstream_tree, base, message=b"upstream fixture change\n")
        self.git("update-ref", "refs/remotes/upstream/master", upstream)
        self.git("config", "remote.upstream.url", "https://github.com/recloudstream/cloudstream.git")
        recorded_tree = self.blob_tree(
            "tools/conflict-fixture.txt",
            (b"resolved row\n" + b"stable row\n" * 16 + f"endpoint {private_ip}\n".encode()),
        )
        merge = self.fixture.commit_tree(
            recorded_tree, fork, upstream,
            message=("chore: sync upstream " + upstream[:12] + "\n").encode(),
        )
        command = [
            sys.executable, str(Path(__file__).resolve().parents[3] / "tools/guardrails/check.py"),
            "range", base, merge,
        ]
        result = subprocess.run(command, cwd=self.root, env=self.env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        self.assertEqual(result.returncode, 1)
        self.assertIn(b"P_IP", result.stderr)
        self.assertNotIn(private_ip.encode(), result.stderr)

    def test_range_clean_sync_with_large_upstream_delta_passes(self):
        self.enroll_checker()
        self.git("config", "remote.upstream.url", "https://github.com/recloudstream/cloudstream.git")
        base_tree = self.tree_from_files({"tools/base.txt": b"common base\n"})
        base = self.commit(base_tree, self.fixture.empty_commit, message=b"docs: common base\n")
        fork_tree = self.tree_from_files({"tools/base.txt": b"common base\n", "tools/fork.txt": b"fork data\n"})
        fork = self.commit(fork_tree, base, message=b"chore: fork fixture\n")
        incoming = {"tools/base.txt": b"common base\n"}
        incoming.update({f"tools/incoming-{n}.txt": f"upstream-{n}\n".encode() for n in range(13)})
        upstream_tree = self.tree_from_files(incoming)
        upstream = self.commit(upstream_tree, base, message=b"upstream large fixture\n")
        self.git("update-ref", "refs/remotes/upstream/master", upstream)
        recorded_tree = self.tree_from_files({**incoming, "tools/fork.txt": b"fork data\n"})
        merge = self.fixture.commit_tree(
            recorded_tree, fork, upstream,
            message=("chore: sync upstream " + upstream[:12] + "\n").encode(),
        )
        result = subprocess.run(
            [sys.executable, str(Path(__file__).resolve().parents[3] / "tools/guardrails/check.py"),
             "range", base, merge],
            cwd=self.root, env=self.env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_range_malformed_sync_reports_policy_exit(self):
        self.enroll_checker()
        self.git("config", "remote.upstream.url", "https://github.com/recloudstream/cloudstream.git")
        base = self.commit(self.fixture.empty_tree, self.fixture.empty_commit, message=b"docs: base\n")
        self.git("update-ref", "refs/remotes/upstream/master", base)
        tree = self.blob_tree("tools/fork.txt", b"fork\n")
        fork = self.commit(tree, base, message=b"chore: fork\n")
        other = self.commit(tree, self.fixture.empty_commit, message=b"other root\n")
        malformed = self.fixture.commit_tree(tree, fork, other, message=b"merge: invalid sync\n")
        result = subprocess.run(
            [sys.executable, str(Path(__file__).resolve().parents[3] / "tools/guardrails/check.py"),
             "range", base, malformed],
            cwd=self.root, env=self.env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        self.assertEqual(result.returncode, 1)
        self.assertIn(b"P_MERGE", result.stderr)

    def test_range_rejects_octopus_merge(self):
        self.enroll_checker()
        self.git("config", "remote.upstream.url", "https://github.com/recloudstream/cloudstream.git")
        base = self.commit(self.fixture.empty_tree, self.fixture.empty_commit, message=b"docs: octopus base\n")
        self.git("update-ref", "refs/remotes/upstream/master", base)
        tree = self.blob_tree("tools/octopus.txt", b"fixture octopus\n")
        fork = self.commit(tree, base, message=b"chore: fork fixture\n")
        second = self.commit(tree, self.fixture.empty_commit, message=b"other fixture parent\n")
        third = self.commit(tree, base, message=b"third fixture parent\n")
        octopus = self.fixture.commit_tree(
            tree, fork, second, third, message=b"chore: octopus fixture merge\n",
        )
        result = subprocess.run(
            [sys.executable, str(Path(__file__).resolve().parents[3] / "tools/guardrails/check.py"),
             "range", base, octopus],
            cwd=self.root, env=self.env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        self.assertEqual(result.returncode, 1)
        self.assertIn(b"P_MERGE count=1", result.stderr)


if __name__ == "__main__":
    unittest.main()
