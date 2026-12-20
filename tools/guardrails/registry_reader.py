import json
from pathlib import Path, PurePosixPath, PureWindowsPath
import re

from registry import RedAssertion, RegistryError

TOP_LEVEL_KEYS = {"version", "entries"}
ENTRY_FIELDS = ("suite", "path", "id", "scope")
ENTRY_KEYS = set(ENTRY_FIELDS)
TEST_PREFIX = ("tools", "guardrails", "tests")
APP_TEST_PREFIX = (
    "app", "src", "test", "java", "com", "lagradost", "cloudstream3", "tvlink",
)
SNAKE_CASE_ID = re.compile(r"^[a-z][a-z0-9_]*$")


def _validate_path(value):
    if not value or "\\" in value or "\x00" in value:
        raise RegistryError
    if PurePosixPath(value).is_absolute() or PureWindowsPath(value).is_absolute():
        raise RegistryError
    if PureWindowsPath(value).drive:
        raise RegistryError
    parts = value.split("/")
    if any(part in ("", ".", "..") for part in parts):
        raise RegistryError
    if ".." in PurePosixPath(value).parts:
        raise RegistryError
    return tuple(parts)


def read_entries(path: Path) -> list[RedAssertion]:
    try:
        raw = Path(path).read_text(encoding="utf-8")
        document = json.loads(raw)
    except (OSError, UnicodeError, ValueError) as exc:
        raise RegistryError from exc
    if not isinstance(document, dict) or set(document) != TOP_LEVEL_KEYS:
        raise RegistryError
    version = document.get("version")
    if type(version) is not int or version != 1:
        raise RegistryError
    entries = document.get("entries")
    if not isinstance(entries, list):
        raise RegistryError
    result: list[RedAssertion] = []
    seen_ids = set()
    for entry in entries:
        if not isinstance(entry, dict) or set(entry) != ENTRY_KEYS:
            raise RegistryError
        if any(not isinstance(entry[field], str) for field in ENTRY_FIELDS):
            raise RegistryError
        parts = _validate_path(entry["path"])
        if entry["suite"] == "guardrails-unittest" and entry["scope"] == "guardrails":
            if tuple(parts[:3]) != TEST_PREFIX or len(parts) < 4:
                raise RegistryError
        elif entry["suite"] == "tvlink-app-unit" and entry["scope"] == "app-tvlink":
            if (tuple(parts[:len(APP_TEST_PREFIX)]) != APP_TEST_PREFIX
                    or len(parts) < len(APP_TEST_PREFIX) + 1 or not parts[-1].endswith(".kt")):
                raise RegistryError
        else:
            raise RegistryError
        if not SNAKE_CASE_ID.fullmatch(entry["id"]):
            raise RegistryError
        if entry["id"] in seen_ids:
            raise RegistryError
        seen_ids.add(entry["id"])
        result.append({field: entry[field] for field in ENTRY_FIELDS})
    return result
