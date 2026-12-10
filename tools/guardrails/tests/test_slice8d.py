import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from ci import selfscan_tool_history


class SliceEightDTests(unittest.TestCase):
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

    def commit_checker(self, content, subject):
        path = self.repo / "tools/guardrails/checker.py"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(content)
        self.git("add", "tools/guardrails/checker.py")
        self.git("commit", "-qm", subject)
        return self.git("rev-parse", "HEAD")

    def test_selfscan_tools_tree_clean(self):
        self.git("commit", "--allow-empty", "-qm", "chore: fixture boundary")
        boundary = self.git("rev-parse", "HEAD")
        clean = self.commit_checker(b"def policy():\n    return True\n", "test: clean checker fixture")
        self.assertEqual(selfscan_tool_history(self.repo, boundary, clean), ())

        private_ip = ".".join(("10", "42", "53", "64"))
        self.commit_checker(f"endpoint = '{private_ip}'\n".encode(), "test: leaky checker fixture")
        final = self.commit_checker(b"endpoint = 'removed from final tree'\n", "fix: scrub checker fixture")
        self.assertIn("P_IP", selfscan_tool_history(self.repo, boundary, final))


if __name__ == "__main__":
    unittest.main()
