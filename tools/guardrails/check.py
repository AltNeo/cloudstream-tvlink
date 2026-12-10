#!/usr/bin/env python3
"""Early T00a checker modes for index validation and setup bootstrap."""

import argparse
from collections import Counter
import os
import sys

from index import IndexFormatError, UnmergedIndexError, read_index_entries, run_git

MODES = ("staged",)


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
            from privacy import scan_text

            root = run_git(".", "rev-parse", "--show-toplevel").stdout.strip()
            raw_paths = run_git(
                root, "diff", "--cached", "--no-renames", "--no-ext-diff",
                "--no-textconv", "--name-only", "-z", "--", ":/",
            ).stdout
            changed_paths = {path for path in raw_paths.split(b"\0") if path}
            indexed = {path: oid for _, oid, _, path in read_index_entries(root)}
            findings = Counter()
            waivers = Counter()
            for path in sorted(changed_paths):
                oid = indexed.get(path)
                if oid is None:
                    continue
                blob = run_git(root, "cat-file", "blob", oid).stdout
                result = scan_text(os.fsdecode(path), blob)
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
