#!/usr/bin/env python3
"""Early T00a checker modes for index validation and setup bootstrap."""

import argparse
import sys

from index import UnmergedIndexError, read_index_entries, run_git

MODES = ("staged",)


def selftest():
    result = run_git(".", "config", "--global", "--get", "tvlink.selftest", check=False)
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
            read_index_entries(".")
    except (RuntimeError, UnmergedIndexError) as exc:
        print(f"guardrails: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
