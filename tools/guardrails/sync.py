"""Trusted upstream sync validation for T00a."""

import re
from collections import Counter

try:
    from budget import _git, _tree_entries, find_upstream_collisions, raw_blob_delta
    from privacy import effective_local_terms, is_opaque_binary, scan_blob_signatures, scan_local_terms, scan_path, scan_text
except ImportError:
    from .budget import _git, _tree_entries, find_upstream_collisions, raw_blob_delta
    from .privacy import effective_local_terms, is_opaque_binary, scan_blob_signatures, scan_local_terms, scan_path, scan_text

class SyncError(RuntimeError):
    pass


def validate_sync_shape(repo, commit, canonical_upstream):
    record = _git(repo, "rev-list", "--parents", "-n", "1", commit).stdout.split()
    if len(record) != 3:
        raise SyncError("P_MERGE")
    first, second = record[1].decode("ascii"), record[2].decode("ascii")
    if _git(repo, "merge-base", "--is-ancestor", second, canonical_upstream, check=False).returncode:
        raise SyncError("P_MERGE")
    message = _git(repo, "show", "-s", "--format=%s", commit).stdout.decode("utf-8", "replace").strip()
    short = second[:len(message.rsplit(" ", 1)[-1])]
    if not re.fullmatch(r"chore: sync upstream [0-9a-f]{7,40}", message) or not message.endswith(short):
        raise SyncError("P_MESSAGE")
    return first, second


def automatic_merge_tree(repo, first_parent, upstream_parent):
    result = _git(repo, "-c", "merge.conflictStyle=merge", "merge-tree", "--write-tree", first_parent, upstream_parent, check=False)
    if result.returncode not in (0, 1):
        raise SyncError("E_MERGE")
    lines = result.stdout.splitlines()
    tree = lines[0].decode("ascii") if lines else ""
    if not re.fullmatch(r"[0-9a-f]{40,64}", tree):
        raise SyncError("E_MERGE")
    return tree


def validate_presync_collisions(repo, baseline_tree, first_parent_tree, upstream_tree):
    return find_upstream_collisions(repo, baseline_tree, first_parent_tree, upstream_tree)


def sync_resolution_delta(repo, automatic_tree, recorded_tree):
    before, after = _tree_entries(repo, automatic_tree), _tree_entries(repo, recorded_tree)
    added = deleted = 0
    for path in sorted(set(before) | set(after)):
        old, new = before.get(path), after.get(path)
        if old == new:
            continue
        old_blob = _git(repo, "cat-file", "blob", old[2]).stdout if old and old[1] == "blob" else b""
        new_blob = _git(repo, "cat-file", "blob", new[2]).stdout if new and new[1] == "blob" else b""
        plus, minus = raw_blob_delta(old_blob, new_blob)
        added += plus
        deleted += minus
    return added, deleted


def sync_resolution_paths(repo, automatic_tree, recorded_tree):
    before, after = _tree_entries(repo, automatic_tree), _tree_entries(repo, recorded_tree)
    return tuple(path for path in sorted(set(before) | set(after)) if before.get(path) != after.get(path))


def scan_sync_privacy(repo, automatic_tree, recorded_tree, configured_terms):
    before, after = _tree_entries(repo, automatic_tree), _tree_entries(repo, recorded_tree)
    terms = effective_local_terms(configured_terms)
    findings = Counter()
    for path in sorted(set(before) | set(after)):
        old, candidate = before.get(path), after.get(path)
        if old == candidate or candidate is None:
            continue
        path_text = path.decode("utf-8", "replace")
        findings.update(scan_path(path_text, old is None))
        findings.update(scan_local_terms(path, terms))
        mode, kind, oid = candidate
        if mode in ("120000", "160000") or kind != "blob":
            findings["P_PATH"] += 1
            continue
        blob = _git(repo, "cat-file", "blob", oid).stdout
        findings.update(scan_blob_signatures(blob))
        if is_opaque_binary(blob):
            findings["P_PATH"] += 1
            continue
        findings.update(scan_text(path_text, blob, include_signatures=False).findings)
        findings.update(scan_local_terms(blob, terms))
    return tuple(sorted(findings))


def validate_merge_size(repo, automatic_tree, recorded_tree):
    added, deleted = sync_resolution_delta(repo, automatic_tree, recorded_tree)
    return () if added + deleted <= 350 else ("P_BUDGET",)
