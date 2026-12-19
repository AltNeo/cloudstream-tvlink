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

    def test_staged_hook_preserves_caller_git_identity(self):
        config = self.repo.parent / "fixture.gitconfig"
        config.write_text("[user]\n    name = TV Link Fixture\n", encoding="utf-8")
        self.set_checker(json.dumps({"staged": ["privacy", "budget"]}))
        script = self.checker.read_text()
        script = script[:script.index("elif command == 'staged':")]
        self.checker.write_text(
            script
            + "elif command == 'staged':\n"
            + "    import subprocess\n"
            + "    identity = subprocess.run(['git', 'config', '--global', '--get', "
              "'user.name'], capture_output=True, text=True)\n"
            + "    print(identity.stdout.strip())\n"
        )
        setup = run_setup(self.repo)
        self.assertEqual(setup.returncode, 0, setup.stderr)
        env = fixture_env(self.repo)
        env["GIT_CONFIG_GLOBAL"] = str(config)
        outcome = subprocess.run(
            [str(self.hook)], cwd=self.repo, env=env,
            capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(outcome.returncode, 0, outcome.stderr)
        self.assertEqual(
            outcome.stdout.strip(), "TV Link Fixture",
            "TVLINK-RED:staged_hook_preserves_caller_git_identity",
        )

    def test_bootstrap_opt_in_ignores_caller_git_config(self):
        self.set_checker(json.dumps({"staged": ["privacy"]}))
        setup = run_setup(self.repo)
        self.assertEqual(setup.returncode, 0, setup.stderr)
        git(self.repo, "config", "--local", "--unset", "tvlink.bootstrap")
        config = self.repo.parent / "fixture.gitconfig"
        config.write_text("[tvlink]\n    bootstrap = true\n", encoding="utf-8")
        env = fixture_env(self.repo)
        env["GIT_CONFIG_GLOBAL"] = str(config)
        env["GIT_CONFIG_PARAMETERS"] = "'tvlink.bootstrap'='true'"
        outcome = subprocess.run(
            [str(self.hook)], cwd=self.repo, env=env,
            capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(outcome.returncode, 2, outcome.stderr)
        self.assertNotIn("fixture staged validation", outcome.stderr)
