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

MODES = ("staged", "message", "commit", "range", "legacy", "pre-push")
STAGED_CAPABILITIES = ("privacy", "budget")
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


def _canonical_upstream_tree(root):
    from budget import BudgetError, resolve_unique_merge_base

    remote = run_git(root, "config", "--get", "remote.upstream.url", check=False)
    if remote.returncode != 0:
        raise BudgetError("E_BASE")
    url = remote.stdout.decode("utf-8", "replace").strip().rstrip("/")
    if url.casefold() not in (
        "https://github.com/recloudstream/cloudstream.git",
        "https://github.com/recloudstream/cloudstream",
    ):
        raise BudgetError("E_BASE")
    upstream = run_git(root, "rev-parse", "--verify", "--quiet", "refs/remotes/upstream/master", check=False)
    head = run_git(root, "rev-parse", "--verify", "--quiet", "HEAD", check=False)
    if upstream.returncode or head.returncode:
        raise BudgetError("E_BASE")
    base = resolve_unique_merge_base(root, head.stdout.strip().decode(), upstream.stdout.strip().decode())
    tree = run_git(root, "rev-parse", "--verify", "--quiet", base + "^{tree}", check=False)
    if tree.returncode:
        raise BudgetError("E_BASE")
    upstream_tree = run_git(root, "rev-parse", "--verify", "--quiet", upstream.stdout.strip().decode() + "^{tree}", check=False)
    if upstream_tree.returncode:
        raise BudgetError("E_BASE")
    return base, tree.stdout.strip().decode("ascii"), upstream_tree.stdout.strip().decode("ascii")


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
        lines = _raw_lf_lines(blob)
        return (blob,), added, 0, ((0, len(lines)),)
    _, object_type, old_oid = previous
    if object_type != "blob":
        return (), 0, 0, ()
    old_blob = run_git(root, "cat-file", "blob", old_oid).stdout
    added, deleted, ranges = raw_line_changes(old_blob, blob)
    if not added:
        return (), 0, deleted, ()
    lines = _raw_lf_lines(blob)
    expanded = []
    for first, last in ranges:
        first = max(0, first - ADJACENT_CONTEXT_LINES)
        last = min(len(lines), last + ADJACENT_CONTEXT_LINES)
        if expanded and first <= expanded[-1][1]:
            expanded[-1] = (expanded[-1][0], max(expanded[-1][1], last))
        else:
            expanded.append((first, last))
    locations = tuple(expanded)
    return tuple(b"\n".join(lines[first:last]) for first, last in locations), added, deleted, locations


def selftest():
    result = run_git(".", "config", "--get", "tvlink.selftest", check=False)
    if result.returncode == 0:
        raise RuntimeError("user Git config was not isolated")
    print("selftest: ok")


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("selftest", "staged", "modes", "capabilities", "message", "legacy", "commit", "range", "pre-push"))
    parser.add_argument("operands", nargs="*")
    parser.add_argument("--explain", action="store_true")
    parser.add_argument("--remediate", action="store_true")
    args = parser.parse_args(argv)
    if args.mode == "modes":
        print("\n".join(MODES))
        return 0
    if args.mode == "capabilities":
        print(json.dumps({"staged": list(STAGED_CAPABILITIES)}, separators=(",", ":")))
        return 0
    try:
        if args.mode == "selftest":
            selftest()
        elif args.mode == "message":
            if len(args.operands) != 1:
                print("E_USAGE count=1", file=sys.stderr)
                return 2
            from history import validate_message_shape, validate_role_trailers
            from privacy import effective_local_terms, scan_local_terms, scan_text
            from red_spec_policy import check_red_spec
            try:
                message = Path(args.operands[0]).read_bytes()
            except OSError:
                raise RuntimeError("E_MESSAGE")
            enrollment = _read_enrollment(".")
            if enrollment is None or not enrollment.get("private_terms"):
                print("E_TERMS count=1", file=sys.stderr)
                return 2
            message_findings = Counter(validate_message_shape(message, (), 0, 0))
            message_findings.update(validate_role_trailers(message))
            message_findings.update(scan_text("commit-message", message).findings)
            terms = effective_local_terms(enrollment["private_terms"])
            message_findings.update(scan_local_terms(message, terms))
            root = os.fsdecode(run_git(".", "rev-parse", "--show-toplevel").stdout).strip()
            head = run_git(root, "rev-parse", "--verify", "--quiet", "HEAD^{tree}", check=False)
            baseline_tree = head.stdout.strip().decode("ascii") if head.returncode == 0 else None
            index_tree = run_git(root, "write-tree").stdout.strip().decode("ascii")
            message_findings.update(check_red_spec(root, baseline_tree, index_tree, message))
            for finding, count in message_findings.items():
                print(f"{finding} count={count}", file=sys.stderr)
            return 1 if message_findings else 0
        elif args.mode == "legacy":
            if len(args.operands) != 1:
                print("E_USAGE count=1", file=sys.stderr)
                return 2
            from history import HistoryError, scan_legacy_history
            enrollment = _read_enrollment(".")
            if enrollment is None or not enrollment.get("private_terms"):
                print("E_TERMS count=1", file=sys.stderr)
                return 2
            remote = run_git(".", "config", "--get", "remote.upstream.url", check=False)
            if remote.returncode != 0 or remote.stdout.decode("utf-8", "replace").strip().rstrip("/").casefold() not in (
                "https://github.com/recloudstream/cloudstream.git",
                "https://github.com/recloudstream/cloudstream",
            ):
                print("E_BASE count=1", file=sys.stderr)
                return 2
            upstream = run_git(".", "rev-parse", "--verify", "--quiet", "refs/remotes/upstream/master", check=False)
            if upstream.returncode:
                print("E_BASE count=1", file=sys.stderr)
                return 2
            try:
                legacy_findings = scan_legacy_history(
                    ".", args.operands[0], args.operands[0], upstream.stdout.strip().decode(),
                    enrollment["private_terms"], enrollment.get("public_ident_names", ()),
                    enrollment.get("trusted_bot_names", ()), enrollment.get("trusted_bot_emails", ()),
                )
            except HistoryError as exc:
                print(f"{str(exc)} count=1", file=sys.stderr)
                return 2
            for finding, count in Counter(legacy_findings).items():
                print(f"{finding} count={count}", file=sys.stderr)
            return 1 if legacy_findings else 0
        elif args.mode in ("commit", "range"):
            from history import HistoryError, check_commit_policy, check_range
            if (args.mode == "commit" and len(args.operands) != 1) or (args.mode == "range" and len(args.operands) != 2):
                print("E_USAGE count=1", file=sys.stderr)
                return 2
            enrollment = _read_enrollment(".")
            if enrollment is None or not enrollment.get("private_terms"):
                print("E_TERMS count=1", file=sys.stderr)
                return 2
            remote = run_git(".", "config", "--get", "remote.upstream.url", check=False)
            upstream = run_git(".", "rev-parse", "--verify", "--quiet", "refs/remotes/upstream/master", check=False)
            if remote.returncode or remote.stdout.decode("utf-8", "replace").strip().rstrip("/").casefold() not in (
                "https://github.com/recloudstream/cloudstream.git",
                "https://github.com/recloudstream/cloudstream",
            ) or upstream.returncode:
                print("E_BASE count=1", file=sys.stderr)
                return 2
            upstream_sha = upstream.stdout.strip().decode("ascii")
            names = enrollment.get("public_ident_names", ())
            bots = enrollment.get("trusted_bot_names", ())
            bot_emails = enrollment.get("trusted_bot_emails", ())
            try:
                if args.mode == "commit":
                    findings = check_commit_policy(
                        ".", args.operands[0], upstream_sha, enrollment["private_terms"],
                        names, bots, bot_emails,
                    )
                else:
                    findings = check_range(
                        ".", args.operands[0], args.operands[1], upstream_sha,
                        enrollment["private_terms"], names, bots, bot_emails,
                    )
            except (HistoryError, RuntimeError) as exc:
                error = str(exc)
                if error in ("P_MERGE", "P_MESSAGE"):
                    print(f"{error} count=1", file=sys.stderr)
                    return 1
                if not re.fullmatch(r"E_[A-Z_]+", error):
                    error = "E_GIT"
                print(f"{error} count=1", file=sys.stderr)
                return 2
            for finding, count in Counter(findings).items():
                print(f"{finding} count={count}", file=sys.stderr)
            return 1 if findings else 0
        elif args.mode == "pre-push":
            from prepush import (
                PushPolicyError, audit_push_updates, consume_remediation_authorization, fetch_upstream_snapshot,
                parse_ref_records, remediate_push, validate_enrollment, validate_push_destination,
            )
            root = os.fsdecode(run_git(".", "rev-parse", "--show-toplevel").stdout).strip()
            enrollment = _read_enrollment(root)
            if enrollment is None:
                print("E_TERMS count=1", file=sys.stderr)
                return 2
            try:
                enrollment = validate_enrollment(root, enrollment)
                if args.remediate:
                    if len(args.operands) != 4:
                        print("E_USAGE count=1", file=sys.stderr)
                        return 2
                    destination, ref, expected_old, replacement = args.operands
                    try:
                        tty = open("/dev/tty", "r+", encoding="utf-8")
                    except OSError:
                        print("E_TTY count=1", file=sys.stderr)
                        return 2
                    with tty:
                        from prepush import remediation_confirmation
                        confirmation = remediation_confirmation(destination, ref, expected_old, replacement)
                        tty.write(f"Type exactly: {confirmation}\n")
                        tty.flush()
                        typed = tty.readline().rstrip("\r\n")
                    upstream_sha = fetch_upstream_snapshot(root)
                    remediate_push(
                        root, destination, ref, expected_old, replacement, typed, enrollment, upstream_sha,
                    )
                    return 0
                if len(args.operands) != 2:
                    print("E_USAGE count=1", file=sys.stderr)
                    return 2
                validate_push_destination(args.operands[1], enrollment["fork_url"])
                updates = parse_ref_records(sys.stdin.buffer.read())
                upstream_sha = fetch_upstream_snapshot(root)
                allowed_rewrite = None
                auth_token = os.environ.get("TVLINK_REMEDIATION_AUTH", "")
                if auth_token and len(updates) == 1:
                    allowed_rewrite = consume_remediation_authorization(
                        root, auth_token, args.operands[1], updates[0],
                    )
                findings = audit_push_updates(
                    root, updates, enrollment, upstream_sha, allow_protected_rewrite=allowed_rewrite,
                )
            except PushPolicyError as exc:
                code = str(exc)
                if not re.fullmatch(r"[PE]_[A-Z_]+", code):
                    code = "E_GIT"
                print(f"{code} count=1", file=sys.stderr)
                return 1 if code.startswith("P_") else 2
            for finding, count in Counter(findings).items():
                print(f"{finding} count={count}", file=sys.stderr)
            return 1 if findings else 0
        else:
            from crypto_policy import scan_crypto_source
            from pairing_dns_lint import check_pairing_dns, is_production_lanlink_source
            from privacy import (
                effective_local_terms, is_opaque_binary, scan_blob_signatures,
                scan_local_terms, scan_path, scan_text, validate_git_ident,
            )

            root = os.fsdecode(run_git(".", "rev-parse", "--show-toplevel").stdout).strip()
            preloaded_index = read_index_entries(root) if args.mode == "staged" else None
            if args.mode == "staged":
                from budget import (
                    BudgetError, evaluate_upstream_hooks, find_upstream_collisions,
                    validate_fork_inventory,
                )
                bootstrap = run_git(root, "config", "--bool", "--get", "tvlink.bootstrap", check=False)
                bootstrap_enabled = bootstrap.returncode == 0 and bootstrap.stdout.strip() == b"true"
                try:
                    _, baseline_tree, upstream_tree = _canonical_upstream_tree(root)
                except BudgetError:
                    if not bootstrap_enabled:
                        raise
                else:
                    index_tree = run_git(root, "write-tree").stdout.strip().decode("ascii")
                    hook_report = evaluate_upstream_hooks(root, baseline_tree, index_tree)
                    fork_findings = validate_fork_inventory(root, baseline_tree, index_tree)
                    collisions = find_upstream_collisions(root, baseline_tree, index_tree, upstream_tree)
                    for finding, count in Counter((*hook_report.findings, *fork_findings, *collisions)).items():
                        print(f"{finding} count={count}", file=sys.stderr)
                    if hook_report.findings or fork_findings or collisions:
                        return 1
            enrollment = _read_enrollment(root)
            if args.mode == "staged" and enrollment is None and not bootstrap_enabled:
                raise EnrollmentError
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
            indexed = {path: (mode, oid) for mode, oid, _, path in preloaded_index}
            head_entries = _head_entries(root)
            findings = Counter()
            waivers = Counter()
            explanation_items = []
            lanlink_sources = {}
            for mode, oid, stage, raw_path in preloaded_index:
                path_text = os.fsdecode(raw_path)
                if mode not in ("100644", "100755") or not is_production_lanlink_source(path_text):
                    continue
                lanlink_sources[path_text] = run_git(root, "cat-file", "blob", oid).stdout.decode("utf-8", "replace")
            findings.update(check_pairing_dns(lanlink_sources))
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
                segments, added_lines, _, locations = _introduced_segments(root, path, blob, head_entries)
                if not added_lines:
                    continue
                findings.update(scan_crypto_source(os.fsdecode(path), blob.decode("utf-8", "replace")))
                for segment_index, segment in enumerate(segments):
                    result = scan_text(os.fsdecode(path), segment, include_signatures=False)
                    findings.update(result.findings)
                    if local_terms is not None:
                        findings.update(scan_local_terms(segment, local_terms))
                    if result.waiver_count:
                        waivers["P_IP"] += result.waiver_count
                    if args.explain and sys.stderr.isatty():
                        from privacy import format_local_explanations
                        first_line, _ = locations[segment_index]
                        for offset, line in enumerate(segment.splitlines(), 1):
                            line_findings = scan_text(os.fsdecode(path), line, include_signatures=False).findings
                            if local_terms is not None and scan_local_terms(line, local_terms):
                                line_findings = (*line_findings, "P_TERM")
                            explanation_items.extend(
                                (finding, os.fsdecode(path), first_line + offset, line)
                                for finding in line_findings
                            )
            for rule_id, count in sorted(findings.items()):
                print(f"{rule_id} count={count}", file=sys.stderr)
            for rule_id, count in sorted(waivers.items()):
                print(f"{rule_id}_WAIVER count={count}", file=sys.stderr)
            if findings and args.explain and sys.stderr.isatty():
                from privacy import format_local_explanations
                explanation = format_local_explanations(explanation_items, tty=True)
                if explanation:
                    print(explanation, file=sys.stderr)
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
    except RuntimeError as exc:
        code = str(exc)
        if not re.fullmatch(r"E_[A-Z_]+", code):
            code = "E_GIT"
        print(f"{code} count=1", file=sys.stderr)
        return 2
    except (RuntimeError, OSError):
        print("E_GIT count=1", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
