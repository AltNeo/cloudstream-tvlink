"""Pre-push ref checks for T00a."""

from dataclasses import dataclass
import re
import subprocess
from urllib.parse import urlsplit, urlunsplit

try:
    from index import run_git
    from privacy import scan_text
except ImportError:
    from .index import run_git
    from .privacy import scan_text


class PushPolicyError(RuntimeError):
    pass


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
    if not updates:
        raise PushPolicyError("E_REF")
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
