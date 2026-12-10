#!/usr/bin/env python3
"""Early T00a checker modes for index validation and setup bootstrap."""

import argparse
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
            read_index_entries(".")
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
