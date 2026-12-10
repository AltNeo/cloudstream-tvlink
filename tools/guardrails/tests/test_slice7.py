import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class SliceSevenPrePushTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name) / "repo"
        self.root.mkdir()
        home = Path(self.temporary.name) / "home"
        home.mkdir()
        self.env = dict(
            os.environ, HOME=str(home), GIT_CONFIG_GLOBAL=os.devnull,
            GIT_CONFIG_SYSTEM=os.devnull, GIT_CONFIG_NOSYSTEM="1",
            PYTHONDONTWRITEBYTECODE="1",
        )
        self.git("init", "-q", "-b", "fixture")
        self.git("config", "user.name", "Fixture Builder")
        self.git("config", "user.email", "fixture@tv.example")
        self.git("commit", "--allow-empty", "-qm", "chore: fixture root")
        self.root_sha = self.git("rev-parse", "HEAD").stdout.decode().strip()

    def tearDown(self):
        self.temporary.cleanup()

    def git(self, *args, input=None):
        result = subprocess.run(
            ["git", *args], cwd=self.root, env=self.env, input=input,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        self.assertEqual(result.returncode, 0, result.stderr.decode("utf-8", "replace"))
        return result

    def test_prepush_wrong_remote(self):
        from tools.guardrails.prepush import PushPolicyError, validate_push_destination

        with self.assertRaises(PushPolicyError):
            validate_push_destination("https://tv.example/wrong.git", "https://tv.example/fork.git")

    def test_prepush_ref_name_leak(self):
        from tools.guardrails.prepush import check_ref_names

        private_ip = ".".join(("10", "41", "52", "63"))
        self.assertIn("P_IP", check_ref_names("refs/heads/tvlink/" + private_ip, "refs/heads/main"))

    def test_prepush_protected_non_ff_refused(self):
        from tools.guardrails.prepush import protected_update_is_fast_forward

        old = self.root_sha
        new = self.git("commit-tree", self.git("rev-parse", "HEAD^{tree}").stdout.strip(), "-p", old,
                       input=b"chore: descendant\n").stdout.decode().strip()
        other = self.git("commit-tree", self.git("rev-parse", "HEAD^{tree}").stdout.strip(),
                         input=b"chore: replacement\n").stdout.decode().strip()
        self.assertTrue(protected_update_is_fast_forward(self.root, old, new))
        self.assertFalse(protected_update_is_fast_forward(self.root, old, other))

    def test_prepush_parses_all_ref_records(self):
        from tools.guardrails.prepush import parse_ref_records

        raw = f"refs/heads/a {self.root_sha} refs/heads/a {self.root_sha}\n".encode()
        self.assertEqual(len(parse_ref_records(raw)), 1)


if __name__ == "__main__":
    unittest.main()
