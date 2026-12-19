import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from registry import RegistryError, read_registry


ENTRY = {
    "suite": "guardrails-unittest",
    "path": "tools/guardrails/tests/test_bootstrap_registry.py",
    "id": "registry_reads_pending_assertions",
    "scope": "guardrails",
}


class BootstrapRegistryTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = Path(temp.name) / "expected-failures.json"

    def write_registry(self, entries):
        self.path.write_text(
            json.dumps({"version": 1, "entries": entries}), encoding="utf-8"
        )

    def read(self, assertion):
        try:
            return read_registry(self.path)
        except NotImplementedError:
            self.fail(f"TVLINK-RED:{assertion}")

    def test_registry_reads_pending_assertions(self):
        entries = [ENTRY, dict(ENTRY, id="registry_rejects_malformed_or_duplicate_entries")]
        self.write_registry(entries)
        self.assertEqual(self.read("registry_reads_pending_assertions"), entries)
        self.write_registry([])
        self.assertEqual(self.read("registry_reads_pending_assertions"), [])

    def test_registry_rejects_malformed_or_duplicate_entries(self):
        def without(key):
            return {field: value for field, value in ENTRY.items() if field != key}

        invalid_entries = (
            [ENTRY, dict(ENTRY, path="tools/guardrails/tests/test_other.py")],
            [dict(ENTRY, path="tools/guardrails/tests/../test_other.py")],
            [dict(ENTRY, path="design/test_other.py")],
            [dict(ENTRY, path="/" + ENTRY["path"])],
            ["invalid entry"],
            [dict(ENTRY, suite="unknown")],
            [dict(ENTRY, scope="unknown")],
            [dict(ENTRY, id="Not Snake Case")],
            [dict(ENTRY, id=1)],
            [dict(ENTRY, extra="unknown")],
            [without("suite")],
        )
        for entries in invalid_entries:
            with self.subTest(entries=entries):
                self.write_registry(entries)
                with self.assertRaises(RegistryError):
                    self.read("registry_rejects_malformed_or_duplicate_entries")

        malformed_documents = (
            '{',
            '[]',
            '{}',
            '{"version":1}',
            '{"entries":[]}',
            '{"version":2,"entries":[]}',
            '{"version":true,"entries":[]}',
            '{"version":1,"entries":{}}',
            '{"version":1,"entries":[],"unknown":1}',
        )
        for raw in malformed_documents:
            with self.subTest(raw=raw):
                self.path.write_text(raw, encoding="utf-8")
                with self.assertRaises(RegistryError):
                    self.read("registry_rejects_malformed_or_duplicate_entries")
