"""Pre-push ref checks for T00a."""

from dataclasses import dataclass
from collections import Counter
import os
import re
import json
import secrets
import stat
import subprocess
from urllib.parse import urlsplit, urlunsplit

try:
    from budget import _git
    from history import HistoryError, _check_budget_ledgers, check_commit_policy, range_commits
    from index import git_environment, run_git
    from privacy import scan_text
except ImportError:
    from .budget import _git
    from .history import HistoryError, _check_budget_ledgers, check_commit_policy, range_commits
    from .index import git_environment, run_git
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
    try:
        parts = urlsplit(value)
    except ValueError:
        return ""
    if parts.scheme:
        if parts.username is not None or parts.password is not None or parts.query or parts.fragment:
            return ""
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
    try:
        parsed_url = urlsplit(fork_url) if isinstance(fork_url, str) else None
    except ValueError as exc:
        raise PushPolicyError("E_ENROLLMENT") from exc
    scp_url = isinstance(fork_url, str) and re.fullmatch(
        r"(?:[A-Za-z0-9._-]+@)?[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+:[A-Za-z0-9._/-]+",
        fork_url,
    )
    scheme_url = parsed_url and parsed_url.scheme.casefold() in ("https", "ssh") and parsed_url.hostname and parsed_url.path
    if not isinstance(fork_url, str) or not (
        scp_url or scheme_url and parsed_url.username is None and parsed_url.password is None
        and not parsed_url.query and not parsed_url.fragment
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


def audit_push_updates(repo, updates, enrollment, upstream_sha, rescan_all=False, allow_protected_rewrite=None):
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
        rewrite_authorized = allow_protected_rewrite == (
            update.remote_ref, update.remote_sha, update.local_sha,
        )
        if protected and not is_ff and not rewrite_authorized:
            findings["P_NON_FF"] += 1
        rescan = rescan_all or is_new or (not is_ff and update.remote_ref.startswith("refs/heads/tvlink/")) or rewrite_authorized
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
            try:
                findings.update(check_commit_policy(
                    repo, commit, upstream_sha, enrollment["private_terms"],
                    enrollment["public_ident_names"], enrollment.get("trusted_bot_names", ()),
                    enrollment.get("trusted_bot_emails", ()),
                ))
            except RuntimeError as exc:
                code = str(exc)
                if re.fullmatch(r"P_[A-Z_]+", code):
                    findings[code] += 1
                elif re.fullmatch(r"E_[A-Z_]+", code):
                    raise PushPolicyError(code) from exc
                else:
                    raise PushPolicyError("E_GIT") from exc
        try:
            findings.update(_check_budget_ledgers(repo, update.local_sha, upstream_sha))
        except RuntimeError as exc:
            code = str(exc)
            raise PushPolicyError(code if re.fullmatch(r"E_[A-Z_]+", code) else "E_GIT") from exc
    return tuple(sorted(findings.elements()))


def remediation_confirmation(destination, ref, old_sha, new_sha):
    return f"REMEDIATE {destination} {ref} {old_sha} {new_sha}"


def _remediation_auth_path(repo):
    info = os.fsdecode(run_git(repo, "rev-parse", "--git-path", "info").stdout).strip()
    if not os.path.isabs(info):
        info = os.path.join(os.fspath(repo), info)
    return os.path.join(info, "tvlink-remediation-auth.json")


def consume_remediation_authorization(repo, token, destination, update):
    if not isinstance(token, str) or not re.fullmatch(r"[0-9a-f]{64}", token):
        return None
    auth_path = _remediation_auth_path(repo)
    claim_path = auth_path + ".claim." + token
    try:
        os.rename(auth_path, claim_path)
    except OSError:
        return None
    try:
        info = os.lstat(claim_path)
        if not stat.S_ISREG(info.st_mode) or stat.S_IMODE(info.st_mode) != 0o600:
            return None
        descriptor = os.open(claim_path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0))
        with os.fdopen(descriptor, "r", encoding="utf-8") as source:
            value = json.load(source)
        if not isinstance(value, dict) or set(value) != {"token", "destination", "ref", "old", "new"}:
            return None
        expected = (destination, update.remote_ref, update.remote_sha, update.local_sha)
        actual = (value["destination"], value["ref"], value["old"], value["new"])
        if value["token"] != token or actual != expected:
            return None
        return (update.remote_ref, update.remote_sha, update.local_sha)
    except (OSError, UnicodeError, json.JSONDecodeError, AttributeError, TypeError):
        return None
    finally:
        try:
            os.unlink(claim_path)
        except FileNotFoundError:
            pass


def _write_remediation_authorization(repo, destination, ref, old_sha, new_sha):
    auth_path = _remediation_auth_path(repo)
    token = secrets.token_hex(32)
    payload = json.dumps({
        "token": token, "destination": destination, "ref": ref, "old": old_sha, "new": new_sha,
    }, separators=(",", ":")).encode("utf-8")
    descriptor = os.open(auth_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        with os.fdopen(descriptor, "wb") as target:
            target.write(payload)
            target.flush()
            os.fsync(target.fileno())
    except OSError:
        try:
            os.unlink(auth_path)
        except OSError:
            pass
        raise
    return token, auth_path


def remediate_push(repo, destination, ref, expected_old, replacement, confirmation, enrollment, upstream_sha):
    enrollment = validate_enrollment(repo, enrollment)
    validate_push_destination(destination, enrollment["fork_url"])
    if ref != enrollment["protected_ref"]:
        raise PushPolicyError("P_REMEDIATION")
    expected_confirmation = remediation_confirmation(destination, ref, expected_old, replacement)
    if confirmation != expected_confirmation:
        raise PushPolicyError("P_REMEDIATION")
    remote_result = run_git(repo, "ls-remote", "--refs", destination, ref, check=False)
    if remote_result.returncode:
        raise PushPolicyError("E_REMOTE")
    remote_lines = remote_result.stdout.splitlines()
    remote_sha = remote_lines[0].split()[0].decode("ascii") if len(remote_lines) == 1 else ""
    if remote_sha != expected_old:
        raise PushPolicyError("E_LEASE")
    update = RefUpdate(
        "refs/heads/tvlink/remediation-" + replacement[:12], replacement, ref, expected_old,
    )
    findings = audit_push_updates(
        repo, (update,), enrollment, upstream_sha, rescan_all=True,
        allow_protected_rewrite=(ref, expected_old, replacement),
    )
    if findings:
        raise PushPolicyError(findings[0])
    temporary_ref = update.local_ref
    auth_path = None
    token = None
    try:
        run_git(repo, "update-ref", temporary_ref, replacement)
        token, auth_path = _write_remediation_authorization(
            repo, destination, ref, expected_old, replacement,
        )
        env = git_environment({**os.environ, "TVLINK_REMEDIATION_AUTH": token})
        result = subprocess.run(
            ["git", "-C", str(repo), "push", f"--force-with-lease={ref}:{expected_old}",
             destination, f"{temporary_ref}:{ref}"],
            env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        if result.returncode:
            raise PushPolicyError("E_PUSH")
    except OSError as exc:
        raise PushPolicyError("E_PUSH") from exc
    finally:
        if auth_path:
            for path in (auth_path, auth_path + ".claim." + token):
                try:
                    os.unlink(path)
                except FileNotFoundError:
                    pass
        run_git(repo, "update-ref", "-d", temporary_ref, check=False)
    return replacement
