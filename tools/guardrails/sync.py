"""Trusted upstream sync validation for T00a."""


class SyncError(RuntimeError):
    pass


def validate_sync_shape(repo, commit, canonical_upstream):
    raise NotImplementedError("TVLINK-RED:merge_non_upstream_parent_rejected")


def automatic_merge_tree(repo, first_parent, upstream_parent):
    raise NotImplementedError("TVLINK-RED:merge_size_counts_resolution_only")


def validate_presync_collisions(repo, baseline_tree, first_parent_tree, upstream_tree):
    raise NotImplementedError("TVLINK-RED:merge_presync_collision")


def sync_resolution_delta(repo, automatic_tree, recorded_tree):
    raise NotImplementedError("TVLINK-RED:merge_conflict_smuggle_counted")


def scan_sync_privacy(repo, automatic_tree, recorded_tree, configured_terms):
    raise NotImplementedError("TVLINK-RED:merge_conflict_smuggle_counted")
