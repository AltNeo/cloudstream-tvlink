import json
from pathlib import Path
import subprocess
import tempfile
import unittest

from test_slice1 import fixture_env, git, run_setup


class BootstrapReadinessTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.repo = Path(temp.name) / "fixture"
        self.repo.mkdir()
        git(self.repo, "init", "-q", "-b", "master")
        git(self.repo, "config", "tvlink.bootstrap", "true")
        self.checker = self.repo / "tools/guardrails/check.py"
        self.checker.parent.mkdir(parents=True)
        self.hook = self.repo / ".git/hooks/pre-commit"

    def set_checker(self, response, query_exit=0):
        self.checker.write_text(
            "import sys\n"
            "command = sys.argv[1]\n"
            "if command == 'modes':\n"
            "    print('staged')\n"
            "elif command == 'capabilities':\n"
            f"    print({response!r})\n"
            f"    sys.exit({query_exit})\n"
            "elif command == 'staged':\n"
            "    print('fixture staged validation', file=sys.stderr)\n"
            "    sys.exit(1)\n"
        )

    def run_hook(self):
        return subprocess.run(
            [str(self.hook)], cwd=self.repo, env=fixture_env(self.repo),
            capture_output=True, text=True, timeout=10,
        )

    def test_setup_precommit_activates_with_green_privacy_and_budget(self):
        self.set_checker(json.dumps({"staged": ["privacy"]}))
        setup = run_setup(self.repo)
        self.assertEqual(setup.returncode, 0, setup.stderr)
        inactive = self.run_hook()
        self.assertEqual(
            inactive.returncode, 0,
            "TVLINK-RED:setup_precommit_activates_with_green_privacy_and_budget",
        )
        self.assertNotIn("fixture staged validation", inactive.stderr)

        self.set_checker(json.dumps({"staged": ["privacy", "budget"]}))
        active = self.run_hook()
        self.assertEqual(active.returncode, 1, active.stderr)
        self.assertIn("fixture staged validation", active.stderr)

    def test_setup_precommit_readiness_errors_fail_closed(self):
        self.set_checker(json.dumps({"staged": []}))
        setup = run_setup(self.repo)
        self.assertEqual(setup.returncode, 0, setup.stderr)

        for response, query_exit in (("invalid response", 0), ("", 2)):
            with self.subTest(response=response, query_exit=query_exit):
                self.set_checker(response, query_exit)
                result = self.run_hook()
                self.assertEqual(
                    result.returncode, 2,
                    "TVLINK-RED:setup_precommit_readiness_errors_fail_closed",
                )
                self.assertNotIn("fixture staged validation", result.stderr)
