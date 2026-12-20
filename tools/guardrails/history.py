"""History traversal and full legacy audit for T00a."""

import os
import re
from collections import Counter
import subprocess

try:
    from budget import (
        BudgetError, _git, _tree_entries, evaluate_upstream_hooks, find_upstream_collisions,
        raw_blob_delta, resolve_unique_merge_base, validate_fork_inventory,
    )
    from pairing_dns_lint import check_pairing_dns, is_production_lanlink_source
    from privacy import effective_local_terms, is_opaque_binary, scan_blob_signatures, scan_local_terms, scan_path, scan_text, validate_git_ident
    from red_spec_policy import check_red_spec
except ImportError:
    from .budget import (
        BudgetError, _git, _tree_entries, evaluate_upstream_hooks, find_upstream_collisions,
        raw_blob_delta, resolve_unique_merge_base, validate_fork_inventory,
    )
    from .pairing_dns_lint import check_pairing_dns, is_production_lanlink_source
    from .privacy import effective_local_terms, is_opaque_binary, scan_blob_signatures, scan_local_terms, scan_path, scan_text, validate_git_ident
    from .red_spec_policy import check_red_spec


class HistoryError(RuntimeError):
    pass


def range_commits(repo, boundary, head, upstream):
    if _git(repo, "merge-base", "--is-ancestor", boundary, head, check=False).returncode:
        raise HistoryError("E_BASE")
    if _git(repo, "cat-file", "-e", upstream, check=False).returncode:
        raise HistoryError("E_BASE")
    result = _git(repo, "rev-list", "--reverse", "--topo-order", head, "^" + boundary, "^" + upstream)
    return tuple(line.decode("ascii") for line in result.stdout.splitlines())


ROLE_TRAILERS = {
    "feat": ("Gatekeeper", "Implemented-By"),
    "fix": ("Gatekeeper", "Implemented-By"),
    "test": ("Gatekeeper",),
}


def _validate_role_trailers(text, kind):
    lines = text.splitlines()
    while lines and not lines[-1].strip():
        lines.pop()
    last_blank = -1
    for index, line in enumerate(lines):
        if not line.strip():
            last_blank = index
    block = lines[last_blank + 1:]
    separated = last_blank >= 0
    required = ROLE_TRAILERS.get(kind, ())
    entries = {}
    malformed = False
    for line in block:
        match = re.fullmatch(r"([A-Za-z0-9-]+):[ \t]*(\S.*)", line.strip())
        if match:
            key, value = match.group(1), match.group(2).strip()
            if key in ("Gatekeeper", "Implemented-By"):
                entries.setdefault(key, []).append(value)
            if required and not value:
                malformed = True
            continue
        stripped = line.strip()
        if re.match(r"(?:Gatekeeper|Implemented-By)(?:$|\b)", stripped):
            malformed = True
        elif required:
            malformed = True
    if malformed:
        return False
    if any(len(values) > 1 for values in entries.values()):
        return False
    if not required:
        return True
    if not separated or not block:
        return False
    if any(key not in entries or len(entries[key]) != 1 or not entries[key][0] for key in required):
        return False
    if len(required) == 2 and entries["Gatekeeper"][0] == entries["Implemented-By"][0]:
        return False
    return True


def validate_role_trailers(message):
    text = message.decode("utf-8", "replace") if isinstance(message, bytes) else str(message)
    subject = text.splitlines()[0] if text.splitlines() else ""
    match = re.fullmatch(r"(feat|fix|chore|docs|test|refactor|build|ci|perf)(?:\([a-z0-9-]+\))?: .+", subject)
    if match and not _validate_role_trailers(text, match.group(1)):
        return ("P_MESSAGE",)
    return ()


def validate_message_shape(message, changed_paths, added_lines, deleted_lines):
    text = message.decode("utf-8", "replace") if isinstance(message, bytes) else str(message)
    subject = text.splitlines()[0] if text.splitlines() else ""
    findings = []
    if not re.fullmatch(r"(?:feat|fix|chore|docs|test|refactor|build|ci|perf)(?:\([a-z0-9-]+\))?: .+", subject):
        findings.append("P_MESSAGE")
    if len(set(changed_paths)) > 12 or added_lines + deleted_lines > 350:
        findings.append("P_BUDGET")
    return tuple(findings)


def scan_legacy_history(repo, boundary, head, upstream, configured_terms, public_names=(), trusted_bot_names=(), trusted_bot_emails=()):
    terms = effective_local_terms(configured_terms)
    result = _git(repo, "rev-list", "--topo-order", head, "^" + upstream)
    commits = [line.decode("ascii") for line in result.stdout.splitlines()]
    if result.returncode or boundary not in commits:
        raise HistoryError("E_BASE")
    findings = Counter()
    for commit in commits:
        fmt = "%B%x00%an%x00%ae%x00%cn%x00%ce"
        fields = _git(repo, "show", "-s", "--format=" + fmt, commit).stdout.rstrip(b"\n").split(b"\0")
        if len(fields) != 5:
            raise HistoryError("E_GIT")
        message, author_name, author_email, committer_name, committer_email = fields
        findings.update(scan_text("commit-message", message).findings)
        findings.update(scan_local_terms(message, terms))
        for name, email in ((author_name, author_email), (committer_name, committer_email)):
            findings.update(validate_git_ident(os.fsdecode(name), os.fsdecode(email), public_names, trusted_bot_names, trusted_bot_emails))
            ident = name + b" <" + email + b">"
            findings.update(scan_text("commit-ident", ident).findings)
        baseline = resolve_unique_merge_base(repo, commit, upstream)
        baseline_tree = _git(repo, "rev-parse", baseline + "^{tree}").stdout.strip().decode("ascii")
        tree = _git(repo, "rev-parse", commit + "^{tree}").stdout.strip().decode("ascii")
        before, after = _tree_entries(repo, baseline_tree), _tree_entries(repo, tree)
        for path, (mode, kind, oid) in after.items():
            if before.get(path) == after[path]:
                continue
            path_text = os.fsdecode(path)
            findings.update(scan_path(path_text, False))
            findings.update(scan_local_terms(path, terms))
            if mode in ("120000", "160000") or kind != "blob":
                findings["P_PATH"] += 1
                continue
            blob = _git(repo, "cat-file", "blob", oid).stdout
            findings.update(scan_blob_signatures(blob))
            if is_opaque_binary(blob):
                findings["P_PATH"] += 1
                continue
            findings.update(scan_text(path_text, blob, include_signatures=False).findings)
            findings.update(scan_local_terms(blob, terms))
    return tuple(sorted(findings))


def _commit_delta(repo, commit):
    parents = _git(repo, "rev-list", "--parents", "-n", "1", commit).stdout.split()
    parent = parents[1].decode("ascii") if len(parents) > 1 else None
    candidate_tree = _git(repo, "rev-parse", commit + "^{tree}").stdout.strip().decode("ascii")
    if parent:
        baseline_tree = _git(repo, "rev-parse", parent + "^{tree}").stdout.strip().decode("ascii")
    else:
        baseline_tree = _git(repo, "hash-object", "-t", "tree", "--stdin", input=b"").stdout.strip().decode("ascii")
    before, after = _tree_entries(repo, baseline_tree), _tree_entries(repo, candidate_tree)
    paths = sorted(path for path in set(before) | set(after) if before.get(path) != after.get(path))
    added = deleted = 0
    for path in paths:
        old, new = before.get(path), after.get(path)
        old_blob = _git(repo, "cat-file", "blob", old[2]).stdout if old and old[1] == "blob" else b""
        new_blob = _git(repo, "cat-file", "blob", new[2]).stdout if new and new[1] == "blob" else b""
        plus, minus = raw_blob_delta(old_blob, new_blob)
        added += plus
        deleted += minus
    return paths, added, deleted


def _lanlink_dns_findings(repo, entries):
    sources = {}
    for path, entry in entries.items():
        mode, kind, oid = entry
        path_text = os.fsdecode(path)
        if mode not in ("100644", "100755") or kind != "blob":
            continue
        if not is_production_lanlink_source(path_text):
            continue
        sources[path_text] = _git(repo, "cat-file", "blob", oid).stdout.decode("utf-8", "replace")
    return check_pairing_dns(sources)


def check_commit(repo, commit, configured_terms, public_names=(), trusted_bot_names=(), trusted_bot_emails=()):
    fmt = "%B%x00%an%x00%ae%x00%cn%x00%ce"
    fields = _git(repo, "show", "-s", "--format=" + fmt, commit).stdout.rstrip(b"\n").split(b"\0")
    if len(fields) != 5:
        raise HistoryError("E_GIT")
    message, author_name, author_email, committer_name, committer_email = fields
    paths, added, deleted = _commit_delta(repo, commit)
    parents = _git(repo, "rev-list", "--parents", "-n", "1", commit).stdout.split()
    baseline_tree = (
        _git(repo, "rev-parse", parents[1].decode("ascii") + "^{tree}").stdout.strip().decode("ascii")
        if len(parents) > 1 else None
    )
    candidate_tree = _git(repo, "rev-parse", commit + "^{tree}").stdout.strip().decode("ascii")
    findings = Counter(validate_message_shape(message, paths, added, deleted))
    findings.update(check_red_spec(repo, baseline_tree, candidate_tree, message))
    findings.update(validate_git_ident(os.fsdecode(author_name), os.fsdecode(author_email), public_names, trusted_bot_names, trusted_bot_emails))
    findings.update(validate_git_ident(os.fsdecode(committer_name), os.fsdecode(committer_email), public_names, trusted_bot_names, trusted_bot_emails))
    metadata = message + b"\n" + author_name + b" <" + author_email + b">\n" + committer_name + b" <" + committer_email + b">"
    findings.update(scan_text("commit-message", metadata).findings)
    terms = effective_local_terms(configured_terms)
    findings.update(scan_local_terms(message, terms))
    findings.update(scan_commit_delta(repo, commit, configured_terms))
    return tuple(sorted(findings))


def _check_budget_ledgers(repo, candidate, upstream):
    baseline = resolve_unique_merge_base(repo, candidate, upstream)
    baseline_tree = _git(repo, "rev-parse", baseline + "^{tree}").stdout.strip().decode("ascii")
    candidate_tree = _git(repo, "rev-parse", candidate + "^{tree}").stdout.strip().decode("ascii")
    upstream_tree = _git(repo, "rev-parse", upstream + "^{tree}").stdout.strip().decode("ascii")
    findings = Counter(evaluate_upstream_hooks(repo, baseline_tree, candidate_tree).findings)
    findings.update(validate_fork_inventory(repo, baseline_tree, candidate_tree))
    findings.update(find_upstream_collisions(repo, baseline_tree, candidate_tree, upstream_tree))
    return findings


def _check_sync_metadata(repo, commit, configured_terms, public_names, trusted_bot_names, trusted_bot_emails):
    fmt = "%B%x00%an%x00%ae%x00%cn%x00%ce"
    fields = _git(repo, "show", "-s", "--format=" + fmt, commit).stdout.rstrip(b"\n").split(b"\0")
    if len(fields) != 5:
        raise HistoryError("E_GIT")
    message, author_name, author_email, committer_name, committer_email = fields
    findings = Counter(validate_message_shape(message, (), 0, 0))
    findings.update(validate_git_ident(os.fsdecode(author_name), os.fsdecode(author_email), public_names, trusted_bot_names, trusted_bot_emails))
    findings.update(validate_git_ident(os.fsdecode(committer_name), os.fsdecode(committer_email), public_names, trusted_bot_names, trusted_bot_emails))
    metadata = message + b"\n" + author_name + b" <" + author_email + b">\n" + committer_name + b" <" + committer_email + b">"
    findings.update(scan_text("commit-message", metadata).findings)
    findings.update(scan_local_terms(message, effective_local_terms(configured_terms)))
    return findings


def check_commit_policy(repo, commit, upstream, configured_terms, public_names=(), trusted_bot_names=(), trusted_bot_emails=()):
    parents = _git(repo, "rev-list", "--parents", "-n", "1", commit).stdout.split()
    if len(parents) > 3:
        return ("P_MERGE",)
    if len(parents) != 3:
        findings = Counter(check_commit(repo, commit, configured_terms, public_names, trusted_bot_names, trusted_bot_emails))
        findings.update(_check_budget_ledgers(repo, commit, upstream))
        return tuple(sorted(findings))
    try:
        from sync import (
            automatic_merge_tree, scan_sync_privacy, sync_resolution_delta, sync_resolution_paths,
            validate_presync_collisions, validate_sync_shape,
        )
    except ImportError:
        from .sync import (
            automatic_merge_tree, scan_sync_privacy, sync_resolution_delta, sync_resolution_paths,
            validate_presync_collisions, validate_sync_shape,
        )
    first, second = validate_sync_shape(repo, commit, upstream)
    baseline = resolve_unique_merge_base(repo, first, upstream)
    baseline_tree = _git(repo, "rev-parse", baseline + "^{tree}").stdout.strip().decode("ascii")
    fork_tree = _git(repo, "rev-parse", first + "^{tree}").stdout.strip().decode("ascii")
    upstream_tree = _git(repo, "rev-parse", upstream + "^{tree}").stdout.strip().decode("ascii")
    recorded_tree = _git(repo, "rev-parse", commit + "^{tree}").stdout.strip().decode("ascii")
    findings = _check_sync_metadata(repo, commit, configured_terms, public_names, trusted_bot_names, trusted_bot_emails)
    findings.update(_lanlink_dns_findings(repo, _tree_entries(repo, recorded_tree)))
    findings.update(validate_presync_collisions(repo, baseline_tree, fork_tree, upstream_tree))
    automatic = automatic_merge_tree(repo, first, second)
    added, deleted = sync_resolution_delta(repo, automatic, recorded_tree)
    if len(sync_resolution_paths(repo, automatic, recorded_tree)) > 12 or added + deleted > 350:
        findings["P_BUDGET"] += 1
    findings.update(scan_sync_privacy(repo, automatic, recorded_tree, configured_terms))
    findings.update(_check_budget_ledgers(repo, commit, upstream))
    return tuple(sorted(findings))


def check_range(repo, boundary, head, upstream, configured_terms, public_names=(), trusted_bot_names=(), trusted_bot_emails=()):
    commits = range_commits(repo, boundary, head, upstream)
    findings = Counter()
    for commit in commits:
        findings.update(check_commit_policy(
            repo, commit, upstream, configured_terms, public_names, trusted_bot_names, trusted_bot_emails,
        ))
    for finding, count in _check_budget_ledgers(repo, head, upstream).items():
        if not findings[finding]:
            findings[finding] = count
    return tuple(sorted(findings))


def scan_commit_delta(repo, commit, configured_terms):
    try:
        from privacy import _raw_lf_lines, raw_line_changes
    except ImportError:
        from .privacy import _raw_lf_lines, raw_line_changes
    parents = _git(repo, "rev-list", "--parents", "-n", "1", commit).stdout.split()
    parent = parents[1].decode("ascii") if len(parents) > 1 else None
    baseline_tree = _git(repo, "rev-parse", parent + "^{tree}").stdout.strip().decode("ascii") if parent else _git(repo, "hash-object", "-t", "tree", "--stdin", input=b"").stdout.strip().decode("ascii")
    candidate_tree = _git(repo, "rev-parse", commit + "^{tree}").stdout.strip().decode("ascii")
    before, after = _tree_entries(repo, baseline_tree), _tree_entries(repo, candidate_tree)
    terms = effective_local_terms(configured_terms)
    findings = Counter()
    for path in sorted(set(before) | set(after)):
        previous, candidate = before.get(path), after.get(path)
        if previous == candidate or candidate is None:
            continue
        path_text = os.fsdecode(path)
        findings.update(scan_path(path_text, previous is None))
        findings.update(scan_local_terms(path, terms))
        mode, kind, oid = candidate
        if mode in ("120000", "160000") or kind != "blob":
            findings["P_PATH"] += 1
            continue
        blob = _git(repo, "cat-file", "blob", oid).stdout
        findings.update(scan_blob_signatures(blob))
        if is_opaque_binary(blob):
            findings["P_PATH"] += 1
            continue
        if previous is None or previous[0] not in ("100644", "100755") or previous[1] != "blob":
            segments = (blob,)
        else:
            old_blob = _git(repo, "cat-file", "blob", previous[2]).stdout
            added_lines, _, ranges = raw_line_changes(old_blob, blob)
            if not added_lines:
                continue
            lines = _raw_lf_lines(blob)
            expanded = []
            for first, last in ranges:
                first = max(0, first - 2)
                last = min(len(lines), last + 2)
                if expanded and first <= expanded[-1][1]:
                    expanded[-1] = (expanded[-1][0], max(expanded[-1][1], last))
                else:
                    expanded.append((first, last))
            segments = tuple(b"\n".join(lines[first:last]) for first, last in expanded)
        for segment in segments:
            findings.update(scan_text(path_text, segment).findings)
            findings.update(scan_local_terms(segment, terms))
    findings.update(_lanlink_dns_findings(repo, after))
    return tuple(sorted(findings))
