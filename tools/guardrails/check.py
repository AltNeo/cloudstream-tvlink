#!/usr/bin/env python3
"""Early T00a checker modes for index validation and setup bootstrap."""

import argparse
from collections import Counter
import os
import re
import sys

from index import IndexFormatError, UnmergedIndexError, read_index_entries, run_git

MODES = ("staged",)
ADJACENT_CONTEXT_LINES = 2
HUNK_HEADER = re.compile(rb"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@")


def _head_paths(root):
    head = run_git(root, "rev-parse", "--verify", "--quiet", "HEAD", check=False)
    if head.returncode == 1:
        return set()
    if head.returncode:
        raise RuntimeError("cannot resolve HEAD")
    raw = run_git(root, "ls-tree", "-r", "-z", "--full-tree", head.stdout.strip()).stdout
    paths = set()
    for record in raw.split(b"\0"):
        if not record:
            continue
        try:
            _, path = record.split(b"\t", 1)
        except ValueError as exc:
            raise RuntimeError("invalid tree entry") from exc
        paths.add(path)
    return paths


def _added_ranges(patch, line_count):
    ranges = []
    for line in patch.splitlines():
        match = HUNK_HEADER.match(line)
        if not match:
            continue
        start = int(match.group(1))
        count = int(match.group(2) or b"1")
        if count == 0:
            continue
        first = max(0, start - 1 - ADJACENT_CONTEXT_LINES)
        last = min(line_count, start - 1 + count + ADJACENT_CONTEXT_LINES)
        if first < last:
            ranges.append((first, last))
    merged = []
    for first, last in sorted(ranges):
        if merged and first <= merged[-1][1]:
            merged[-1] = (merged[-1][0], max(merged[-1][1], last))
        else:
            merged.append((first, last))
    return merged


def _introduced_segments(root, path, blob, head_paths):
    if path not in head_paths:
        return (blob,)
    text = blob.decode("utf-8", "replace")
    lines = text.split("\n")
    pathspec = ":(top,literal)" + os.fsdecode(path)
    patch = run_git(
        root, "diff", "--cached", "--no-renames", "--no-ext-diff", "--text",
        "--no-textconv", "--unified=0", "--", pathspec,
    ).stdout
    ranges = _added_ranges(patch, len(lines))
    return tuple("\n".join(lines[first:last]) for first, last in ranges)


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
            from privacy import scan_path, scan_text

            root = run_git(".", "rev-parse", "--show-toplevel").stdout.strip()
            raw_paths = run_git(
                root, "diff", "--cached", "--no-renames", "--no-ext-diff",
                "--no-textconv", "--name-only", "-z", "--", ":/",
            ).stdout
            changed_paths = {path for path in raw_paths.split(b"\0") if path}
            indexed = {path: (mode, oid) for mode, oid, _, path in read_index_entries(root)}
            base_paths = _head_paths(root)
            findings = Counter()
            waivers = Counter()
            for path in sorted(changed_paths):
                path_findings = scan_path(os.fsdecode(path), path not in base_paths)
                findings.update(path_findings)
                entry = indexed.get(path)
                if entry is None:
                    continue
                mode, oid = entry
                if mode in ("120000", "160000"):
                    if "P_PATH" not in path_findings:
                        findings["P_PATH"] += 1
                if mode == "160000":
                    continue
                blob = run_git(root, "cat-file", "blob", oid).stdout
                segments = _introduced_segments(root, path, blob, base_paths)
                for segment in segments:
                    result = scan_text(os.fsdecode(path), segment)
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
