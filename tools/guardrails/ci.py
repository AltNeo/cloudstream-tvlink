"""Trusted-base GitHub policy helpers for T00a."""

import os
import argparse
from collections import Counter
from datetime import datetime
import fnmatch
import json
import re
import subprocess
import sys
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen


class CiError(RuntimeError):
    pass


def evaluate_candidate_policy(repo, base_sha, head_sha, merge_sha, upstream_sha,
                              pull, comments, timeline, owner_login, public_names,
                              selfscan_boundary=None):
    require_history(repo, base_sha, head_sha, merge_sha, upstream_sha)
    if pull.get("state") != "open" or pull.get("head", {}).get("sha") != head_sha:
        raise CiError("P_HEAD")
    if pull.get("base", {}).get("sha") != base_sha or pull.get("base", {}).get("ref") != "lan-mobile-control":
        raise CiError("P_BASE")
    protected_blob(repo, base_sha, "tools/guardrails/ci.py")
    validate_pr_text(pull.get("title"), pull.get("body"))
    verify_merge_envelope(repo, merge_sha, base_sha, head_sha)
    try:
        validate_opus_approval(head_sha, owner_login, pull.get("labels", []), comments, timeline)
        head_approved = True
        opus_state = "success"
    except CiError:
        head_approved = False
        opus_state = "failure"
    validate_tooling_approval(repo, base_sha, head_sha, head_approved, upstream_sha)
    findings = _audit_ci_history(repo, base_sha, head_sha, upstream_sha, public_names)
    if findings:
        raise CiError(findings[0])
    boundary = selfscan_boundary or "cbc7145bc9c99f11353058670aa4f474961c5bde"
    scan_findings = selfscan_tool_history(repo, boundary, head_sha, public_names,
                                          upstream_sha=upstream_sha)
    if scan_findings:
        raise CiError(scan_findings[0])
    return {"policy_state": "success", "opus_state": opus_state, "head": head_sha}


def _portable_delta(repo, before_tree, after_tree, full_paths=False):
    from history import _tree_entries
    try:
        from pairing_dns_lint import check_pairing_dns, is_production_lanlink_source
    except ImportError:
        from .pairing_dns_lint import check_pairing_dns, is_production_lanlink_source
    from privacy import is_opaque_binary, raw_line_changes, scan_blob_signatures, scan_path, scan_text, _raw_lf_lines

    before, after = _tree_entries(repo, before_tree), _tree_entries(repo, after_tree)
    findings = Counter()
    for path in sorted(set(before) | set(after)):
        previous, candidate = before.get(path), after.get(path)
        if previous == candidate or candidate is None:
            continue
        path_text = os.fsdecode(path)
        findings.update(scan_path(path_text, previous is None))
        mode, kind, oid = candidate
        if mode in ("120000", "160000") or kind != "blob":
            findings["P_PATH"] += 1
            continue
        blob = _git(repo, "cat-file", "blob", oid)
        findings.update(scan_blob_signatures(blob))
        if is_opaque_binary(blob):
            findings["P_PATH"] += 1
            continue
        if full_paths or previous is None or previous[0] not in ("100644", "100755") or previous[1] != "blob":
            segments = (blob,)
        else:
            old_blob = _git(repo, "cat-file", "blob", previous[2])
            added, _, ranges = raw_line_changes(old_blob, blob)
            if not added:
                continue
            lines, expanded = _raw_lf_lines(blob), []
            for first, last in ranges:
                first, last = max(0, first - 2), min(len(lines), last + 2)
                if expanded and first <= expanded[-1][1]:
                    expanded[-1] = (expanded[-1][0], max(expanded[-1][1], last))
                else:
                    expanded.append((first, last))
            segments = tuple(b"\n".join(lines[first:last]) for first, last in expanded)
        for segment in segments:
            findings.update(scan_text(path_text, segment, include_signatures=False).findings)
    lanlink_sources = {}
    for path, entry in after.items():
        mode, kind, oid = entry
        path_text = os.fsdecode(path)
        if mode not in ("100644", "100755") or kind != "blob":
            continue
        if not is_production_lanlink_source(path_text):
            continue
        blob = _git(repo, "cat-file", "blob", oid)
        lanlink_sources[path_text] = blob.decode("utf-8", "replace")
    findings.update(check_pairing_dns(lanlink_sources))
    return findings


def _portable_metadata(repo, commit, public_names):
    from history import validate_message_shape
    from privacy import scan_text, validate_git_ident

    fields = _git(repo, "show", "-s", "--format=%B%x00%an%x00%ae%x00%cn%x00%ce", commit).rstrip(b"\n").split(b"\0")
    if len(fields) != 5:
        raise CiError("E_HISTORY")
    message, author_name, author_email, committer_name, committer_email = fields
    metadata = message + b"\n" + author_name + b" <" + author_email + b">\n" + committer_name + b" <" + committer_email + b">"
    findings = Counter(validate_message_shape(message, (), 0, 0))
    for name, email in ((author_name, author_email), (committer_name, committer_email)):
        findings.update(validate_git_ident(os.fsdecode(name), os.fsdecode(email), public_names,
                                           ("GitHub",), ("noreply@github.com",)))
    findings.update(scan_text("commit-metadata", metadata).findings)
    return findings


def _audit_ci_history(repo, base_sha, head_sha, upstream_sha, public_names):
    from budget import resolve_unique_merge_base
    from history import _check_budget_ledgers, _commit_delta
    try:
        from red_spec_policy import check_red_spec
    except ImportError:
        from .red_spec_policy import check_red_spec
    from sync import (automatic_merge_tree, sync_resolution_delta, sync_resolution_paths,
                      validate_presync_collisions, validate_sync_shape)

    try:
        commits = _git(repo, "rev-list", "--reverse", "--topo-order", head_sha,
                       "^" + base_sha, "^" + upstream_sha).decode().splitlines()
    except UnicodeError as exc:
        raise CiError("E_HISTORY") from exc
    findings = Counter()
    for commit in commits:
        parents = _git(repo, "rev-list", "--parents", "-n", "1", commit).decode().split()
        if len(parents) > 3:
            findings["P_MERGE"] += 1
            continue
        if len(parents) == 3:
            try:
                first, second = validate_sync_shape(repo, commit, upstream_sha)
                automatic = automatic_merge_tree(repo, first, second)
            except RuntimeError:
                findings["P_MERGE"] += 1
                continue
            recorded = _git(repo, "rev-parse", commit + "^{tree}").decode().strip()
            first_tree = _git(repo, "rev-parse", first + "^{tree}").decode().strip()
            second_tree = _git(repo, "rev-parse", second + "^{tree}").decode().strip()
            findings.update(_portable_metadata(repo, commit, public_names))
            findings.update(validate_presync_collisions(
                repo,
                _git(repo, "rev-parse", resolve_unique_merge_base(repo, first, upstream_sha) + "^{tree}").decode().strip(),
                first_tree, second_tree,
            ))
            added, deleted = sync_resolution_delta(repo, automatic, recorded)
            if len(sync_resolution_paths(repo, automatic, recorded)) > 12 or added + deleted > 350:
                findings["P_BUDGET"] += 1
            findings.update(_portable_delta(repo, automatic, recorded, full_paths=True))
        else:
            paths, added, deleted = _commit_delta(repo, commit)
            findings.update(_portable_metadata(repo, commit, public_names))
            if added + deleted > 350 or len(paths) > 12:
                findings["P_BUDGET"] += 1
            if len(parents) < 2:
                raise CiError("E_HISTORY")
            parent_tree = parents[1] + "^{tree}"
            candidate_tree = _git(repo, "rev-parse", commit + "^{tree}").decode().strip()
            message = _git(repo, "show", "-s", "--format=%B", commit)
            findings.update(check_red_spec(repo, parent_tree, candidate_tree, message))
            findings.update(_portable_delta(repo, parent_tree, candidate_tree))
        findings.update(_check_budget_ledgers(repo, commit, upstream_sha))
    baseline = resolve_unique_merge_base(repo, head_sha, upstream_sha)
    baseline_tree = _git(repo, "rev-parse", baseline + "^{tree}").decode().strip()
    head_tree = _git(repo, "rev-parse", head_sha + "^{tree}").decode().strip()
    findings.update(_portable_delta(repo, baseline_tree, head_tree))
    findings.update(_check_budget_ledgers(repo, head_sha, upstream_sha))
    return tuple(sorted(findings.elements()))


class GitHubClient:
    def __init__(self, repository, read_token, write_token=None):
        if not isinstance(repository, str) or not re.fullmatch(r"[^/]+/[^/]+", repository):
            raise CiError("E_CONFIG")
        self.repository = repository
        self.read_token = read_token
        self.write_token = write_token or read_token
        self.root = "https://api.github.com/repos/" + repository

    def _request(self, method, endpoint, payload=None, write=False):
        token = self.write_token if write else self.read_token
        if not token:
            raise CiError("E_GITHUB")
        data = json.dumps(payload).encode("utf-8") if payload is not None else None
        request = Request(self.root + endpoint, data=data, method=method, headers={
            "Accept": "application/vnd.github+json",
            "Authorization": "Bearer " + token,
            "X-GitHub-Api-Version": "2022-11-28",
            "Content-Type": "application/json",
        })
        try:
            with urlopen(request, timeout=20) as response:
                raw = response.read()
        except (HTTPError, URLError, OSError) as exc:
            raise CiError("E_GITHUB") from exc
        if not raw:
            return None
        try:
            return json.loads(raw.decode("utf-8"))
        except (UnicodeError, json.JSONDecodeError) as exc:
            raise CiError("E_GITHUB") from exc

    def _pages(self, endpoint):
        results = []
        page = 1
        while True:
            separator = "&" if "?" in endpoint else "?"
            batch = self._request("GET", endpoint + separator + urlencode({"per_page": 100, "page": page}))
            if not isinstance(batch, list):
                raise CiError("E_GITHUB")
            results.extend(batch)
            if len(batch) < 100:
                return results
            page += 1

    def get_pull(self, number):
        return self._request("GET", f"/pulls/{number}")

    def list_open_pulls(self, base_ref):
        return self._pages("/pulls?" + urlencode({"state": "open", "base": base_ref}))

    def list_closed_pulls(self, base_ref):
        return self._pages("/pulls?" + urlencode({"state": "closed", "base": base_ref}))

    def list_comments(self, number):
        return self._pages(f"/issues/{number}/comments")

    def list_timeline(self, number):
        return self._pages(f"/issues/{number}/timeline")

    def get_repository_variable(self, name):
        return self._request("GET", "/actions/variables/" + name)

    def list_statuses(self, sha):
        return self._pages(f"/commits/{sha}/statuses")

    def create_status(self, sha, context, state, description):
        return self._request("POST", f"/statuses/{sha}", {
            "context": context, "state": state, "description": description,
        }, write=True)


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


def _task_history_commits(repo, base_sha, head_sha, upstream_sha=None):
    require_history(repo, base_sha, head_sha, *([upstream_sha] if upstream_sha else []))
    if _git(repo, "rev-parse", "--is-shallow-repository").strip() == b"true":
        raise CiError("E_HISTORY")
    try:
        args = ["rev-list", "--reverse", "--topo-order", head_sha, "^" + base_sha]
        if upstream_sha:
            args.append("^" + upstream_sha)
        commits = _git(repo, *args).decode().splitlines()
    except UnicodeError as exc:
        raise CiError("E_HISTORY") from exc
    return commits


def _task_commit_paths(repo, commit, upstream_sha=None):
    parents = _git(repo, "rev-list", "--parents", "-n", "1", commit).decode().split()
    if len(parents) == 3 and upstream_sha:
        from sync import automatic_merge_tree, sync_resolution_paths, validate_sync_shape
        try:
            first, second = validate_sync_shape(repo, commit, upstream_sha)
            automatic = automatic_merge_tree(repo, first, second)
            recorded = _git(repo, "rev-parse", commit + "^{tree}").decode().strip()
            return tuple(os.fsdecode(path) for path in sync_resolution_paths(repo, automatic, recorded))
        except RuntimeError as exc:
            raise CiError(str(exc) if str(exc).startswith(("P_", "E_")) else "P_MERGE") from exc
    paths = _git(repo, "diff-tree", "--root", "--first-parent", "--no-commit-id",
                 "--name-only", "--no-renames", "-r", "-z", commit).split(b"\0")
    return tuple(os.fsdecode(path) for path in paths if path)


def _task_changed_paths(repo, base_sha, head_sha, upstream_sha=None):
    paths = set()
    for commit in _task_history_commits(repo, base_sha, head_sha, upstream_sha):
        paths.update(_task_commit_paths(repo, commit, upstream_sha))
    return tuple(sorted(paths))


def validate_task_history(repo, base_sha, head_sha, upstream_sha=None):
    commits = _task_history_commits(repo, base_sha, head_sha, upstream_sha)
    if not commits:
        raise CiError("P_TASK")
    task_specs = {}
    for commit in commits:
        message = _git(repo, "show", "-s", "--format=%B", commit).decode("utf-8", "replace")
        trailer_lines = _final_trailer_block(message)
        task_lines = [line for line in trailer_lines if line.startswith("TvLink-Task:")]
        if len(task_lines) != 1:
            raise CiError("P_TASK")
        match = re.fullmatch(r"TvLink-Task: (T[0-9]{2,}[a-z]?)", task_lines[0])
        if match is None:
            raise CiError("P_TASK")
        task_id = match.group(1)
        spec = task_specs.get(task_id)
        if spec is None:
            spec = _approved_task_spec(repo, base_sha, task_id)
            task_specs[task_id] = spec
        paths = _task_commit_paths(repo, commit, upstream_sha)
        for path in paths:
            if not any(fnmatch.fnmatchcase(path, pattern) for pattern in spec):
                raise CiError("P_SCOPE")
            if (path == ".github/workflows/tvlink-guardrails.yml"
                    or path.startswith("tools/guardrails/")) and task_id not in ("T00a", "T00b", "T00c"):
                raise CiError("P_SCOPE")
    return tuple(task_specs)


def _final_trailer_block(message):
    lines = message.rstrip().splitlines()
    start = len(lines)
    for index in range(len(lines) - 1, -1, -1):
        if re.fullmatch(r"[A-Za-z0-9-]+:\s*\S.*", lines[index]):
            start = index
        else:
            break
    return lines[start:]


def validate_tooling_approval(repo, base_sha, head_sha, head_approved, upstream_sha=None):
    if upstream_sha:
        validate_task_history(repo, base_sha, head_sha, upstream_sha)
        paths = _task_changed_paths(repo, base_sha, head_sha, upstream_sha)
        if not paths:
            commits = _task_history_commits(repo, base_sha, head_sha, upstream_sha)
            sync_only = bool(commits)
            for commit in commits:
                parents = _git(repo, "rev-list", "--parents", "-n", "1", commit).decode().split()
                if len(parents) != 3 or _task_commit_paths(repo, commit, upstream_sha):
                    sync_only = False
                    break
            if not sync_only:
                raise CiError("P_SCOPE")
    else:
        paths = _changed_paths(repo, base_sha, head_sha)
        if not paths:
            raise CiError("P_SCOPE")
        validate_task_history(repo, base_sha, head_sha)
    protected = any(path == ".github/workflows/tvlink-guardrails.yml"
                    or path.startswith("tools/guardrails/") for path in paths)
    docs_enrollment = bool(paths) and all(path.startswith(("design/lanlink/tasks/", "design/lanlink/reviews/"))
                          for path in paths)
    if (protected or docs_enrollment) and not head_approved:
        raise CiError("P_TOOLING_APPROVAL")
    return paths


def verify_merge_envelope(repo, merge_sha, base_sha, head_sha):
    require_history(repo, merge_sha, base_sha, head_sha)
    try:
        record = _git(repo, "rev-list", "--parents", "-n", "1", merge_sha).decode().split()
        merge_tree = _git(repo, "rev-parse", "--verify", merge_sha + "^{tree}").decode().strip()
        head_tree = _git(repo, "rev-parse", "--verify", head_sha + "^{tree}").decode().strip()
    except (CiError, UnicodeError) as exc:
        raise CiError("E_HISTORY") from exc
    if record != [merge_sha, base_sha, head_sha] or merge_tree != head_tree:
        raise CiError("P_MERGE")
    fields = _git(repo, "show", "-s", "--format=%B%x00%an%x00%ae%x00%cn%x00%ce", merge_sha).rstrip(b"\n").split(b"\0")
    if len(fields) != 5:
        raise CiError("E_HISTORY")
    from privacy import scan_text, validate_git_ident
    findings = list(scan_text("merge-message", fields[0]).findings)
    for name, email in ((fields[1], fields[2]), (fields[3], fields[4])):
        decoded_name, decoded_email = os.fsdecode(name).strip(), os.fsdecode(email).strip()
        github_service = decoded_name == "GitHub" and decoded_email.casefold() == "noreply@github.com"
        service_marker = decoded_name == "GitHub" or decoded_email.casefold() == "noreply@github.com"
        if service_marker and not github_service:
            findings.append("P_IDENT")
        elif not github_service:
            findings.extend(validate_git_ident(decoded_name, decoded_email))
        findings.extend(scan_text("merge-ident", name + b" <" + email + b">").findings)
    if findings:
        raise CiError(sorted(findings)[0])
    return head_sha


def validate_pr_text(title, body):
    if body is None:
        body = ""
    if not isinstance(title, str) or not isinstance(body, str):
        raise CiError("E_EVENT")
    from privacy import scan_text
    findings = [*scan_text("pr-title", title).findings, *scan_text("pr-body", body).findings]
    if findings:
        raise CiError(sorted(findings)[0])
    return True


def validate_opus_approval(head_sha, owner_login, labels, comments, timeline):
    if not isinstance(head_sha, str) or not re.fullmatch(r"[0-9a-fA-F]{40}|[0-9a-fA-F]{64}", head_sha):
        raise CiError("P_APPROVAL")
    if not isinstance(owner_login, str) or not owner_login.strip():
        raise CiError("E_CONFIG")
    if not any(isinstance(label, dict) and label.get("name") == "opus-approved" for label in labels):
        raise CiError("P_APPROVAL")
    markers = []
    for comment in comments:
        if not isinstance(comment, dict) or not isinstance(comment.get("body"), str):
            continue
        if "Opus-Reviewed-Head:" not in comment["body"]:
            continue
        matches = re.findall(r"(?m)^Opus-Reviewed-Head: ([0-9a-fA-F]{40}|[0-9a-fA-F]{64})\s*$", comment["body"])
        created = _timestamp(comment.get("created_at"))
        if len(matches) != 1 or created is None:
            raise CiError("P_APPROVAL")
        markers.append((created, comment, matches[0].casefold()))
    if not markers:
        raise CiError("P_APPROVAL")
    markers.sort(key=lambda item: item[0])
    marker_time, marker, marker_head = markers[-1]
    if len(markers) > 1 and markers[-1][0] == markers[-2][0]:
        raise CiError("P_APPROVAL")
    marker_user = marker.get("user") or {}
    if not _is_owner_actor(marker_user, owner_login):
        raise CiError("P_APPROVAL")
    if marker.get("updated_at") != marker.get("created_at") or marker_head != head_sha.casefold():
        raise CiError("P_APPROVAL")
    label_events = [event for event in timeline if isinstance(event, dict)
                    and event.get("event") in ("labeled", "unlabeled")
                    and isinstance(event.get("label"), dict)
                    and event["label"].get("name") == "opus-approved"]
    if not label_events:
        raise CiError("P_APPROVAL")
    event_times = [( _timestamp(event.get("created_at")), event) for event in label_events]
    if any(stamp is None for stamp, _ in event_times):
        raise CiError("P_APPROVAL")
    event_times.sort(key=lambda item: item[0])
    event_time, latest_event = event_times[-1]
    if len(event_times) > 1 and event_times[-1][0] == event_times[-2][0]:
        raise CiError("P_APPROVAL")
    if latest_event.get("event") != "labeled" or not _is_owner_actor(latest_event.get("actor") or {}, owner_login):
        raise CiError("P_APPROVAL")
    if event_time <= marker_time:
        raise CiError("P_APPROVAL")
    return True


def _timestamp(value):
    if not isinstance(value, str):
        return None
    try:
        return datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None


def _is_owner_actor(actor, owner_login):
    if not isinstance(actor, dict):
        return False
    login = actor.get("login")
    actor_type = actor.get("type")
    return (isinstance(login, str) and login.casefold() == owner_login.casefold()
            and actor_type != "Bot" and not login.casefold().endswith("[bot]"))


def publish_statuses(client, pr_number, base_ref, tested_head, policy_state, opus_state):
    if not isinstance(tested_head, str) or not re.fullmatch(r"[0-9a-fA-F]{40}|[0-9a-fA-F]{64}", tested_head):
        raise CiError("E_HEAD")
    states = (policy_state, opus_state)
    if any(state not in ("success", "failure", "error", "pending") for state in states):
        raise CiError("E_STATUS")
    contexts = ("TVLink / policy", "TVLink / opus")
    published = []
    for context, state in zip(contexts, states):
        try:
            pull = client.get_pull(pr_number)
            matches = [item for item in client.list_open_pulls(base_ref)
                       if item.get("state") == "open"
                       and item.get("base", {}).get("ref") == base_ref
                       and item.get("head", {}).get("sha") == tested_head]
        except Exception as exc:
            raise CiError("E_GITHUB") from exc
        if (pull.get("state") != "open" or pull.get("base", {}).get("ref") != base_ref
                or pull.get("head", {}).get("sha") != tested_head):
            raise CiError("P_HEAD")
        if len(matches) != 1 or matches[0].get("number", pr_number) != pr_number:
            raise CiError("P_REPORT")
        try:
            client.create_status(sha=tested_head, context=context, state=state,
                                 description="Trusted TVLink policy result")
        except Exception as exc:
            raise CiError("E_GITHUB") from exc
        published.append((tested_head, context, state))
    return tuple(published)


def required_app_status_passes(statuses, tested_head, context, app_id):
    wanted_app = str(app_id)
    for status in statuses:
        if not isinstance(status, dict):
            continue
        status_app = status.get("app_id")
        app = status.get("app")
        if status_app is None and isinstance(app, dict):
            status_app = app.get("id")
        if (status.get("sha") == tested_head and status.get("context") == context
                and status.get("state") == "success" and str(status_app) == wanted_app):
            return True
    return False


def selfscan_tool_history(repo, boundary, head, public_names=(), trusted_bot_names=("GitHub",),
                          trusted_bot_emails=("noreply@github.com",), upstream_sha=None):
    require_history(repo, boundary, head)
    if _git(repo, "rev-parse", "--is-shallow-repository").strip() == b"true":
        raise CiError("E_HISTORY")
    ancestor = subprocess.run(["git", "-C", os.fspath(repo), "merge-base", "--is-ancestor", boundary, head],
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if ancestor.returncode:
        raise CiError("E_HISTORY")
    try:
        args = ["rev-list", "--reverse", "--topo-order", head, "^" + boundary]
        if upstream_sha:
            require_history(repo, upstream_sha)
            args.append("^" + upstream_sha)
        commits = _git(repo, *args).decode().splitlines()
    except UnicodeError as exc:
        raise CiError("E_HISTORY") from exc
    from privacy import is_opaque_binary, scan_blob_signatures, scan_path, scan_text, validate_git_ident
    findings = Counter()
    for commit in commits:
        fields = _git(repo, "show", "-s", "--format=%B%x00%an%x00%ae%x00%cn%x00%ce", commit).rstrip(b"\n").split(b"\0")
        if len(fields) != 5:
            raise CiError("E_HISTORY")
        message, author_name, author_email, committer_name, committer_email = fields
        findings.update(scan_text("history-message", message).findings)
        for name, email in ((author_name, author_email), (committer_name, committer_email)):
            bot_names = trusted_bot_names if public_names else ()
            bot_emails = trusted_bot_emails if public_names else ()
            findings.update(validate_git_ident(os.fsdecode(name), os.fsdecode(email), public_names,
                                               bot_names, bot_emails))
            findings.update(scan_text("history-ident", name + b" <" + email + b">").findings)
        for record in _git(repo, "ls-tree", "-r", "-z", commit).split(b"\0"):
            if not record:
                continue
            try:
                header, path = record.split(b"\t", 1)
                mode, kind, oid = header.split(b" ", 2)
            except ValueError as exc:
                raise CiError("E_HISTORY") from exc
            path_text = os.fsdecode(path)
            if not (path_text.startswith(("tools/guardrails/", "tools/githooks/"))
                    or path_text == ".github/workflows/tvlink-guardrails.yml"):
                continue
            findings.update(scan_path(path_text, False))
            if mode in (b"120000", b"160000") or kind != b"blob":
                findings["P_PATH"] += 1
                continue
            blob = _git(repo, "cat-file", "blob", oid.decode("ascii"))
            findings.update(scan_blob_signatures(blob))
            if is_opaque_binary(blob):
                findings["P_PATH"] += 1
                continue
            findings.update(scan_text(path_text, blob, include_signatures=False).findings)
    return tuple(sorted(findings.elements()))


def _approved_task_spec(repo, base_sha, task_id):
    if not re.fullmatch(r"T[0-9]{2,}[a-z]?", task_id):
        raise CiError("P_TASK")
    names = _git(repo, "ls-tree", "-r", "--name-only", "-z", base_sha,
                 "--", "design/lanlink/tasks").split(b"\0")
    matches = [os.fsdecode(name) for name in names if name and
               os.path.basename(os.fsdecode(name)).startswith(task_id + "-")]
    if len(matches) != 1:
        raise CiError("P_TASK")
    try:
        text = protected_blob(repo, base_sha, matches[0]).decode("utf-8")
    except (CiError, UnicodeError) as exc:
        raise CiError("P_TASK") from exc
    statuses = re.findall(r"(?m)^Status:\s*(\S+)\s*$", text)
    scopes = re.findall(r"(?m)^Scope:\s*(.+)$", text)
    patterns = re.findall(r"`([^`]+)`", scopes[0]) if len(scopes) == 1 else []
    if statuses != ["approved"] or not patterns:
        raise CiError("P_TASK")
    return tuple(patterns)


def _changed_paths(repo, base_sha, head_sha):
    require_history(repo, base_sha, head_sha)
    return tuple(os.fsdecode(path) for path in _git(
        repo, "diff", "--name-only", "--no-renames", "-z", base_sha, head_sha,
    ).split(b"\0") if path)


def parse_public_ident_names(value):
    if not isinstance(value, str) or not value.strip():
        raise CiError("E_IDENT")
    try:
        decoded = json.loads(value)
    except json.JSONDecodeError:
        decoded = None
    values = decoded if isinstance(decoded, list) else re.split(r"[,\r\n]+", value)
    names = tuple(dict.fromkeys(item.strip() for item in values
                                if isinstance(item, str) and item.strip()))
    if not names:
        raise CiError("E_IDENT")
    return names


def _public_ident_names(client):
    configured = os.environ.get("TVLINK_PUBLIC_IDENT_NAMES")
    if configured is not None:
        return parse_public_ident_names(configured)
    variable = client.get_repository_variable("TVLINK_PUBLIC_IDENT_NAMES")
    return parse_public_ident_names(variable.get("value") if isinstance(variable, dict) else None)


def run_policy(repo, event_path, client=None, upstream_sha=None, merge_sha=None,
               fetch_objects=True, selfscan_boundary=None, owner_login=None):
    try:
        event = _event(event_path)
        pull = event["pull_request"]
        number = int(event["number"])
        repository = event["repository"]["full_name"]
        base_sha = pull["base"]["sha"]
        head_sha = pull["head"]["sha"]
        action = event["action"]
    except (KeyError, TypeError, ValueError) as exc:
        raise CiError("E_EVENT") from exc
    if action not in ("opened", "reopened", "synchronize", "edited", "labeled", "unlabeled"):
        raise CiError("E_EVENT")
    if pull.get("base", {}).get("ref") != "lan-mobile-control":
        raise CiError("P_BASE")
    require_history(repo, base_sha)
    checked_out = _git(repo, "rev-parse", "HEAD").decode().strip()
    if checked_out != base_sha:
        raise CiError("E_TRUSTED_BASE")
    if client is None:
        client = GitHubClient(repository, os.environ.get("GH_TOKEN"))
    current = client.get_pull(number)
    if (current.get("state") != "open" or current.get("head", {}).get("sha") != head_sha
            or current.get("base", {}).get("sha") != base_sha
            or current.get("base", {}).get("ref") != "lan-mobile-control"):
        raise CiError("P_HEAD")
    if fetch_objects:
        fetch_pr_head(repo, number, head_sha)
        _git(repo, "fetch", "--no-tags", "origin", f"refs/pull/{number}/merge")
        fetched_merge = _git(repo, "rev-parse", "--verify", "FETCH_HEAD^{commit}").decode().strip()
        if merge_sha is not None and fetched_merge != merge_sha:
            raise CiError("P_MERGE")
        merge_sha = fetched_merge
        _git(repo, "fetch", "--no-tags", "https://github.com/recloudstream/cloudstream.git",
             "refs/heads/master")
        upstream_sha = _git(repo, "rev-parse", "--verify", "FETCH_HEAD^{commit}").decode().strip()
    if not merge_sha or not upstream_sha:
        raise CiError("E_BASE")
    require_history(repo, head_sha, merge_sha, upstream_sha)
    public_names = _public_ident_names(client)
    comments, timeline = client.list_comments(number), client.list_timeline(number)
    owner_login = owner_login if owner_login is not None else os.environ.get("TVLINK_OWNER_LOGIN", "")
    boundary = selfscan_boundary or "cbc7145bc9c99f11353058670aa4f474961c5bde"
    try:
        result = evaluate_candidate_policy(
            repo, base_sha, head_sha, merge_sha, upstream_sha, current, comments, timeline,
            owner_login, public_names, selfscan_boundary=boundary,
        )
        return result
    except CiError as exc:
        code = str(exc)
        if code.startswith("P_"):
            try:
                validate_opus_approval(head_sha, owner_login, current.get("labels", []), comments, timeline)
                opus_state = "success"
            except CiError:
                opus_state = "failure"
            return {"policy_state": "failure", "opus_state": opus_state,
                    "head": head_sha, "error": code}
        raise


def run_protected_push(repo, event_path, client=None, upstream_sha=None,
                       fetch_objects=True, selfscan_boundary=None, owner_login=None,
                       public_names=()):
    event = _event(event_path)
    try:
        before, after, ref = event["before"], event["after"], event["ref"]
        repository = event["repository"]["full_name"]
    except (KeyError, TypeError) as exc:
        raise CiError("E_EVENT") from exc
    if ref != "refs/heads/lan-mobile-control":
        raise CiError("P_REF")
    require_history(repo, before)
    if _git(repo, "rev-parse", "HEAD").decode().strip() != before:
        raise CiError("E_TRUSTED_BASE")
    if client is None:
        client = GitHubClient(repository, os.environ.get("GH_TOKEN"))
    if not public_names:
        public_names = _public_ident_names(client)
    if fetch_objects:
        _git(repo, "fetch", "--no-tags", "origin", after)
        fetched = _git(repo, "rev-parse", "--verify", "FETCH_HEAD^{commit}").decode().strip()
        if fetched != after:
            raise CiError("E_HISTORY")
        _git(repo, "fetch", "--no-tags", "https://github.com/recloudstream/cloudstream.git",
             "refs/heads/master")
        upstream_sha = _git(repo, "rev-parse", "--verify", "FETCH_HEAD^{commit}").decode().strip()
    if not upstream_sha:
        raise CiError("E_BASE")
    require_history(repo, after, upstream_sha)
    parents = _git(repo, "rev-list", "--parents", "-n", "1", after).decode().split()
    if len(parents) != 3 or parents[1] != before:
        raise CiError("P_MERGE")
    second = parents[2]
    is_upstream = subprocess.run(
        ["git", "-C", os.fspath(repo), "merge-base", "--is-ancestor", second, upstream_sha],
        stdout=subprocess.PIPE, stderr=subprocess.PIPE,
    ).returncode == 0
    boundary = selfscan_boundary or "cbc7145bc9c99f11353058670aa4f474961c5bde"
    if is_upstream:
        findings = _audit_ci_history(repo, before, after, upstream_sha, public_names)
        if findings:
            raise CiError(findings[0])
        scanned = selfscan_tool_history(repo, boundary, after, public_names,
                                        upstream_sha=upstream_sha)
        if scanned:
            raise CiError(scanned[0])
        return {"policy_state": "success", "head": after}
    verify_merge_envelope(repo, after, before, second)
    matches = [pull for pull in client.list_closed_pulls("lan-mobile-control")
               if pull.get("state") == "closed" and pull.get("merged_at")
               and pull.get("merge_commit_sha") == after
               and pull.get("base", {}).get("ref") == "lan-mobile-control"
               and pull.get("head", {}).get("sha") == second]
    if len(matches) != 1:
        raise CiError("P_MERGE")
    pull = matches[0]
    comments = client.list_comments(pull["number"])
    timeline = client.list_timeline(pull["number"])
    owner_login = owner_login if owner_login is not None else os.environ.get("TVLINK_OWNER_LOGIN", "")
    validate_opus_approval(second, owner_login, pull.get("labels", []), comments, timeline)
    validate_task_history(repo, before, second, upstream_sha)
    findings = _audit_ci_history(repo, before, second, upstream_sha, public_names)
    if findings:
        raise CiError(findings[0])
    scanned = selfscan_tool_history(repo, boundary, after, public_names,
                                    upstream_sha=upstream_sha)
    if scanned:
        raise CiError(scanned[0])
    return {"policy_state": "success", "head": after}


def _event(event_path):
    try:
        with open(event_path, encoding="utf-8") as source:
            return json.load(source)
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        raise CiError("E_EVENT") from exc


def run_report(event_path, policy_state, opus_state, owner_login, tested_head=None):
    event = _event(event_path)
    try:
        pull_event = event["pull_request"]
        repo_name = event["repository"]["full_name"]
        number = int(event["number"])
        head = pull_event["head"]["sha"]
        base_ref = pull_event["base"]["ref"]
    except (KeyError, TypeError, ValueError) as exc:
        raise CiError("E_EVENT") from exc
    if (not isinstance(tested_head, str)
            or not re.fullmatch(r"[0-9a-fA-F]{40}|[0-9a-fA-F]{64}", tested_head)
            or tested_head.casefold() != head.casefold()):
        raise CiError("P_HEAD")
    if policy_state not in ("success", "failure") or opus_state not in ("success", "failure"):
        raise CiError("E_STATUS")
    client = GitHubClient(repo_name, os.environ.get("GH_READ_TOKEN"), os.environ.get("APP_TOKEN"))
    pull = client.get_pull(number)
    if (pull.get("state") != "open" or pull.get("head", {}).get("sha") != head
            or pull.get("base", {}).get("ref") != base_ref):
        raise CiError("P_HEAD")
    try:
        validate_opus_approval(head, owner_login, pull.get("labels", []),
                               client.list_comments(number), client.list_timeline(number))
    except CiError:
        opus_state = "failure"
    publish_statuses(client, number, base_ref, head, policy_state, opus_state)
    return head


def _write_outputs(path, values):
    if not path:
        return
    with open(path, "a", encoding="utf-8") as output:
        for key, value in values.items():
            output.write(f"{key}={value}\n")


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("policy", "push", "report", "selfscan"))
    parser.add_argument("--event")
    parser.add_argument("--boundary")
    parser.add_argument("--head")
    parser.add_argument("--tested-head")
    parser.add_argument("--output")
    parser.add_argument("--policy", default="failure")
    parser.add_argument("--opus", default="failure")
    args = parser.parse_args(argv)
    try:
        if args.mode == "selfscan":
            if not args.boundary:
                raise CiError("E_USAGE")
            head_ref = args.head or "HEAD"
            head = _git(".", "rev-parse", "--verify", head_ref + "^{commit}").decode().strip()
            findings = selfscan_tool_history(".", args.boundary, head)
            for finding, count in sorted(Counter(findings).items()):
                print(f"{finding} count={count}", file=sys.stderr)
            return 1 if findings else 0
        if not args.event:
            raise CiError("E_USAGE")
        if args.mode == "policy":
            result = run_policy(".", args.event)
            _write_outputs(args.output, {
                "head_sha": result["head"], "policy_state": result["policy_state"],
                "opus_state": result["opus_state"],
            })
            if result["policy_state"] != "success":
                code = result.get("error", "P_POLICY")
                print(f"{code} count=1", file=sys.stderr)
                return 1 if code.startswith("P_") else 2
        elif args.mode == "push":
            result = run_protected_push(".", args.event)
            _write_outputs(args.output, {"head_sha": result["head"],
                                         "policy_state": result["policy_state"],
                                         "opus_state": "failure"})
            if result["policy_state"] != "success":
                code = result.get("error", "P_POLICY")
                print(f"{code} count=1", file=sys.stderr)
                return 1 if code.startswith("P_") else 2
        elif args.mode == "report":
            head = run_report(args.event, args.policy, args.opus,
                              os.environ.get("TVLINK_OWNER_LOGIN", ""),
                              tested_head=args.tested_head)
            print(f"trusted statuses published for {head}")
            return 0
    except CiError as exc:
        code = str(exc)
        if not re.fullmatch(r"[PE]_[A-Z_]+", code):
            code = "E_GIT"
        if args.mode in ("policy", "push") and args.event:
            try:
                event = _event(args.event)
                head = (event.get("pull_request", {}).get("head", {}).get("sha", "")
                        or event.get("after", ""))
                opus_state = "failure"
                if args.mode == "policy":
                    _write_outputs(args.output, {"head_sha": head, "policy_state": "failure", "opus_state": opus_state})
                else:
                    _write_outputs(args.output, {"head_sha": head, "policy_state": "failure", "opus_state": opus_state})
            except CiError:
                pass
        print(f"{code} count=1", file=sys.stderr)
        return 1 if code.startswith("P_") else 2
    print(f"policy inputs available for {result['head']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
