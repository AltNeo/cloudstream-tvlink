"""T00a repository budget ledgers."""

from dataclasses import dataclass
import os
from pathlib import Path
import re
import subprocess
import tempfile


H_PATHS = {
    b"settings.gradle.kts",
    b"app/build.gradle.kts",
    b"app/src/main/java/com/lagradost/cloudstream3/MainActivity.kt",
    b"app/src/main/java/com/lagradost/cloudstream3/ui/player/GeneratorPlayer.kt",
    b"app/src/main/java/com/lagradost/cloudstream3/ui/settings/SettingsFragmentScreen.kt",
    b"app/src/main/AndroidManifest.xml",
}


def _git_environment():
    env = dict(os.environ)
    env["GIT_CONFIG_GLOBAL"] = os.devnull
    env["GIT_CONFIG_SYSTEM"] = os.devnull
    env["GIT_CONFIG_NOSYSTEM"] = "1"
    for key in list(env):
        if key in ("GIT_CONFIG_PARAMETERS", "GIT_CONFIG_COUNT") or key.startswith(("GIT_CONFIG_KEY_", "GIT_CONFIG_VALUE_")):
            env.pop(key)
    return env


def _git(repo, *args, check=True):
    try:
        result = subprocess.run(
            ["git", "-C", os.fspath(repo), *args], env=_git_environment(),
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
    except OSError as exc:
        raise BudgetError("E_GIT") from exc
    if check and result.returncode:
        raise BudgetError("E_GIT")
    return result


def _tree_entries(repo, treeish):
    raw = _git(repo, "ls-tree", "-rz", "--full-tree", treeish).stdout
    entries = {}
    for record in raw.split(b"\0"):
        if not record:
            continue
        try:
            header, path = record.split(b"\t", 1)
            mode, object_type, oid = header.split(b" ", 2)
        except ValueError as exc:
            raise BudgetError("E_TREE") from exc
        entries[path] = (mode.decode("ascii"), object_type.decode("ascii"), oid.decode("ascii"))
    return entries


def _blob(repo, oid):
    return _git(repo, "cat-file", "blob", oid).stdout


def raw_blob_delta(before, after):
    """Count raw LF changes with Git's text diff engine, independent of attributes."""
    with tempfile.TemporaryDirectory(prefix="tvlink-diff-") as temporary:
        before_path = Path(temporary) / "before"
        after_path = Path(temporary) / "after"
        before_path.write_bytes(before)
        after_path.write_bytes(after)
        try:
            result = subprocess.run(
                ["git", "-c", "diff.algorithm=myers", "diff", "--no-index", "--numstat",
                 "--text", "--no-ext-diff", "--no-textconv", "--no-renames", "--no-color",
                 "--", os.fspath(before_path), os.fspath(after_path)],
                cwd=temporary, env=_git_environment(), stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
        except OSError as exc:
            raise BudgetError("E_DIFF") from exc
        if result.returncode not in (0, 1):
            raise BudgetError("E_DIFF")
        if not result.stdout:
            return 0, 0
        try:
            added, deleted, _ = result.stdout.rstrip(b"\n").split(b"\t", 2)
            if added == b"-" or deleted == b"-":
                raise ValueError
            return int(added), int(deleted)
        except (ValueError, TypeError) as exc:
            raise BudgetError("E_DIFF") from exc


class BudgetError(RuntimeError):
    pass


@dataclass(frozen=True)
class LedgerReport:
    findings: tuple
    changed_base_paths: int
    added_lines: int
    deleted_lines: int


def evaluate_upstream_hooks(repo, baseline_tree, candidate_tree):
    baseline = _tree_entries(repo, baseline_tree)
    candidate = _tree_entries(repo, candidate_tree)
    changed = [path for path, entry in baseline.items() if candidate.get(path) != entry]
    findings = set()
    added_lines = deleted_lines = 0
    for path in changed:
        if path not in H_PATHS:
            findings.add("P_BUDGET")
        old_mode, old_type, old_oid = baseline[path]
        new = candidate.get(path)
        if old_mode in ("120000", "160000") or new and new[0] in ("120000", "160000"):
            findings.add("P_PATH")
            continue
        old_blob = _blob(repo, old_oid) if old_type == "blob" else b""
        if new is None:
            new_blob = b""
        elif new[1] == "blob":
            new_blob = _blob(repo, new[2])
        else:
            findings.add("P_PATH")
            continue
        added, deleted = raw_blob_delta(old_blob, new_blob)
        added_lines += added
        deleted_lines += deleted
    if len(changed) > 6 or added_lines + deleted_lines > 40:
        findings.add("P_BUDGET")
    return LedgerReport(tuple(sorted(findings)), len(changed), added_lines, deleted_lines)


def validate_fork_inventory(repo, baseline_tree, candidate_tree):
    baseline = _tree_entries(repo, baseline_tree)
    candidate = _tree_entries(repo, candidate_tree)
    findings = []
    for path in sorted(set(candidate) - set(baseline)):
        mode, object_type, oid = candidate[path]
        if mode not in ("100644", "100755") or object_type != "blob" or not _fork_path_allowed(path):
            findings.append("P_PATH")
            continue
        if path == b"CLAUDE.md" and _blob(repo, oid) != b"@AGENTS.md\n":
            findings.append("P_PATH")
    return tuple(findings)


def find_upstream_collisions(repo, baseline_tree, fork_tree, upstream_tree):
    baseline = _tree_entries(repo, baseline_tree)
    fork = _tree_entries(repo, fork_tree)
    upstream = _tree_entries(repo, upstream_tree)
    added_fork_paths = set(fork) - set(baseline)
    upstream_paths = set(upstream)
    conflicts = {
        fork_path
        for fork_path in added_fork_paths
        for upstream_path in upstream_paths
        if fork_path == upstream_path
        or fork_path.startswith(upstream_path + b"/")
        or upstream_path.startswith(fork_path + b"/")
    }
    return tuple("P_COLLISION" for _ in sorted(conflicts))


def resolve_unique_merge_base(repo, candidate, upstream):
    shallow = _git(repo, "rev-parse", "--is-shallow-repository", check=False)
    if shallow.returncode or shallow.stdout.strip() != b"false":
        raise BudgetError("E_BASE")
    result = _git(repo, "merge-base", "--all", candidate, upstream, check=False)
    bases = [line for line in result.stdout.splitlines() if line]
    if result.returncode or len(bases) != 1:
        raise BudgetError("E_BASE")
    return bases[0].decode("ascii")


def _fork_path_allowed(path):
    name = path.decode("utf-8", "surrogateescape")
    if name in ("AGENTS.md", "CLAUDE.md") or name == ".github/workflows/tvlink-guardrails.yml":
        return True
    if name.startswith(("tools/", "design/", "lanlink/")):
        return True
    return re.match(
        r"^app/src/(?:main|test|androidTest)/java/com/lagradost/cloudstream3/tvlink/[^/].*",
        name,
    ) is not None
