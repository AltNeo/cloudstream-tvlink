#!/usr/bin/env python3
"""Early T00a checker modes for index validation and setup bootstrap."""

import argparse
from collections import Counter
import json
import os
from pathlib import Path
import re
import subprocess
import sys

from index import IndexFormatError, UnmergedIndexError, read_index_entries, run_git

MODES = ("staged",)
ADJACENT_CONTEXT_LINES = 2


class EnrollmentError(RuntimeError):
    pass


def _read_enrollment(root):
    info = os.fsdecode(run_git(root, "rev-parse", "--git-path", "info").stdout).strip()
    info_path = Path(info)
    if not info_path.is_absolute():
        info_path = Path(root) / info_path
    path = info_path / "tvlink-enrollment.json"
    if not path.exists():
        return None
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        raise EnrollmentError from exc
    if not isinstance(value, dict):
        raise EnrollmentError
    fields = {
        "private_terms": "E_TERMS",
        "public_ident_names": "E_IDENT",
        "trusted_bot_names": "E_IDENT",
        "trusted_bot_emails": "E_IDENT",
    }
    for field in fields:
        entries = value.get(field, [])
        if not isinstance(entries, list) or any(not isinstance(item, str) for item in entries):
            raise EnrollmentError
        if field == "private_terms" and entries and not any(item.strip() for item in entries):
            raise EnrollmentError
    return value


def _git_identity(root, variable):
    env = dict(os.environ)
    for key in list(env):
        if key in ("GIT_CONFIG_PARAMETERS", "GIT_CONFIG_COUNT") or key.startswith(("GIT_CONFIG_KEY_", "GIT_CONFIG_VALUE_")):
            env.pop(key)
    try:
        result = subprocess.run(
            ["git", "-C", os.fspath(root), "var", variable], env=env,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
    except OSError as exc:
        raise RuntimeError("git identity unavailable") from exc
    if result.returncode:
        raise RuntimeError("git identity unavailable")
    match = re.fullmatch(rb"(.*) <([^<>]+)> [0-9]+ [+-][0-9]{4}\n?", result.stdout)
    if not match:
        raise RuntimeError("git identity malformed")
    return os.fsdecode(match.group(1)), os.fsdecode(match.group(2))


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
    if previous is None or previous[0] not in ("100644", "100755"):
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
            from privacy import (
                effective_local_terms, is_opaque_binary, scan_blob_signatures,
                scan_local_terms, scan_path, scan_text, validate_git_ident,
            )

            root = os.fsdecode(run_git(".", "rev-parse", "--show-toplevel").stdout).strip()
            enrollment = _read_enrollment(root)
            local_terms = None
            if enrollment is not None:
                public_names = enrollment.get("public_ident_names", [])
                bot_names = enrollment.get("trusted_bot_names", [])
                bot_emails = enrollment.get("trusted_bot_emails", [])
                for variable in ("GIT_AUTHOR_IDENT", "GIT_COMMITTER_IDENT"):
                    ident_name, ident_email = _git_identity(root, variable)
                    identity_findings = validate_git_ident(
                        ident_name, ident_email, public_names, bot_names, bot_emails,
                    )
                    if identity_findings:
                        for finding in identity_findings:
                            print(f"{finding} count=1", file=sys.stderr)
                        return 1
                configured_terms = enrollment.get("private_terms", [])
                if configured_terms:
                    local_terms = effective_local_terms(configured_terms)
            raw_paths = run_git(
                root, "diff", "--cached", "--no-renames", "--no-ext-diff",
                "--no-textconv", "--name-only", "-z", "--", ":/",
            ).stdout
            changed_paths = {path for path in raw_paths.split(b"\0") if path}
            indexed = {path: (mode, oid) for mode, oid, _, path in read_index_entries(root)}
            head_entries = _head_entries(root)
            findings = Counter()
            waivers = Counter()
            for path in sorted(changed_paths):
                entry = indexed.get(path)
                if entry is None:
                    continue
                path_findings = scan_path(os.fsdecode(path), path not in head_entries)
                findings.update(path_findings)
                if local_terms is not None:
                    findings.update(scan_local_terms(os.fsdecode(path), local_terms))
                mode, oid = entry
                if mode in ("120000", "160000"):
                    if "P_PATH" not in path_findings:
                        findings["P_PATH"] += 1
                    continue
                blob = run_git(root, "cat-file", "blob", oid).stdout
                findings.update(scan_blob_signatures(blob))
                if is_opaque_binary(blob):
                    if "P_PATH" not in path_findings:
                        findings["P_PATH"] += 1
                    continue
                segments, added_lines, _ = _introduced_segments(root, path, blob, head_entries)
                if not added_lines:
                    continue
                for segment in segments:
                    result = scan_text(os.fsdecode(path), segment, include_signatures=False)
                    findings.update(result.findings)
                    if local_terms is not None:
                        findings.update(scan_local_terms(segment, local_terms))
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
    except EnrollmentError:
        print("E_TERMS count=1", file=sys.stderr)
        return 2
    except (RuntimeError, OSError):
        print("E_GIT count=1", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
