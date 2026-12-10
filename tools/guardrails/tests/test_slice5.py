import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


H_PATHS = (
    "settings.gradle.kts",
    "app/build.gradle.kts",
    "app/src/main/java/com/lagradost/cloudstream3/MainActivity.kt",
    "app/src/main/java/com/lagradost/cloudstream3/ui/player/GeneratorPlayer.kt",
    "app/src/main/java/com/lagradost/cloudstream3/ui/settings/SettingsFragmentScreen.kt",
    "app/src/main/AndroidManifest.xml",
)


class SliceFiveBudgetTests(unittest.TestCase):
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
        self.git("config", "tvlink.bootstrap", "true")
        self.git("commit", "--allow-empty", "-qm", "chore: fixture root")
        self.empty_commit = self.git("rev-parse", "HEAD").stdout.decode().strip()
        self.empty_tree = self.git("rev-parse", "HEAD^{tree}").stdout.decode().strip()

    def tearDown(self):
        self.temporary.cleanup()

    def git(self, *args, input=None, check=True):
        result = subprocess.run(
            ["git", *args], cwd=self.root, env=self.env, input=input,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        if check:
            self.assertEqual(result.returncode, 0, result.stderr.decode("utf-8", "replace"))
        return result

    def write(self, path, content, mode=None):
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(content)
        if mode is not None:
            target.chmod(mode)

    def tree(self):
        return self.git("write-tree").stdout.decode().strip()

    def commit_tree(self, tree, *parents, message=b"fixture commit\n"):
        args = ["commit-tree", tree]
        for parent in parents:
            args.extend(("-p", parent))
        return self.git(*args, input=message).stdout.decode().strip()

    def test_budget_exact_limits(self):
        from tools.guardrails.budget import evaluate_upstream_hooks

        for path in H_PATHS:
            self.write(path, b"base\n")
        self.git("add", "-A")
        self.git("commit", "-qm", "chore: fixture upstream baseline")
        baseline = self.git("rev-parse", "HEAD^{tree}").stdout.decode().strip()
        for index, path in enumerate(H_PATHS):
            extra = 35 if index == 0 else 1
            self.write(path, b"base\n" + b"added\n" * extra)
        self.git("add", "-A")
        report = evaluate_upstream_hooks(self.root, baseline, self.tree())
        self.assertEqual(report.findings, ())
        self.assertEqual((report.changed_base_paths, report.added_lines, report.deleted_lines), (6, 40, 0))

        self.write(H_PATHS[0], (b"base\n" + b"added\n" * 36))
        self.git("add", "-A")
        overflow = evaluate_upstream_hooks(self.root, baseline, self.tree())
        self.assertIn("P_BUDGET", overflow.findings)

    def test_budget_missing_or_ambiguous_base(self):
        from tools.guardrails.budget import BudgetError, resolve_unique_merge_base

        unrelated = self.commit_tree(self.empty_tree, message=b"unrelated root fixture\n")
        self.assertNotEqual(unrelated, self.empty_commit)
        with self.assertRaises(BudgetError):
            resolve_unique_merge_base(self.root, self.empty_commit, unrelated)

        base = self.commit_tree(self.empty_tree, message=b"common base fixture\n")
        left_blob = self.git("hash-object", "-w", "--stdin", input=b"left\n").stdout.decode().strip()
        right_blob = self.git("hash-object", "-w", "--stdin", input=b"right\n").stdout.decode().strip()
        left_tree = self.git("mktree", input=f"100644 blob {left_blob}\tleft\n".encode()).stdout.decode().strip()
        right_tree = self.git("mktree", input=f"100644 blob {right_blob}\tright\n".encode()).stdout.decode().strip()
        left = self.commit_tree(left_tree, message=b"left root fixture\n")
        right = self.commit_tree(right_tree, message=b"right root fixture\n")
        left_merge = self.commit_tree(self.empty_tree, left, right, message=b"left merge fixture\n")
        right_merge = self.commit_tree(self.empty_tree, right, left, message=b"right merge fixture\n")
        bases = self.git("merge-base", "--all", left_merge, right_merge).stdout.splitlines()
        self.assertEqual(len(bases), 2)
        with self.assertRaises(BudgetError):
            resolve_unique_merge_base(self.root, left_merge, right_merge)

        left_again = self.commit_tree(self.empty_tree, message=b"second unrelated root fixture\n")
        self.assertNotEqual(unrelated, left_again)

    def test_budget_ambiguous_base_fails_closed(self):
        from tools.guardrails.budget import BudgetError, resolve_unique_merge_base

        left_blob = self.git("hash-object", "-w", "--stdin", input=b"left root\n").stdout.decode().strip()
        right_blob = self.git("hash-object", "-w", "--stdin", input=b"right root\n").stdout.decode().strip()
        left_tree = self.git("mktree", input=f"100644 blob {left_blob}\tleft\n".encode()).stdout.decode().strip()
        right_tree = self.git("mktree", input=f"100644 blob {right_blob}\tright\n".encode()).stdout.decode().strip()
        left = self.commit_tree(left_tree, message=b"distinct left root\n")
        right = self.commit_tree(right_tree, message=b"distinct right root\n")
        left_branch = self.commit_tree(self.empty_tree, left, message=b"left branch fixture\n")
        right_branch = self.commit_tree(self.empty_tree, right, message=b"right branch fixture\n")
        first = self.commit_tree(self.empty_tree, left_branch, right, message=b"first criss cross merge\n")
        second = self.commit_tree(self.empty_tree, right_branch, left, message=b"second criss cross merge\n")
        bases = self.git("merge-base", "--all", first, second).stdout.splitlines()
        self.assertEqual(len(bases), 2)
        with self.assertRaises(BudgetError):
            resolve_unique_merge_base(self.root, first, second)

    def test_budget_unknown_path(self):
        from tools.guardrails.budget import validate_fork_inventory

        self.write("outside/local.txt", b"fixture\n")
        self.git("add", "-A")
        self.assertEqual(validate_fork_inventory(self.root, self.empty_tree, self.tree()), ("P_PATH",))

    def test_budget_upstream_collision(self):
        from tools.guardrails.budget import find_upstream_collisions

        base_commit = self.empty_commit
        self.git("checkout", "-qb", "fork", base_commit)
        self.write("tools/shared-fixture.py", b"fork copy\n")
        self.git("add", "-A")
        self.git("commit", "-qm", "chore: fixture fork path")
        fork_tree = self.git("rev-parse", "HEAD^{tree}").stdout.decode().strip()

        self.git("checkout", "-qb", "upstream-fixture", base_commit)
        self.write("tools/shared-fixture.py", b"upstream path\n")
        self.git("add", "-A")
        self.git("commit", "-qm", "chore: fixture upstream path")
        upstream_tree = self.git("rev-parse", "HEAD^{tree}").stdout.decode().strip()
        self.assertEqual(
            find_upstream_collisions(self.root, self.empty_tree, fork_tree, upstream_tree),
            ("P_COLLISION",),
        )

    def test_budget_path_prefix_collisions_both_directions(self):
        from tools.guardrails.budget import find_upstream_collisions

        self.write("lanlink/child.kt", b"fork child\n")
        self.git("add", "-A")
        fork_descendant = self.tree()
        self.git("reset", "--hard", self.empty_commit)
        self.git("clean", "-fd")
        self.write("lanlink", b"upstream file\n")
        self.git("add", "-A")
        upstream_file = self.tree()
        with self.subTest("upstream file conflicts with fork directory"):
            self.assertEqual(
                find_upstream_collisions(self.root, self.empty_tree, fork_descendant, upstream_file),
                ("P_COLLISION",),
            )

        self.git("reset", "--hard", self.empty_commit)
        self.git("clean", "-fd")
        self.write("design", b"fork file\n")
        self.git("add", "-A")
        fork_descendant = self.tree()
        self.git("reset", "--hard", self.empty_commit)
        self.git("clean", "-fd")
        self.write("design/child.md", b"upstream child\n")
        self.git("add", "-A")
        upstream_file = self.tree()
        with self.subTest("upstream directory conflicts with fork file"):
            self.assertEqual(
                find_upstream_collisions(self.root, self.empty_tree, fork_descendant, upstream_file),
                ("P_COLLISION",),
            )

    def test_budget_rename_delete_mode(self):
        from tools.guardrails.budget import evaluate_upstream_hooks, raw_blob_delta, validate_fork_inventory

        before = b"same line\n" * 4000 + b"old tail\n"
        after = b"same line\n" * 4000 + b"new tail\n"
        self.assertEqual(raw_blob_delta(before, after), (1, 1))

        self.write(H_PATHS[0], b"one\n")
        self.write(H_PATHS[1], b"same\n")
        self.git("add", "-A")
        self.git("commit", "-qm", "chore: fixture hook baseline")
        baseline = self.git("rev-parse", "HEAD^{tree}").stdout.decode().strip()
        self.git("rm", H_PATHS[0])
        self.write(H_PATHS[1], b"same\n", 0o755)
        self.write("tools/moved-fixture.py", b"one\n")
        self.git("add", "-A")
        candidate = self.tree()
        report = evaluate_upstream_hooks(self.root, baseline, candidate)
        self.assertEqual(report.findings, ())
        self.assertEqual((report.changed_base_paths, report.added_lines, report.deleted_lines), (2, 0, 1))
        self.assertEqual(validate_fork_inventory(self.root, baseline, candidate), ())

    def test_budget_changed_fork_file_and_special_entries(self):
        from tools.guardrails.budget import validate_fork_inventory

        self.write("tools/fixture.py", b"initial\n")
        self.git("add", "-A")
        base = self.tree()
        self.write("tools/fixture.py", b"updated\n")
        self.git("add", "-A")
        self.assertEqual(validate_fork_inventory(self.root, base, self.tree()), ())

        self.git("reset", "--hard", self.empty_commit)
        self.git("clean", "-fd")
        (self.root / "tools").mkdir()
        (self.root / "tools" / "fixture-link").symlink_to("fixture.py")
        self.git("add", "-A")
        self.assertEqual(validate_fork_inventory(self.root, self.empty_tree, self.tree()), ("P_PATH",))

        self.git("reset", "--hard", self.empty_commit)
        self.git("clean", "-fd")
        self.git("update-index", "--add", "--cacheinfo", f"160000,{self.empty_commit},tools/submodule")
        self.assertEqual(validate_fork_inventory(self.root, self.empty_tree, self.tree()), ("P_PATH",))

    def test_budget_hook_gitlink_and_directory_transitions(self):
        from tools.guardrails.budget import evaluate_upstream_hooks

        self.write(H_PATHS[0], b"base\n")
        self.git("add", "-A")
        self.git("commit", "-qm", "chore: hook transition base")
        baseline_commit = self.git("rev-parse", "HEAD").stdout.decode().strip()
        baseline = self.git("rev-parse", "HEAD^{tree}").stdout.decode().strip()
        self.git("update-index", "--force-remove", H_PATHS[0])
        self.git("update-index", "--add", "--cacheinfo", f"160000,{self.empty_commit},{H_PATHS[0]}")
        gitlink_report = evaluate_upstream_hooks(self.root, baseline, self.tree())
        self.assertIn("P_PATH", gitlink_report.findings)

        self.git("reset", "--hard", baseline_commit)
        self.git("clean", "-fd")
        self.git("rm", H_PATHS[0])
        child_oid = self.git("hash-object", "-w", "--stdin", input=b"child\n").stdout.decode().strip()
        self.git("update-index", "--add", "--cacheinfo", f"100644,{child_oid},{H_PATHS[0]}/child.kt")
        directory_report = evaluate_upstream_hooks(self.root, baseline, self.tree())
        from tools.guardrails.budget import validate_fork_inventory
        self.assertEqual(
            validate_fork_inventory(self.root, baseline, self.tree()),
            ("P_PATH",),
        )

    def test_staged_budget_uses_canonical_upstream_and_bootstrap(self):
        baseline_path = H_PATHS[0]
        self.write(baseline_path, b"base\n")
        self.git("add", "-A")
        self.git("commit", "-qm", "chore: upstream fixture baseline")
        upstream = self.git("rev-parse", "HEAD").stdout.decode().strip()
        self.git("update-ref", "refs/remotes/upstream/master", upstream)
        self.git("config", "remote.upstream.url", "https://github.com/recloudstream/cloudstream.git")
        self.write(baseline_path, b"base\n" + b"added\n" * 41)
        self.git("add", "-A")
        command = [sys.executable, str(Path(__file__).resolve().parents[3] / "tools/guardrails/check.py"), "staged"]
        result = subprocess.run(command, cwd=self.root, env=self.env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        with self.subTest("staged exceeds hook budget"):
            self.assertEqual(result.returncode, 1)
            self.assertIn(b"P_BUDGET count=1", result.stderr)

        self.git("config", "--unset", "remote.upstream.url")
        self.git("config", "--unset", "tvlink.bootstrap")
        missing = subprocess.run(command, cwd=self.root, env=self.env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        with self.subTest("missing canonical upstream"):
            self.assertEqual(missing.returncode, 2)
            self.assertEqual(missing.stderr.strip(), b"E_BASE count=1")

        self.git("config", "remote.upstream.url", "https://example.invalid/untrusted.git")
        wrong_remote = subprocess.run(command, cwd=self.root, env=self.env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        with self.subTest("wrong canonical upstream URL"):
            self.assertEqual(wrong_remote.returncode, 2)
            self.assertEqual(wrong_remote.stderr.strip(), b"E_BASE count=1")

        self.git("config", "tvlink.bootstrap", "true")
        bootstrap = subprocess.run(command, cwd=self.root, env=self.env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        with self.subTest("bootstrap skips unavailable budget baseline"):
            self.assertEqual(bootstrap.returncode, 0)

if __name__ == "__main__":
    unittest.main()
