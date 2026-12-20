import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

GUARDRAILS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(GUARDRAILS))

from ci import _audit_ci_history
from registry import RegistryError, read_registry

CHECKER = GUARDRAILS / "check.py"
SPEC = "design/lanlink/tasks/T01-fixture.md"
TEST = "app/src/test/java/com/lagradost/cloudstream3/tvlink/FixtureTest.kt"
MESSAGE = "test: cover receiver behavior\n\nGatekeeper: fixture-gatekeeper\n"


class RedSpecPolicyTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.git("init", "-q")
        self.git("config", "user.name", "Fixture Author")
        self.git("config", "user.email", "123+fixture@users.noreply.github.com")
        enrollment = self.root / ".git/info/tvlink-enrollment.json"
        enrollment.write_text(json.dumps({"private_terms": ["fixture-private-term"]}))
        self.git("commit", "--allow-empty", "-qm", "chore: fixture upstream")
        self.upstream = self.git("rev-parse", "HEAD")
        self.write(SPEC, '<a id="receiver-start"></a>\n\n## Receiver start\n\nThe receiver starts while foregrounded.\n')
        self.git("add", SPEC)
        self.git("commit", "-qm", "docs: fixture spec")
        self.base = self.git("rev-parse", "HEAD")

    def git(self, *args):
        return subprocess.run(["git", *args], cwd=self.root, capture_output=True, check=True).stdout.decode().strip()

    def write(self, path, content):
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")

    def stage_new_test(self):
        self.write(TEST, "@Test\nfun receiver_ready() { assertEquals(1, startedReceivers()) }\n")
        self.git("add", TEST)

    def check_message(self, message=MESSAGE):
        path = self.root / ".git" / "message-fixture"
        path.write_text(message, encoding="utf-8")
        return subprocess.run([sys.executable, str(CHECKER), "message", str(path)], cwd=self.root, capture_output=True)

    def test_message_hook_rejects_new_red_without_spec(self):
        self.stage_new_test()
        result = self.check_message()
        self.assertEqual(1, result.returncode)
        self.assertIn(b"P_RED_SPEC", result.stderr)

    def test_message_hook_accepts_staged_spec_or_existing_explicit_section(self):
        self.stage_new_test()
        existing = self.check_message(MESSAGE + f"TvLink-Spec: {SPEC}#receiver-start\n")
        self.assertEqual(0, existing.returncode, existing.stderr)
        self.write(SPEC, '<a id="receiver-start"></a>\n\n## Receiver start\n\nStop the receiver before leaving foreground.\n')
        self.git("add", SPEC)
        added = self.check_message()
        self.assertEqual(0, added.returncode, added.stderr)

    def test_message_hook_rejects_unstaged_or_forged_section(self):
        self.stage_new_test()
        self.write(SPEC, '<a id="forged"></a>\n\n## Not staged\n')
        for value in (f"{SPEC}#forged", f"{SPEC}#missing", "design/lanlink/tasks/../T01-fixture.md#receiver-start"):
            with self.subTest(value=value):
                result = self.check_message(MESSAGE + f"TvLink-Spec: {value}\n")
                self.assertIn(b"P_RED_SPEC", result.stderr)
        duplicate = self.check_message(MESSAGE + f"TvLink-Spec: {SPEC}#receiver-start\n" * 2)
        self.assertIn(b"P_RED_SPEC", duplicate.stderr)

    def test_ci_rejects_red_commit_that_skipped_local_hook(self):
        self.stage_new_test()
        self.git("commit", "-qm", MESSAGE)
        candidate = self.git("rev-parse", "HEAD")
        self.assertIn("P_RED_SPEC", _audit_ci_history(self.root, self.base, candidate, self.upstream, ("Fixture Author",)))
        self.git("commit", "--amend", "-qm", MESSAGE + f"TvLink-Spec: {SPEC}#receiver-start\n")
        documented = self.git("rev-parse", "HEAD")
        self.assertNotIn("P_RED_SPEC", _audit_ci_history(self.root, self.base, documented, self.upstream, ("Fixture Author",)))

    def test_ci_rejects_later_spec_for_an_earlier_red(self):
        self.stage_new_test()
        message = MESSAGE + f"TvLink-Spec: {SPEC}#added-later\n"
        self.git("commit", "-qm", message)
        red = self.git("rev-parse", "HEAD")
        self.write(SPEC, '<a id="added-later"></a>\n\n## Later spec\n\nThe receiver starts while foregrounded.\n')
        self.git("add", SPEC)
        self.git("commit", "-qm", "docs: add specification too late")
        later = self.git("rev-parse", "HEAD")
        self.assertIn("P_RED_SPEC", _audit_ci_history(self.root, self.base, later, self.upstream, ("Fixture Author",)))
        self.assertIn("P_RED_SPEC", _audit_ci_history(self.root, self.base, red, self.upstream, ("Fixture Author",)))

    def test_tagged_stub_and_registry_cannot_bypass_spec(self):
        binding = "app/src/main/java/com/lagradost/cloudstream3/tvlink/Fixture.kt"
        self.write(binding, 'fun start() = throw NotImplementedError("TVLINK-RED:receiver_ready")\n')
        self.git("add", binding)
        self.assertIn(b"P_RED_SPEC", self.check_message().stderr)
        self.git("reset", "--quiet", "HEAD", "--", binding)
        registry = "tools/guardrails/expected-failures.json"
        self.write(registry, json.dumps({"version": 1, "entries": [self.app_entry()]}))
        self.git("add", registry)
        self.assertIn(b"P_RED_SPEC", self.check_message().stderr)

    def test_app_host_registry_accepts_allowlisted_real_test_id(self):
        registry = self.root / "app-registry.json"
        entry = self.app_entry()
        registry.write_text(json.dumps({"version": 1, "entries": [entry]}))
        try:
            entries = read_registry(registry)
        except RegistryError:
            self.fail("The app host registry rejected an allowlisted T01 test")
        self.assertEqual([entry], entries)

    def test_cosmetic_maintenance_does_not_require_new_spec(self):
        self.write("tools/guardrails/tests/fixture-data.txt", "Fixture formatting\n")
        self.git("add", "tools/guardrails/tests/fixture-data.txt")
        result = self.check_message()
        self.assertEqual(0, result.returncode, result.stderr)

    @staticmethod
    def app_entry():
        return {"suite": "tvlink-app-unit", "path": TEST, "id": "receiver_ready", "scope": "app-tvlink"}
