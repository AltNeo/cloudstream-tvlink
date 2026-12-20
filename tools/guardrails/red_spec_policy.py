"""Shared read-only red specification linkage policy for T00b."""

from collections import Counter
import json
import os
from pathlib import PurePosixPath
import re
import subprocess

try:
    from budget import _blob, _git_environment, _tree_entries
    from privacy import _raw_lf_lines, raw_line_changes
except ImportError:
    from .budget import _blob, _git_environment, _tree_entries
    from .privacy import _raw_lf_lines, raw_line_changes

TEST_SUBJECT = re.compile(r"^test(?:\([a-z0-9-]+\))?: ")
MARKER = re.compile(r"\bTVLINK-RED:[A-Za-z0-9_]+")
SPEC_TRAILER = re.compile(
    r"^design/lanlink/tasks/([A-Za-z0-9][A-Za-z0-9._-]*\.md)#([A-Za-z0-9][A-Za-z0-9._-]*)$"
)
REGISTRY_PATH = b"tools/guardrails/expected-failures.json"
TASK_PREFIX = ("design", "lanlink", "tasks")
PY_TEST_DEF = re.compile(r"^\s*(?:async\s+)?def\s+test_[A-Za-z0-9_]+\s*\(")
JVM_TEST_DEF = re.compile(r"@(?:(?:[A-Za-z_][A-Za-z0-9_]*\.)*Test|ParameterizedTest|RepeatedTest|TestFactory)\b")
JVM_METHOD = re.compile(
    r"\bfun\s+[A-Za-z_`]|\b(?:void|[A-Za-z_][A-Za-z0-9_<>\[\],.?]*)\s+[A-Za-z_][A-Za-z0-9_]*\s*\("
)
JS_TEST_DEF = re.compile(r"^\s*(?:it|test)\s*\(\s*['\"`]")
GO_TEST_DEF = re.compile(r"^\s*func\s+Test[A-Za-z0-9_]*\s*\(")
HTML_TAG = re.compile(r"(?is)<[a-z][a-z0-9:-]*(\s[^<>]*?)?>")
HTML_ID = re.compile(r"""(?ix)(?:^|\s)id\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))""")
HEADING_ID = re.compile(r"(?m)^[ \t]{0,3}#{1,6}[ \t]+.*\{#([A-Za-z0-9][A-Za-z0-9._-]*)\}[ \t]*$")
TRAILER_LINE = re.compile(r"^[A-Za-z0-9-]+:\s*\S.*")

def _empty_tree(repo):
    result = subprocess.run(["git", "-C", os.fspath(repo), "hash-object", "-t", "tree", "--stdin"],
                            input=b"", env=_git_environment(), capture_output=True)
    if result.returncode:
        raise RuntimeError("E_GIT")
    return result.stdout.strip().decode("ascii")

def _entries(repo, treeish):
    return {} if not treeish else _tree_entries(repo, treeish)
def _regular(entry):
    return entry is not None and entry[0] in ("100644", "100755") and entry[1] == "blob"

def _changed(before, after):
    for path in sorted(set(before) | set(after)):
        old, new = before.get(path), after.get(path)
        if old != new:
            yield path, old, new

def _added_lines(old_blob, new_blob):
    if not new_blob or old_blob == new_blob:
        return ()
    added, _, ranges = raw_line_changes(old_blob, new_blob)
    if not added:
        return ()
    lines = _raw_lf_lines(new_blob)
    return tuple(line for first, last in ranges for line in lines[first:last])

def _is_test_path(path):
    parts = path.split("/")
    name = parts[-1]
    in_test_dir = any(part in ("test", "tests", "androidTest", "jvmTest") for part in parts[:-1])
    if path.endswith(".py"):
        return in_test_dir or name.startswith("test_") or name.endswith("_test.py")
    if path.endswith((".kt", ".java")):
        return any(
            index > 0 and parts[index - 1] == "src" and part in ("test", "androidTest", "jvmTest")
            for index, part in enumerate(parts)
        ) or name.endswith(("Test.kt", "Test.java"))
    if path.endswith((".js", ".ts", ".mjs", ".cjs")):
        return in_test_dir or name.endswith((".test.js", ".test.ts", ".spec.js", ".spec.ts"))
    return False

def _jvm_test_lines(lines):
    marked, pending, index = set(), False, 0
    while index < len(lines):
        line, text = lines[index], lines[index].strip()
        if JVM_TEST_DEF.search(line) and not text.startswith("//"):
            if JVM_METHOD.search(line):
                pending = False
            else:
                pending = True
                index += 1
                continue
        elif pending:
            if text and not text.startswith(("@", "//", "/*", "*")):
                pending = False
                if not JVM_METHOD.search(line):
                    index += 1
                    continue
            else:
                index += 1
                continue
        else:
            index += 1
            continue
        cursor, depth, started = index, 0, False
        while cursor < len(lines):
            marked.add(cursor)
            depth += lines[cursor].count("{") - lines[cursor].count("}")
            started = started or "{" in lines[cursor]
            if (started and depth <= 0) or (not started and "=" in lines[cursor]):
                break
            cursor += 1
        index = cursor + 1
    return marked

def _adds_executable_test(path, old_blob, new_blob, lines):
    if not _is_test_path(path):
        return False
    for raw in lines:
        line = raw.decode("utf-8", "replace")
        if (PY_TEST_DEF.search(line) or JVM_TEST_DEF.search(line)
                or JS_TEST_DEF.search(line) or GO_TEST_DEF.search(line)):
            return True
    if not path.endswith((".kt", ".java")):
        return False
    source = [line.decode("utf-8", "replace") for line in _raw_lf_lines(new_blob)]
    marked = _jvm_test_lines(source)
    _, _, ranges = raw_line_changes(old_blob, new_blob)
    return any(
        line in marked and re.search(r"[A-Za-z0-9_]", source[line])
        for first, last in ranges for line in range(first, last)
    )

def _registry_rows(blob):
    try:
        document = json.loads(blob.decode("utf-8"))
    except (UnicodeError, ValueError):
        return None
    if (not isinstance(document, dict) or type(document.get("version")) is not int
            or document.get("version") != 1 or not isinstance(document.get("entries"), list)):
        return None
    return tuple(
        json.dumps(entry, sort_keys=True, separators=(",", ":")) for entry in document["entries"]
    )

def _adds_registry_row(old_blob, new_blob):
    candidate = _registry_rows(new_blob)
    if candidate is None:
        return True
    baseline = _registry_rows(old_blob)
    counts = Counter(baseline or ())
    for row, count in Counter(candidate).items():
        if count > counts[row]:
            return True
    return False

def _triggers(repo, before, after):
    for path, old, new in _changed(before, after):
        if not _regular(new):
            continue
        path_text = os.fsdecode(path)
        old_blob = _blob(repo, old[2]) if _regular(old) else b""
        new_blob = _blob(repo, new[2])
        if path == REGISTRY_PATH and _adds_registry_row(old_blob, new_blob):
            return True
        lines = _added_lines(old_blob, new_blob)
        if any(MARKER.search(line.decode("utf-8", "replace")) for line in lines):
            return True
        if _adds_executable_test(path_text, old_blob, new_blob, lines):
            return True
    return False

def _substantive_content(blob):
    text = re.sub(r"(?s)<!--.*?-->", "", blob.decode("utf-8", "replace"))
    lines = []
    for line in text.splitlines():
        normalized = re.sub(r"\s+", " ", re.sub(r"<[^>]*>", "", line)).strip()
        if re.search(r"[A-Za-z0-9]", normalized):
            lines.append(normalized)
    return Counter(lines)

def _task_spec_path(path):
    parts = path.split("/")
    if tuple(parts[:3]) != TASK_PREFIX or len(parts) < 4 or not path.endswith(".md"):
        return False
    if "\\" in path or any(part in ("", ".", "..") for part in parts):
        return False
    return not PurePosixPath(path).is_absolute()

def _substantive_spec_change(repo, before, after):
    for path, old, new in _changed(before, after):
        path_text = os.fsdecode(path)
        if not _task_spec_path(path_text) or not _regular(new):
            continue
        old_blob = _blob(repo, old[2]) if _regular(old) else b""
        new_blob = _blob(repo, new[2])
        if _substantive_content(new_blob) - _substantive_content(old_blob):
            return True
    return False

def _final_trailer_block(text):
    lines = text.rstrip().splitlines()
    start = len(lines)
    for index in range(len(lines) - 1, -1, -1):
        if TRAILER_LINE.fullmatch(lines[index]):
            start = index
        else:
            break
    return lines[start:]

def _active_markdown(text):
    text = re.sub(r"(?s)<!--.*?-->", "", text)
    result = []
    fence = None
    for line in text.splitlines():
        match = re.match(r"^\s*(`{3,}|~{3,})", line)
        if fence is None:
            if match:
                fence = match.group(1)[0]
                continue
            result.append(line)
        elif match and match.group(1)[0] == fence:
            fence = None
    return re.sub(r"`[^`\n]*`", "", "\n".join(result))

def _declares_section(text, section):
    active = _active_markdown(text)
    if any(
        match.group(1) == section or match.group(2) == section or match.group(3) == section
        for tag in HTML_TAG.finditer(active)
        for match in HTML_ID.finditer(tag.group(1) or "")
    ):
        return True
    return any(match.group(1) == section for match in HEADING_ID.finditer(active))

def _trailer_state(repo, candidate, text):
    lines = text.splitlines()
    trailers = [line for line in lines if re.match(r"^TvLink-Spec\s*:", line)]
    if not trailers:
        return "absent"
    if len(trailers) != 1 or trailers[0] not in _final_trailer_block(text):
        return "invalid"
    match = re.match(r"^TvLink-Spec:[ \t]*(.*)$", trailers[0])
    if not match:
        return "invalid"
    reference = SPEC_TRAILER.fullmatch(match.group(1).strip())
    if not reference:
        return "invalid"
    filename, section = reference.groups()
    if ".." in filename or filename.startswith("."):
        return "invalid"
    entry = candidate.get(("design/lanlink/tasks/" + filename).encode("utf-8"))
    if not _regular(entry):
        return "invalid"
    try:
        content = _blob(repo, entry[2]).decode("utf-8")
    except (UnicodeError, RuntimeError):
        return "invalid"
    return "valid" if _declares_section(content, section) else "invalid"

def check_red_spec(repo, baseline_tree, candidate_tree, message):
    """Return red-spec linkage findings for one test-prefixed candidate commit."""
    text = message.decode("utf-8", "replace") if isinstance(message, bytes) else str(message)
    subject = text.splitlines()[0] if text.splitlines() else ""
    if not TEST_SUBJECT.match(subject):
        return ()
    before = _entries(repo, baseline_tree or _empty_tree(repo))
    after = _entries(repo, candidate_tree)
    if not _triggers(repo, before, after):
        return ()
    trailer = _trailer_state(repo, after, text)
    if trailer == "valid":
        return ()
    if trailer == "invalid":
        return ("P_RED_SPEC",)
    return () if _substantive_spec_change(repo, before, after) else ("P_RED_SPEC",)
