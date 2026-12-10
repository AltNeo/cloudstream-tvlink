"""Read staged paths from Git's index without consulting the worktree."""

import os
from pathlib import Path
import re
import subprocess


class UnmergedIndexError(RuntimeError):
    pass


class IndexFormatError(RuntimeError):
    pass


def git_environment(base=None):
    env = dict(os.environ if base is None else base)
    env["GIT_CONFIG_GLOBAL"] = os.devnull
    env["GIT_CONFIG_SYSTEM"] = os.devnull
    env["GIT_CONFIG_NOSYSTEM"] = "1"
    for key in list(env):
        if key in ("GIT_CONFIG_PARAMETERS", "GIT_CONFIG_COUNT") or key.startswith(("GIT_CONFIG_KEY_", "GIT_CONFIG_VALUE_")):
            env.pop(key)
    return env


def run_git(repo, *args, check=True):
    try:
        proc = subprocess.run(
            ["git", "-C", os.fspath(repo), *args],
            env=git_environment(), stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
    except OSError as exc:
        raise RuntimeError("git command failed") from exc
    if check and proc.returncode:
        raise RuntimeError("git command failed")
    return proc


def _top_level(repo):
    result = run_git(repo, "rev-parse", "--show-toplevel")
    return Path(os.fsdecode(result.stdout).strip())


def read_index_entries(repo):
    """Return full-tree (mode, object id, stage, path) entries."""
    root = _top_level(repo)
    raw = run_git(root, "ls-files", "--stage", "--full-name", "-z", "--", ":/").stdout
    entries = []
    for record in raw.split(b"\0"):
        if not record:
            continue
        try:
            header, path = record.split(b"\t", 1)
            mode, oid, stage = header.split(b" ", 2)
        except ValueError as exc:
            raise IndexFormatError("invalid index entry") from exc
        if not re.fullmatch(rb"[0-7]{6}", mode) or not re.fullmatch(rb"[0-9a-fA-F]+", oid) or stage not in (b"0", b"1", b"2", b"3") or not path:
            raise IndexFormatError("invalid index entry")
        if stage != b"0":
            raise UnmergedIndexError("index contains unmerged entries")
        entries.append((mode.decode("ascii"), oid.decode("ascii"), 0, path))
    return entries


def read_index_file(repo, path):
    """Read one stage-0 index blob, independent of worktree modifications."""
    root = _top_level(repo)
    prefix = os.fsdecode(run_git(repo, "rev-parse", "--show-prefix").stdout).strip()
    base = root / prefix
    candidate = Path(path)
    if not candidate.is_absolute():
        candidate = base / candidate
    try:
        root_path = Path(os.path.abspath(root))
        lexical_path = Path(os.path.abspath(candidate))
        path_bytes = os.fsencode(lexical_path.relative_to(root_path))
    except ValueError as exc:
        raise FileNotFoundError(os.fspath(path)) from exc
    matches = [entry for entry in read_index_entries(root) if entry[3] == path_bytes]
    if not matches:
        raise FileNotFoundError(os.fspath(path))
    if len(matches) != 1:
        raise UnmergedIndexError("index path has multiple entries")
    return run_git(root, "cat-file", "blob", matches[0][1]).stdout
