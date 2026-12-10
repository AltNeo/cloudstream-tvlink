"""Read staged paths from Git's index without consulting the worktree."""

import os
import subprocess


class UnmergedIndexError(RuntimeError):
    pass


def git_environment(base=None):
    env = dict(os.environ if base is None else base)
    env["GIT_CONFIG_GLOBAL"] = os.devnull
    env["GIT_CONFIG_SYSTEM"] = os.devnull
    env["GIT_CONFIG_NOSYSTEM"] = "1"
    return env


def run_git(repo, *args, check=True):
    proc = subprocess.run(
        ["git", "-C", os.fspath(repo), *args],
        env=git_environment(), stdout=subprocess.PIPE, stderr=subprocess.PIPE,
    )
    if check and proc.returncode:
        raise RuntimeError(proc.stderr.decode("utf-8", "replace").strip())
    return proc


def read_index_entries(repo):
    """Return (mode, object id, stage, path) entries; reject conflict stages."""
    raw = run_git(repo, "ls-files", "--stage", "-z").stdout
    entries = []
    for record in raw.split(b"\0"):
        if not record:
            continue
        header, path = record.split(b"\t", 1)
        mode, oid, stage = header.split(b" ", 2)
        if stage != b"0":
            raise UnmergedIndexError("index contains unmerged entries")
        entries.append((mode.decode("ascii"), oid.decode("ascii"), 0, path))
    return entries


def read_index_file(repo, path):
    """Read one stage-0 index blob, independent of worktree modifications."""
    path_bytes = os.fsencode(path)
    matches = [entry for entry in read_index_entries(repo) if entry[3] == path_bytes]
    if not matches:
        raise FileNotFoundError(os.fspath(path))
    if len(matches) != 1:
        raise UnmergedIndexError("index path has multiple entries")
    return run_git(repo, "cat-file", "blob", matches[0][1]).stdout
