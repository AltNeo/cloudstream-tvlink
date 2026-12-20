import unittest
import json
from pathlib import Path
import subprocess
import sys
import tempfile

from tools.guardrails.history import validate_message_shape


class RoleTrailerTests(unittest.TestCase):
    def findings(self, message):
        checker = Path(__file__).resolve().parents[1] / "check.py"
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(["git", "init", "-q", tmp], check=True)
            info = Path(tmp) / ".git" / "info"
            (info / "tvlink-enrollment.json").write_text(json.dumps({"private_terms": ["fixture-private-term"]}))
            msg = Path(tmp) / "message"
            msg.write_text(message)
            return subprocess.run([sys.executable, str(checker), "message", str(msg)], cwd=tmp, capture_output=True).returncode

    def test_green_requires_distinct_roles_in_final_trailer_block(self):
        for prefix in ("feat", "fix", "feat(ui)", "fix(store)"):
            for trailers in ("", "Gatekeeper: agent-a\n", "Implemented-By: agent-b\n",
                             "Gatekeeper: agent-a\nImplemented-By: agent-a\n",
                             "Gatekeeper: agent-a\nImplemented-By: \n",
                             "Gatekeeper: agent-a\nGatekeeper: agent-b\nImplemented-By: agent-c\n",
                             "Gatekeeper: agent-a\nImplemented-By: agent-b\n\nbody\n"):
                with self.subTest(prefix=prefix, trailers=trailers):
                    self.assertTrue(self.findings(f"{prefix}: example\n\n{trailers}"))
            self.assertFalse(self.findings(f"{prefix}: example\n\nGatekeeper: agent-a\nImplemented-By: agent-b\n"))

    def test_red_requires_gatekeeper(self):
        self.assertTrue(self.findings("test: behavior\n"))
        self.assertFalse(self.findings("test: behavior\n\nGatekeeper: agent-a\n"))

    def test_unrelated_prefix_remains_valid(self):
        self.assertFalse(self.findings("docs: explain behavior\n"))

    def test_historical_message_shape_policy_is_unchanged(self):
        self.assertFalse(validate_message_shape("feat: historical commit\n", (), 0, 0))

    def test_message_hook_checks_roles(self):
        checker = Path(__file__).resolve().parents[1] / "check.py"
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(["git", "init", "-q", tmp], check=True)
            info = Path(tmp) / ".git" / "info"
            (info / "tvlink-enrollment.json").write_text(json.dumps({"private_terms": ["fixture-private-term"]}))
            msg = Path(tmp) / "message"
            for message, expected in (("feat: example\n", 1),
                                      ("feat: example\n\nGatekeeper: agent-a\nImplemented-By: agent-b\n", 0)):
                msg.write_text(message)
                result = subprocess.run([sys.executable, str(checker), "message", str(msg)], cwd=tmp, capture_output=True)
                self.assertEqual(result.returncode, expected, result.stderr)
