import os
import pathlib
import subprocess
import stat
import shutil
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[3]


def git(cwd, *args, env=None, check=True):
    proc = subprocess.run(
        ["git", *args], cwd=cwd, env=env, text=True,
        stdout=subprocess.PIPE, stderr=subprocess.PIPE,
    )
    if check and proc.returncode:
        raise AssertionError(proc.stderr)
    return proc


class SliceOneTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.repo = pathlib.Path(self.temp.name) / "repo"
        self.repo.mkdir()
        git(self.repo, "init", "-q", "-b", "master")
        git(self.repo, "config", "user.name", "TV Link Fixture")
        git(self.repo, "config", "user.email", "fixture@tv.example")
        (self.repo / "tracked.txt").write_text("base\n")
        git(self.repo, "add", "tracked.txt")
        git(self.repo, "commit", "-qm", "chore: fixture")

    def tearDown(self):
        self.temp.cleanup()

    def test_index_partial_stage(self):
        from tools.guardrails.index import read_index_file

        path = self.repo / "tracked.txt"
        path.write_text("staged\n")
        git(self.repo, "add", "tracked.txt")
        path.write_text("unstaged\n")
        self.assertEqual(read_index_file(self.repo, "tracked.txt"), b"staged\n")

    def test_index_unmerged(self):
        from tools.guardrails.index import read_index_file, UnmergedIndexError

        git(self.repo, "checkout", "-qb", "side")
        (self.repo / "tracked.txt").write_text("side\n")
        git(self.repo, "commit", "-qam", "chore: side")
        git(self.repo, "checkout", "-q", "master")
        (self.repo / "tracked.txt").write_text("main\n")
        git(self.repo, "commit", "-qam", "chore: main")
        result = git(self.repo, "merge", "side", check=False)
        self.assertNotEqual(result.returncode, 0)
        with self.assertRaises(UnmergedIndexError):
            read_index_file(self.repo, "tracked.txt")

    def test_selftest_isolated_from_user_config(self):
        home = pathlib.Path(self.temp.name) / "home"
        home.mkdir()
        config = home / ".gitconfig"
        config.write_text('[tvlink]\n  selftest = contaminated\n')
        env = dict(os.environ, HOME=str(home), GIT_CONFIG_GLOBAL=str(config))
        proc = subprocess.run(
            ["python3", str(ROOT / "tools/guardrails/check.py"), "selftest"],
            cwd=self.repo, env=env, text=True, stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)

    def test_setup_conflicting_hook(self):
        hooks = self.repo / "custom-hooks"
        hooks.mkdir()
        (hooks / "pre-commit").write_text("#!/bin/sh\nexit 0\n")
        git(self.repo, "config", "core.hooksPath", str(hooks))
        proc = subprocess.run(
            ["python3", str(ROOT / "tools/githooks/setup"), "--repo", str(self.repo)],
            text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("conflict", proc.stderr.lower())

    def test_setup_partial_bootstrap_shims(self):
        tools = self.repo / "tools"
        (tools / "guardrails").mkdir(parents=True)
        shutil.copy2(ROOT / "tools/guardrails/check.py", tools / "guardrails/check.py")
        shutil.copy2(ROOT / "tools/guardrails/index.py", tools / "guardrails/index.py")
        (self.repo / "tools/githooks").mkdir(parents=True)
        (self.repo / "tools/githooks/setup").write_bytes((ROOT / "tools/githooks/setup").read_bytes())
        git(self.repo, "config", "tvlink.bootstrap", "1")
        proc = subprocess.run(
            ["python3", str(ROOT / "tools/githooks/setup"), "--repo", str(self.repo)],
            text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        hookdir = self.repo / ".git/hooks"
        self.assertTrue(os.access(hookdir / "pre-commit", os.X_OK), f"hooks={list(hookdir.iterdir())}; stderr={proc.stderr}")
        self.assertFalse((hookdir / "commit-msg").exists())
        self.assertFalse((hookdir / "pre-push").exists())
        self.assertEqual(stat.S_IMODE((self.repo / ".git/info/tvlink-enrollment.json").stat().st_mode), 0o600)
        again = subprocess.run(
            ["python3", str(ROOT / "tools/githooks/setup"), "--repo", str(self.repo)],
            text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        self.assertEqual(again.returncode, 0, again.stderr)

    def test_setup_registered_red_commit_keeps_hooks_enabled(self):
        tools = self.repo / "tools"
        (tools / "guardrails").mkdir(parents=True)
        checker = tools / "guardrails/check.py"
        checker.write_text("#!/usr/bin/env python3\nimport sys\nraise SystemExit(0)\n")
        hookdir = self.repo / ".git/hooks"
        hookdir.mkdir(exist_ok=True)
        (hookdir / "pre-commit").write_text(
            "#!/bin/sh\nexec python3 \"$TVLINK_REPO/tools/guardrails/check.py\" staged\n"
        )
        os.chmod(hookdir / "pre-commit", 0o755)
        env = dict(os.environ, TVLINK_REPO=str(self.repo), TVLINK_REGISTERED_RED="1")
        proc = subprocess.run([str(hookdir / "pre-commit")], cwd=self.repo, env=env)
        self.assertEqual(proc.returncode, 0)
        self.assertTrue(os.access(hookdir / "pre-commit", os.X_OK), f"hooks={list(hookdir.iterdir())}; stderr={proc.stderr}")


if __name__ == "__main__":
    unittest.main()
