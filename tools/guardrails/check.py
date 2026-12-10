#!/usr/bin/env python3
"""Early T00a checker modes for index validation and setup bootstrap."""

import argparse
from collections import Counter
import os
import sys

from index import IndexFormatError, UnmergedIndexError, read_index_entries, run_git

MODES = ("staged",)
ADJACENT_CONTEXT_LINES = 2


def _head_entries(root):
    head = run_git(root, "rev-parse", "--verify", "--quiet", "HEAD", check=False)
    if head.returncode == 1:
        return {}
    if head.returncode:
        raise RuntimeError("cannot resolve HEAD")
    raw = run_git(root, "ls-tree", "-r", "-z", "--full-tree", head.stdout.strip()).stdout
    entries = {}
    for record in raw.split(b"\0"):
        if not record:
            continue
        try:
            header, path = record.split(b"\t", 1)
            mode, object_type, oid = header.split(b" ", 2)
        except ValueError as exc:
            raise RuntimeError("invalid tree entry") from exc
        entries[path] = (mode.decode("ascii"), object_type.decode("ascii"), oid.decode("ascii"))
    return entries


def _introduced_segments(root, path, blob, head_entries):
    from privacy import _raw_lf_lines, raw_line_changes

    previous = head_entries.get(path)
    if previous is None:
        added, _, _ = raw_line_changes(b"", blob)
        return (blob,), added, 0
    _, object_type, old_oid = previous
    if object_type != "blob":
        return (), 0, 0
    old_blob = run_git(root, "cat-file", "blob", old_oid).stdout
    added, deleted, ranges = raw_line_changes(old_blob, blob)
    lines = _raw_lf_lines(blob)
    expanded = []
    for first, last in ranges:
        first = max(0, first - ADJACENT_CONTEXT_LINES)
        last = min(len(lines), last + ADJACENT_CONTEXT_LINES)
        if expanded and first <= expanded[-1][1]:
            expanded[-1] = (expanded[-1][0], max(expanded[-1][1], last))
        else:
            expanded.append((first, last))
    return tuple(b"\n".join(lines[first:last]) for first, last in expanded), added, deleted


def _transfer_pairs(root):
    raw = run_git(
        root, "diff", "--cached", "--text", "--no-ext-diff", "--no-textconv",
        "--find-renames", "--find-copies", "--find-copies-harder",
        "--name-status", "-z", "--", ":/",
    ).stdout
    fields = raw.split(b"\0")
    pairs = []
    offset = 0
    while offset < len(fields) - 1:
        status = fields[offset]
        offset += 1
        if status.startswith((b"R", b"C")):
            if offset + 1 >= len(fields):
                raise RuntimeError("invalid transfer record")
            pairs.append((status[:1], fields[offset], fields[offset + 1]))
            offset += 2
        else:
            if offset >= len(fields):
                raise RuntimeError("invalid name-status record")
            offset += 1
    return pairs


def selftest():
    result = run_git(".", "config", "--get", "tvlink.selftest", check=False)
    if result.returncode == 0:
        raise RuntimeError("user Git config was not isolated")
    print("selftest: ok")


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("selftest", "staged", "modes"))
    args = parser.parse_args(argv)
    if args.mode == "modes":
        print("\n".join(MODES))
        return 0
    try:
        if args.mode == "selftest":
            selftest()
        else:
            from privacy import is_opaque_binary, scan_blob_signatures, scan_path, scan_text

            root = run_git(".", "rev-parse", "--show-toplevel").stdout.strip()
            raw_paths = run_git(
                root, "diff", "--cached", "--no-renames", "--no-ext-diff",
                "--no-textconv", "--name-only", "-z", "--", ":/",
            ).stdout
            changed_paths = {path for path in raw_paths.split(b"\0") if path}
            indexed = {path: (mode, oid) for mode, oid, _, path in read_index_entries(root)}
            head_entries = _head_entries(root)
            transfer_pairs = _transfer_pairs(root)
            full_destinations = {destination for _, _, destination in transfer_pairs}
            transfer_sources = {source for _, source, _ in transfer_pairs}
            findings = Counter()
            waivers = Counter()
            for path in sorted(changed_paths):
                entry = indexed.get(path)
                if entry is None:
                    continue
                path_findings = scan_path(os.fsdecode(path), path not in head_entries)
                findings.update(path_findings)
                mode, oid = entry
                if mode in ("120000", "160000"):
                    if "P_PATH" not in path_findings:
                        findings["P_PATH"] += 1
                if mode == "160000":
                    continue
                blob = run_git(root, "cat-file", "blob", oid).stdout
                findings.update(scan_blob_signatures(blob))
                if is_opaque_binary(blob):
                    if "P_PATH" not in path_findings:
                        findings["P_PATH"] += 1
                    continue
                if path in full_destinations:
                    segments = (blob,)
                else:
                    segments, added_lines, _ = _introduced_segments(root, path, blob, head_entries)
                    if not added_lines:
                        continue
                for segment in segments:
                    result = scan_text(os.fsdecode(path), segment, include_signatures=False)
                    findings.update(result.findings)
                    if result.waiver_count:
                        waivers["P_IP"] += result.waiver_count
            for path in sorted(transfer_sources):
                entry = indexed.get(path)
                if entry is not None:
                    mode, oid = entry
                    blob = run_git(root, "cat-file", "blob", oid).stdout if mode != "160000" else b""
                else:
                    previous = head_entries.get(path)
                    if previous is None:
                        continue
                    mode, object_type, oid = previous
                    blob = run_git(root, "cat-file", "blob", oid).stdout if object_type == "blob" else b""
                path_findings = scan_path(os.fsdecode(path), False)
                findings.update(path_findings)
                if mode in ("120000", "160000") or (blob and is_opaque_binary(blob)):
                    if "P_PATH" not in path_findings:
                        findings["P_PATH"] += 1
                    continue
                if not blob:
                    continue
                findings.update(scan_blob_signatures(blob))
                result = scan_text(os.fsdecode(path), blob, include_signatures=False)
                findings.update(result.findings)
                if result.waiver_count:
                    waivers["P_IP"] += result.waiver_count
            for rule_id, count in sorted(findings.items()):
                print(f"{rule_id} count={count}", file=sys.stderr)
            for rule_id, count in sorted(waivers.items()):
                print(f"{rule_id}_WAIVER count={count}", file=sys.stderr)
            if findings:
                return 1
    except UnmergedIndexError:
        print("P_INDEX_UNMERGED count=1", file=sys.stderr)
        return 1
    except IndexFormatError:
        print("E_INDEX_FORMAT count=1", file=sys.stderr)
        return 2
    except (RuntimeError, OSError):
        print("E_GIT count=1", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
