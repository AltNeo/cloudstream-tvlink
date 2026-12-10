"""Trusted-base GitHub policy helpers for T00a."""

import os
import argparse
import json
import re
import subprocess
import sys


class CiError(RuntimeError):
    pass


def _git(repo, *args):
    try:
        result = subprocess.run(
            ["git", "-C", os.fspath(repo), *args],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
    except OSError as exc:
        raise CiError("E_GIT") from exc
    if result.returncode:
        raise CiError("E_GIT")
    return result.stdout


def _git_checked(repo, *args):
    try:
        return _git(repo, *args)
    except CiError as exc:
        raise CiError("E_GIT") from exc


def protected_blob(repo, commit, path):
    if os.path.isabs(path) or ".." in path.split("/") or "\0" in path:
        raise CiError("E_PATH")
    require_history(repo, commit)
    try:
        return _git(repo, "show", f"{commit}:{path}")
    except CiError as exc:
        raise CiError("E_HISTORY") from exc


def require_history(repo, *commits):
    for commit in commits:
        if not isinstance(commit, str) or not re.fullmatch(r"[0-9a-fA-F]{40}|[0-9a-fA-F]{64}", commit):
            raise CiError("E_HISTORY")
        try:
            _git(repo, "cat-file", "-e", commit + "^{commit}")
        except CiError as exc:
            raise CiError("E_HISTORY") from exc


def fetch_pr_head(repo, number, expected_sha):
    if not isinstance(number, int) or number < 1:
        raise CiError("E_EVENT")
    _git_checked(repo, "fetch", "--no-tags", "origin", f"refs/pull/{number}/head")
    fetched = _git_checked(repo, "rev-parse", "--verify", "FETCH_HEAD^{commit}").decode().strip()
    require_history(repo, expected_sha, fetched)
    if fetched != expected_sha:
        raise CiError("E_HEAD")
    return fetched


def run_policy(repo, event_path):
    try:
        event = json.loads(open(event_path, encoding="utf-8").read())
        pull = event["pull_request"]
        number = event["number"]
        base_sha = pull["base"]["sha"]
        head_sha = pull["head"]["sha"]
    except (OSError, UnicodeError, json.JSONDecodeError, KeyError, TypeError) as exc:
        raise CiError("E_EVENT") from exc
    require_history(repo, base_sha)
    fetch_pr_head(repo, number, head_sha)
    return {"base": base_sha, "head": head_sha}


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("policy",))
    parser.add_argument("--event", required=True)
    args = parser.parse_args(argv)
    try:
        result = run_policy(".", args.event)
    except CiError as exc:
        code = str(exc)
        if not re.fullmatch(r"E_[A-Z_]+", code):
            code = "E_GIT"
        print(f"{code} count=1", file=sys.stderr)
        return 2
    print(f"policy inputs available for {result['head']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())


def validate_task_history(repo, base_sha, head_sha):
    raise NotImplementedError("TVLINK-RED:ci_tooling_change_requires_approved_base_scope")


def validate_tooling_approval(repo, base_sha, head_sha, head_approved):
    raise NotImplementedError("TVLINK-RED:ci_policy_flags_workflow_or_checker_change")
