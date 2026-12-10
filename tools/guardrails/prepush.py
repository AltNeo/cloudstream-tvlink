"""Pre-push ref checks for T00a."""

from dataclasses import dataclass
from collections import Counter
import re
from urllib.parse import urlsplit, urlunsplit

try:
    from budget import _git
    from history import HistoryError, _check_budget_ledgers, check_commit_policy, range_commits
    from index import run_git
    from privacy import scan_text
except ImportError:
    from .budget import _git
    from .history import HistoryError, _check_budget_ledgers, check_commit_policy, range_commits
    from .index import run_git
    from .privacy import scan_text


class PushPolicyError(RuntimeError):
    pass


CANONICAL_UPSTREAM = "https://github.com/recloudstream/cloudstream.git"


@dataclass(frozen=True)
class RefUpdate:
    local_ref: str
    local_sha: str
    remote_ref: str
    remote_sha: str


def _normalize_remote(url):
    value = url.strip()
    if not value:
        return ""
    parts = urlsplit(value)
    if parts.scheme:
        return urlunsplit((parts.scheme.casefold(), parts.netloc.casefold(), parts.path.rstrip("/"), "", ""))
    return value.rstrip("/")


def parse_ref_records(raw):
    if isinstance(raw, str):
        raw = raw.encode("utf-8")
    updates = []
    for record in raw.splitlines():
        fields = record.split()
        if len(fields) != 4:
            raise PushPolicyError("E_REF")
        local_ref, local_sha, remote_ref, remote_sha = fields
        if not local_ref.startswith(b"refs/") or not remote_ref.startswith(b"refs/"):
            raise PushPolicyError("E_REF")
        if not re.fullmatch(rb"[0-9a-fA-F]{40}|[0-9a-fA-F]{64}", local_sha):
            raise PushPolicyError("E_REF")
        if not re.fullmatch(rb"[0-9a-fA-F]{40}|[0-9a-fA-F]{64}", remote_sha):
            raise PushPolicyError("E_REF")
        if len(local_sha) != len(remote_sha):
            raise PushPolicyError("E_REF")
        updates.append(RefUpdate(*(field.decode("ascii") for field in fields)))
    return tuple(updates)


def validate_push_destination(remote_url, enrolled_url):
    if not enrolled_url or _normalize_remote(remote_url) != _normalize_remote(enrolled_url):
        raise PushPolicyError("P_DESTINATION")


def check_ref_names(local_ref, remote_ref):
    findings = []
    for ref in (local_ref, remote_ref):
        if not ref.startswith("refs/heads/"):
            findings.append("P_REF")
        findings.extend(scan_text("ref-name", ref).findings)
    return tuple(findings)


def protected_update_is_fast_forward(repo, old_sha, new_sha):
    if set(old_sha) == {"0"}:
        return True
    if set(new_sha) == {"0"}:
        return False
    try:
        result = run_git(repo, "merge-base", "--is-ancestor", old_sha, new_sha, check=False)
    except RuntimeError:
        return False
    return result.returncode == 0


def validate_enrollment(repo, value):
    required = ("fork_url", "protected_ref", "audited_boundary", "private_terms", "public_ident_names")
    if not isinstance(value, dict) or any(key not in value for key in required):
        raise PushPolicyError("E_ENROLLMENT")
    fork_url = value["fork_url"]
    parsed_url = urlsplit(fork_url) if isinstance(fork_url, str) else None
    if not isinstance(fork_url, str) or not (
        parsed_url.scheme.casefold() in ("https", "ssh") and parsed_url.hostname and parsed_url.path
        and parsed_url.username is None and parsed_url.password is None and not parsed_url.query and not parsed_url.fragment
    ):
        raise PushPolicyError("E_ENROLLMENT")
    if value["protected_ref"] != "refs/heads/lan-mobile-control":
        raise PushPolicyError("E_ENROLLMENT")
    if not isinstance(value["audited_boundary"], str) or not re.fullmatch(
        r"[0-9a-fA-F]{40}|[0-9a-fA-F]{64}", value["audited_boundary"],
    ):
        raise PushPolicyError("E_BASE")
    for field in ("private_terms", "public_ident_names", "trusted_bot_names", "trusted_bot_emails"):
        entries = value.get(field, [])
        if not isinstance(entries, list) or any(not isinstance(item, str) for item in entries):
            raise PushPolicyError("E_ENROLLMENT")
        if field in ("private_terms", "public_ident_names") and not any(item.strip() for item in entries):
            raise PushPolicyError("E_TERMS" if field == "private_terms" else "E_IDENT")
    try:
        run_git(repo, "cat-file", "-e", value["audited_boundary"] + "^{commit}")
    except RuntimeError as exc:
        raise PushPolicyError("E_BASE") from exc
    return value


def fetch_upstream_snapshot(repo):
    result = run_git(repo, "fetch", "--no-tags", CANONICAL_UPSTREAM, "refs/heads/master", check=False)
    if result.returncode:
        raise PushPolicyError("E_BASE")
    try:
        return run_git(repo, "rev-parse", "--verify", "FETCH_HEAD^{commit}").stdout.decode().strip()
    except RuntimeError as exc:
        raise PushPolicyError("E_BASE") from exc


def audit_push_updates(repo, updates, enrollment, upstream_sha):
    enrollment = validate_enrollment(repo, enrollment)
    try:
        run_git(repo, "cat-file", "-e", upstream_sha + "^{commit}")
    except RuntimeError as exc:
        raise PushPolicyError("E_BASE") from exc
    findings = Counter()
    seen_commits = set()
    boundary = enrollment["audited_boundary"]
    protected_ref = enrollment["protected_ref"]
    for update in updates:
        if not update.local_ref.startswith("refs/heads/"):
            findings["P_REF"] += 1
        if not (update.remote_ref == protected_ref or update.remote_ref.startswith("refs/heads/tvlink/")):
            findings["P_REF"] += 1
        findings.update(check_ref_names(update.local_ref, update.remote_ref))
        if findings.get("P_REF"):
            continue
        if set(update.local_sha) == {"0"}:
            findings["P_REF"] += 1
            continue
        try:
            run_git(repo, "cat-file", "-e", update.local_sha + "^{commit}")
            if set(update.remote_sha) != {"0"}:
                run_git(repo, "cat-file", "-e", update.remote_sha + "^{commit}")
        except RuntimeError as exc:
            raise PushPolicyError("E_GIT") from exc
        is_new = set(update.remote_sha) == {"0"}
        is_ff = protected_update_is_fast_forward(repo, update.remote_sha, update.local_sha)
        protected = update.remote_ref == protected_ref
        if protected and not is_ff:
            findings["P_NON_FF"] += 1
        rescan = is_new or (not is_ff and update.remote_ref.startswith("refs/heads/tvlink/"))
        if rescan:
            try:
                commits = range_commits(repo, boundary, update.local_sha, upstream_sha)
            except HistoryError:
                commits_raw = _git(repo, "rev-list", "--reverse", "--topo-order", update.local_sha, "^" + upstream_sha)
                commits = tuple(line.decode("ascii") for line in commits_raw.stdout.splitlines())
        else:
            result = _git(repo, "rev-list", "--reverse", "--topo-order", update.local_sha,
                          "^" + update.remote_sha, "^" + upstream_sha)
            commits = tuple(line.decode("ascii") for line in result.stdout.splitlines())
        for commit in commits:
            if commit in seen_commits:
                continue
            seen_commits.add(commit)
            findings.update(check_commit_policy(
                repo, commit, upstream_sha, enrollment["private_terms"],
                enrollment["public_ident_names"], enrollment.get("trusted_bot_names", ()),
                enrollment.get("trusted_bot_emails", ()),
            ))
        findings.update(_check_budget_ledgers(repo, update.local_sha, upstream_sha))
    return tuple(sorted(findings.elements()))


def remediation_confirmation(destination, ref, old_sha, new_sha):
    return f"REMEDIATE {destination} {ref} {old_sha} {new_sha}"


def remediate_push(repo, destination, ref, expected_old, replacement, confirmation, enrollment, upstream_sha):
    raise NotImplementedError("TVLINK-RED:prepush_remediation_exact_lease")
