import unittest

from tools.guardrails.tests.test_slice6 import SliceSixHistoryTests


class SliceSixBSyncTests(SliceSixHistoryTests):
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
        self.assertEqual(sync_resolution_delta(self.root, automatic, recorded), (10, 0))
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


if __name__ == "__main__":
    unittest.main()
