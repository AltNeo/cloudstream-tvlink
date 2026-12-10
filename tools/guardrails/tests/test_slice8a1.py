import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from ci import CiError, protected_blob, require_history


class SliceEightA1Tests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.repo = Path(self.temporary.name) / "fixture"
        self.repo.mkdir()
        self.env = dict(os.environ, GIT_CONFIG_GLOBAL=os.devnull,
                        GIT_CONFIG_SYSTEM=os.devnull, GIT_CONFIG_NOSYSTEM="1",
                        PYTHONDONTWRITEBYTECODE="1")
        self.git("init", "-q", "-b", "fixture")
        self.git("config", "user.name", "Fixture Builder")
        self.git("config", "user.email", "123+fixture@users.noreply.github.com")

    def tearDown(self):
        self.temporary.cleanup()

    def git(self, *args):
        result = subprocess.run(["git", *args], cwd=self.repo, env=self.env,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        self.assertEqual(result.returncode, 0, result.stderr.decode("utf-8", "replace"))
        return result.stdout.decode().strip()

    def test_ci_checker_replacement_uses_protected_blob(self):
        checker = self.repo / "tools/guardrails/check.py"
        checker.parent.mkdir(parents=True)
        checker.write_text("trusted checker\n", encoding="utf-8")
        self.git("add", "tools/guardrails/check.py")
        self.git("commit", "-qm", "chore: base checker fixture")
        base = self.git("rev-parse", "HEAD")
        checker.write_text("candidate replacement\n", encoding="utf-8")
        self.assertEqual(protected_blob(self.repo, base, "tools/guardrails/check.py"), b"trusted checker\n")

    def test_ci_missing_history_fails_closed(self):
        self.git("commit", "--allow-empty", "-qm", "chore: base fixture")
        base = self.git("rev-parse", "HEAD")
        with self.assertRaisesRegex(CiError, "E_HISTORY"):
            require_history(self.repo, base, "f" * 40)


if __name__ == "__main__":
    unittest.main()
