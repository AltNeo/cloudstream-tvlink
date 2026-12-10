import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from ci import CiError, validate_pr_text, verify_merge_envelope


class SliceEightBTests(unittest.TestCase):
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

    def commit_file(self, path, content, subject):
        target = self.repo / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(content)
        self.git("add", path)
        self.git("commit", "-qm", subject)
        return self.git("rev-parse", "HEAD")

    def test_ci_merge_envelope(self):
        base = self.commit_file("base.txt", b"base tree\n", "chore: base fixture")
        head = self.commit_file("head.txt", b"approved tree\n", "feat: approved fixture")
        tree = self.git("rev-parse", f"{head}^{{tree}}")
        merge = subprocess.run(["git", "commit-tree", tree, "-p", base, "-p", head],
                               cwd=self.repo, env=self.env, input=b"Merge pull request #7\n",
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True).stdout.decode().strip()
        self.assertEqual(verify_merge_envelope(self.repo, merge, base, head), head)

        bad_tree = self.git("rev-parse", f"{base}^{{tree}}")
        bad = subprocess.run(["git", "commit-tree", bad_tree, "-p", base, "-p", head],
                             cwd=self.repo, env=self.env, input=b"Merge pull request #7\n",
                             stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True).stdout.decode().strip()
        with self.assertRaisesRegex(CiError, "P_MERGE"):
            verify_merge_envelope(self.repo, bad, base, head)

    def test_ci_pr_text_privacy(self):
        address = ".".join(("10", "42", "53", "64"))
        with self.assertRaisesRegex(CiError, "P_IP"):
            validate_pr_text("Fixture change", f"Connect to {address} during review.")
        validate_pr_text("Fixture change", "Clean public review text.")


if __name__ == "__main__":
    unittest.main()
