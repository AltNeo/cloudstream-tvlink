import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from ci import CiError, validate_task_history


class SliceEightG2Tests(unittest.TestCase):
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
        self.git("commit", "--allow-empty", "-qm", "chore: fixture root")

    def tearDown(self):
        self.temporary.cleanup()

    def git(self, *args):
        result = subprocess.run(["git", *args], cwd=self.repo, env=self.env,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        self.assertEqual(result.returncode, 0, result.stderr.decode("utf-8", "replace"))
        return result.stdout.decode().strip()

    def write(self, path, content):
        target = self.repo / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")

    def add_task(self, task_id="T001", scope="`app/src/**`"):
        path = f"design/lanlink/tasks/{task_id}-fixture.md"
        self.write(path, f"# Fixture task\n\nStatus: approved\n\nScope: {scope}\n")
        self.git("add", path)
        self.git("commit", "-qm", "docs: approve fixture task")
        return self.git("rev-parse", "HEAD")

    def commit(self, paths, message):
        self.git("add", *paths)
        message_path = Path(self.temporary.name) / "message.txt"
        message_path.write_text(message, encoding="utf-8")
        self.git("commit", "-F", str(message_path))
        return self.git("rev-parse", "HEAD")

    def test_ci_approved_product_task_scope(self):
        base = self.add_task(scope="`app/src/**`")
        self.write("app/src/Fixture.kt", "package fixture\n")
        head = self.commit(["app/src/Fixture.kt"],
                           "feat: add fixture product file\n\nTvLink-Task: T001\n")
        self.assertEqual(validate_task_history(self.repo, base, head), ("T001",))

        self.write("README.md", "outside the task scope\n")
        outside = self.commit(["README.md"], "docs: out of scope\n\nTvLink-Task: T001\n")
        with self.assertRaisesRegex(CiError, "P_SCOPE"):
            validate_task_history(self.repo, base, outside)

    def test_ci_task_trailer_with_attribution(self):
        base = self.add_task(scope="`app/src/**`")
        self.write("app/src/Fixture.kt", "package fixture\n")
        head = self.commit(["app/src/Fixture.kt"],
                           "feat: attributed fixture\n\nTvLink-Task: T001\n"
                           "Co-authored-by: Fixture Builder <123+fixture@users.noreply.github.com>\n")
        self.assertEqual(validate_task_history(self.repo, base, head), ("T001",))

    def test_ci_task_evidence_is_unique_and_tooling_is_checked_per_commit(self):
        base = self.add_task(scope="`**`")
        self.write("tools/guardrails/temporary.py", "fixture tooling change\n")
        first = self.commit(["tools/guardrails/temporary.py"],
                            "feat: temporary tooling change\n\nTvLink-Task: T001\n")
        (self.repo / "tools/guardrails/temporary.py").unlink()
        reverted = self.commit(["tools/guardrails/temporary.py"],
                               "fix: revert temporary tooling\n\nTvLink-Task: T001\n")
        self.assertEqual(self.git("diff", "--name-only", base, reverted), "")
        with self.assertRaisesRegex(CiError, "P_SCOPE"):
            validate_task_history(self.repo, base, reverted)

        self.assertNotEqual(first, base)

    def test_ci_candidate_only_and_ambiguous_task_specs_fail(self):
        self.write("design/lanlink/tasks/T001-candidate.md",
                   "# Candidate\n\nStatus: approved\n\nScope: `app/src/**`\n")
        self.write("app/src/Candidate.kt", "package fixture\n")
        self.git("add", "design/lanlink/tasks/T001-candidate.md", "app/src/Candidate.kt")
        self.git("commit", "-m", "feat: candidate-only task", "-m", "TvLink-Task: T001")
        head = self.git("rev-parse", "HEAD")
        with self.assertRaisesRegex(CiError, "P_TASK"):
            validate_task_history(self.repo, self.git("rev-parse", f"{head}^"), head)

        self.write("design/lanlink/tasks/T001-first.md",
                   "# First\n\nStatus: approved\n\nScope: `app/src/**`\n")
        self.write("design/lanlink/tasks/T001-second.md",
                   "# Second\n\nStatus: approved\n\nScope: `app/src/**`\n")
        self.git("add", "design/lanlink/tasks/T001-first.md", "design/lanlink/tasks/T001-second.md")
        self.git("commit", "-qm", "docs: add ambiguous fixture specs")
        base = self.git("rev-parse", "HEAD")
        self.write("app/src/Ambiguous.kt", "package fixture\n")
        ambiguous = self.commit(["app/src/Ambiguous.kt"],
                                "feat: ambiguous task\n\nTvLink-Task: T001\n")
        with self.assertRaisesRegex(CiError, "P_TASK"):
            validate_task_history(self.repo, base, ambiguous)

    def test_ci_duplicate_missing_body_only_and_malformed_task_trailers_fail(self):
        base = self.add_task(scope="`app/src/**`")
        messages = (
            "feat: duplicate\n\nTvLink-Task: T001\nTvLink-Task: T001\n",
            "feat: missing evidence\n\nNo task trailer.\n",
            "feat: body marker\n\nTvLink-Task: T001\n\nMarker in body only.\n",
            "feat: malformed task\n\nTvLink-Task: invalid\n",
        )
        for index, message in enumerate(messages):
            with self.subTest(index=index):
                self.git("checkout", "-q", "--detach", base)
                path = f"app/src/Case{index}.kt"
                self.write(path, "package fixture\n")
                head = self.commit([path], message)
                with self.assertRaisesRegex(CiError, "P_TASK"):
                    validate_task_history(self.repo, base, head)


if __name__ == "__main__":
    unittest.main()
