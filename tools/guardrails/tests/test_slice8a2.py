import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from ci import CiError, validate_task_history, validate_tooling_approval


class SliceEightA2Tests(unittest.TestCase):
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

    def write_task(self, scope):
        path = self.repo / "design/lanlink/tasks/T00a-fixture.md"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(f"# Fixture task\n\nStatus: approved\n\nScope: {scope}\n", encoding="utf-8")
        return path

    def commit(self, paths, subject):
        self.git("add", *paths)
        self.git("commit", "-m", subject, "-m", "TvLink-Task: T00a")
        return self.git("rev-parse", "HEAD")

    def test_ci_policy_flags_workflow_or_checker_change(self):
        self.write_task("`tools/guardrails/**`, `.github/workflows/tvlink-guardrails.yml`")
        self.git("add", "design/lanlink/tasks/T00a-fixture.md")
        self.git("commit", "-qm", "docs: approve fixture tooling task")
        base = self.git("rev-parse", "HEAD")
        checker = self.repo / "tools/guardrails/check.py"
        checker.parent.mkdir(parents=True)
        checker.write_text("trusted fixture checker\n", encoding="utf-8")
        head = self.commit(["tools/guardrails/check.py"], "test: fixture tooling change")

        with self.assertRaisesRegex(CiError, "P_TOOLING_APPROVAL"):
            validate_tooling_approval(self.repo, base, head, head_approved=False)
        self.assertEqual(validate_tooling_approval(self.repo, base, head, head_approved=True),
                         ("tools/guardrails/check.py",))

    def test_ci_tooling_change_requires_approved_base_scope(self):
        task = self.write_task("`tools/safe/**`, `design/lanlink/tasks/**`")
        self.git("add", "design/lanlink/tasks/T00a-fixture.md")
        self.git("commit", "-qm", "docs: approve narrow fixture task")
        base = self.git("rev-parse", "HEAD")
        task.write_text("# Fixture task\n\nStatus: approved\n\nScope: `tools/guardrails/**`\n", encoding="utf-8")
        checker = self.repo / "tools/guardrails/check.py"
        checker.parent.mkdir(parents=True)
        checker.write_text("candidate checker\n", encoding="utf-8")
        head = self.commit(["design/lanlink/tasks/T00a-fixture.md", "tools/guardrails/check.py"],
                           "test: attempt to expand protected scope")

        with self.assertRaisesRegex(CiError, "P_SCOPE"):
            validate_task_history(self.repo, base, head)


if __name__ == "__main__":
    unittest.main()
