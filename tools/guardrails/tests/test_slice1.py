import os
import pathlib
import shutil
import stat
import subprocess
import tempfile
import unittest
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parents[3]


def isolated_env(base=None):
    env = dict(os.environ if base is None else base)
    env["GIT_CONFIG_GLOBAL"] = os.devnull
    env["GIT_CONFIG_SYSTEM"] = os.devnull
    env["GIT_CONFIG_NOSYSTEM"] = "1"
    for key in list(env):
        if key in ("GIT_CONFIG_PARAMETERS", "GIT_CONFIG_COUNT") or key.startswith(("GIT_CONFIG_KEY_", "GIT_CONFIG_VALUE_")):
            env.pop(key)
    return env


def fixture_env(repo, base=None):
    env = isolated_env(base)
    home = pathlib.Path(repo).parent / "fixture-home"
    home.mkdir(exist_ok=True)
    env["HOME"] = str(home)
    return env


def git(cwd, *args, env=None, check=True):
    proc = subprocess.run(
        ["git", *args], cwd=cwd, env=fixture_env(cwd, env), text=True,
        stdout=subprocess.PIPE, stderr=subprocess.PIPE,
    )
    if check and proc.returncode:
        raise AssertionError(proc.stderr)
    return proc


def run_setup(repo, env=None):
    setup_env = fixture_env(repo, env)
    if env is not None and "GIT_CONFIG_GLOBAL" in env:
        setup_env["GIT_CONFIG_GLOBAL"] = env["GIT_CONFIG_GLOBAL"]
    return subprocess.run(
        ["python3", str(ROOT / "tools/githooks/setup"), "--repo", str(repo)],
        cwd=repo, env=setup_env, text=True,
        stdout=subprocess.PIPE, stderr=subprocess.PIPE,
    )


def install_real_checker(repo):
    target = repo / "tools/guardrails"
    target.mkdir(parents=True, exist_ok=True)
    shutil.copy2(ROOT / "tools/guardrails/check.py", target / "check.py")
    shutil.copy2(ROOT / "tools/guardrails/index.py", target / "index.py")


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

    def test_index_file_uses_lexical_symlink_path(self):
        from tools.guardrails.index import read_index_file

        target = self.repo / "tracked.txt"
        target.write_text("staged target contents\n")
        git(self.repo, "add", "tracked.txt")
        alias = self.repo / "alias.txt"
        alias.symlink_to("tracked.txt")
        git(self.repo, "add", "alias.txt")
        self.assertEqual(read_index_file(self.repo, "alias.txt"), b"tracked.txt")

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

    def test_index_entries_from_subdirectory_are_full(self):
        from tools.guardrails.index import read_index_entries

        nested = self.repo / "child"
        nested.mkdir()
        (nested / "nested.txt").write_text("nested\n")
        git(self.repo, "add", "child/nested.txt")
        paths = {entry[3] for entry in read_index_entries(nested)}
        self.assertEqual(paths, {b"tracked.txt", b"child/nested.txt"})

    def test_index_malformed_record_is_a_tool_error(self):
        from tools.guardrails.index import IndexFormatError, read_index_entries

        result = subprocess.CompletedProcess(["git"], 0, stdout=b"malformed\0", stderr=b"")
        with mock.patch("tools.guardrails.index.run_git", return_value=result):
            with self.assertRaises(IndexFormatError):
                read_index_entries(self.repo)

    def test_selftest_isolated_from_user_config_and_environment(self):
        home = pathlib.Path(self.temp.name) / "home"
        home.mkdir()
        config = home / ".gitconfig"
        config.write_text('[tvlink]\n  selftest = contaminated\n')
        base = dict(os.environ, HOME=str(home), GIT_CONFIG_GLOBAL=str(config))
        injections = (
            {"GIT_CONFIG_COUNT": "1", "GIT_CONFIG_KEY_0": "tvlink.selftest", "GIT_CONFIG_VALUE_0": "injected"},
            {"GIT_CONFIG_PARAMETERS": "'tvlink.selftest'='injected'"},
        )
        for injection in injections:
            env = dict(base, **injection)
            proc = subprocess.run(
                ["python3", str(ROOT / "tools/guardrails/check.py"), "selftest"],
                cwd=self.repo, env=env, text=True, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)

    def test_git_runner_ignores_config_environment_injection(self):
        from tools.guardrails.index import run_git

        injections = (
            {"GIT_CONFIG_COUNT": "1", "GIT_CONFIG_KEY_0": "tvlink.injected", "GIT_CONFIG_VALUE_0": "yes"},
            {"GIT_CONFIG_PARAMETERS": "'tvlink.injected'='yes'"},
        )
        for injection in injections:
            with mock.patch.dict(os.environ, injection):
                result = run_git(self.repo, "config", "--get", "tvlink.injected", check=False)
                self.assertNotEqual(result.returncode, 0)

    def test_check_tool_error_is_redacted_and_uses_exit_two(self):
        other = pathlib.Path(self.temp.name) / "not-a-repository"
        other.mkdir()
        proc = subprocess.run(
            ["python3", str(ROOT / "tools/guardrails/check.py"), "staged"],
            cwd=other, env=isolated_env(), text=True,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        self.assertEqual(proc.returncode, 2)
        self.assertIn("E_GIT", proc.stderr)
        self.assertNotIn(str(other), proc.stderr)

    def test_setup_conflicting_hook(self):
        hooks = self.repo / "custom-hooks"
        hooks.mkdir()
        (hooks / "pre-commit").write_text("#!/bin/sh\nexit 0\n")
        git(self.repo, "config", "core.hooksPath", str(hooks))
        proc = run_setup(self.repo)
        self.assertEqual(proc.returncode, 2)
        self.assertIn("E_HOOK_CONFIG", proc.stderr)
        self.assertNotIn(str(self.repo), proc.stderr)

    def test_setup_global_hooks_path_conflict(self):
        home = pathlib.Path(self.temp.name) / "global-home"
        home.mkdir()
        hooks = pathlib.Path(self.temp.name) / "global-hooks"
        hooks.mkdir()
        config = home / ".gitconfig"
        config.write_text(f"[core]\n  hooksPath = {hooks}\n")
        env = dict(os.environ, HOME=str(home), GIT_CONFIG_GLOBAL=str(config))
        install_real_checker(self.repo)
        proc = run_setup(self.repo, env)
        self.assertEqual(proc.returncode, 2)
        self.assertIn("E_HOOK_CONFIG", proc.stderr)
        self.assertNotIn(str(hooks), proc.stderr)

    def test_setup_partial_bootstrap_shims(self):
        install_real_checker(self.repo)
        git(self.repo, "config", "tvlink.bootstrap", "1")
        proc = run_setup(self.repo)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        hookdir = self.repo / ".git/hooks"
        self.assertTrue(os.access(hookdir / "pre-commit", os.X_OK))
        self.assertTrue(os.access(hookdir / "commit-msg", os.X_OK))
        self.assertTrue(os.access(hookdir / "pre-push", os.X_OK))
        self.assertEqual(stat.S_IMODE((self.repo / ".git/info/tvlink-enrollment.json").stat().st_mode), 0o600)
        self.assertEqual(run_setup(self.repo).returncode, 0)

    def test_setup_normal_mode_requires_all_checker_modes(self):
        install_real_checker(self.repo)
        proc = run_setup(self.repo)
        self.assertEqual(proc.returncode, 0)
        self.assertTrue(os.access(self.repo / ".git/hooks/pre-push", os.X_OK))

    def test_setup_refuses_differing_installed_hook(self):
        install_real_checker(self.repo)
        git(self.repo, "config", "tvlink.bootstrap", "1")
        hookdir = self.repo / ".git/hooks"
        hookdir.mkdir(exist_ok=True)
        (hookdir / "pre-commit").write_text("#!/bin/sh\nexit 0\n")
        proc = run_setup(self.repo)
        self.assertEqual(proc.returncode, 2)
        self.assertIn("E_HOOK_CONFIG", proc.stderr)

    def test_setup_upgrades_its_managed_shim(self):
        install_real_checker(self.repo)
        git(self.repo, "config", "tvlink.bootstrap", "1")
        hookdir = self.repo / ".git/hooks"
        hookdir.mkdir(exist_ok=True)
        legacy = "#!/bin/sh\n# TVLINK MANAGED HOOK\nexec python3 check.py staged\n"
        (hookdir / "pre-commit").write_text(legacy)
        proc = run_setup(self.repo)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn('"$@"', (hookdir / "pre-commit").read_text())

    def test_setup_forwards_commit_message_and_push_arguments(self):
        tools = self.repo / "tools/guardrails"
        tools.mkdir(parents=True)
        trace = pathlib.Path(self.temp.name) / "trace"
        checker = tools / "check.py"
        checker.write_text(
            "#!/usr/bin/env python3\nimport os, sys\n"
            "if sys.argv[1:] == ['modes']:\n print('staged message pre-push')\n"
            "else:\n open(os.environ['TVLINK_TRACE'], 'a').write(' '.join(sys.argv[1:]) + '\\n')\n"
        )
        git(self.repo, "config", "tvlink.bootstrap", "1")
        env = dict(os.environ, TVLINK_TRACE=str(trace))
        proc = run_setup(self.repo, env)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        hooks = self.repo / ".git/hooks"
        msg = subprocess.run([str(hooks / "commit-msg"), "message-file"], cwd=self.repo,
                             env=fixture_env(self.repo, env), text=True, capture_output=True)
        push = subprocess.run([str(hooks / "pre-push"), "origin", "tv.example"], cwd=self.repo,
                              env=isolated_env(env), input="", text=True, capture_output=True)
        self.assertEqual(msg.returncode, 0, msg.stderr)
        self.assertEqual(push.returncode, 0, push.stderr)
        self.assertEqual(trace.read_text().splitlines(), ["message message-file", "pre-push origin tv.example"])

    def test_installed_shim_fails_closed_when_mode_disappears(self):
        install_real_checker(self.repo)
        git(self.repo, "config", "tvlink.bootstrap", "1")
        proc = run_setup(self.repo)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        checker = self.repo / "tools/guardrails/check.py"
        checker.write_text("#!/usr/bin/env python3\nimport sys\nraise SystemExit(0 if sys.argv[1:] == ['modes'] else 2)\n")
        hook = subprocess.run([str(self.repo / ".git/hooks/pre-commit")], cwd=self.repo,
                              env=fixture_env(self.repo), text=True, capture_output=True)
        self.assertEqual(hook.returncode, 2)

    def test_setup_registered_red_commit_keeps_hooks_enabled(self):
        tools = self.repo / "tools/guardrails"
        tools.mkdir(parents=True)
        marker = pathlib.Path(self.temp.name) / "hook-ran"
        checker = tools / "check.py"
        checker.write_text(
            "#!/usr/bin/env python3\nimport os, sys\n"
            "mode = sys.argv[1]\n"
            "if mode == 'modes': print('staged')\n"
            "elif mode == 'capabilities': print('{\"staged\":[\"privacy\",\"budget\"]}')\n"
            "elif mode == 'red-test':\n print('TVLINK-RED:index_partial_stage', file=sys.stderr); raise SystemExit(1)\n"
            "elif mode == 'staged': open(os.environ['TVLINK_MARKER'], 'w').write('ran')\n"
        )
        git(self.repo, "config", "tvlink.bootstrap", "1")
        env = dict(os.environ, TVLINK_MARKER=str(marker))
        proc = run_setup(self.repo, env)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        red = subprocess.run(["python3", str(checker), "red-test"], cwd=self.repo,
                             env=fixture_env(self.repo, env), text=True, capture_output=True)
        self.assertNotEqual(red.returncode, 0)
        self.assertIn("TVLINK-RED:index_partial_stage", red.stderr)
        (self.repo / "new-file.txt").write_text("committed through installed hook\n")
        git(self.repo, "add", "new-file.txt", env=env)
        commit = git(self.repo, "commit", "-qm", "chore: registered red fixture", env=env, check=False)
        self.assertEqual(commit.returncode, 0, commit.stderr)
        self.assertEqual(marker.read_text(), "ran")
        self.assertTrue(os.access(self.repo / ".git/hooks/pre-commit", os.X_OK))


if __name__ == "__main__":
    unittest.main()
