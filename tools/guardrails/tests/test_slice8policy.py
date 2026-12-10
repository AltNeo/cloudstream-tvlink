import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from ci import CiError, evaluate_candidate_policy


class SliceEightPolicyTests(unittest.TestCase):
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

    def test_ci_trusted_policy_uses_mocked_metadata_and_candidate_as_data(self):
        task = self.repo / "design/lanlink/tasks/T00a-fixture.md"
        checker = self.repo / "tools/guardrails/ci.py"
        task.parent.mkdir(parents=True)
        checker.parent.mkdir(parents=True)
        task.write_text("# Fixture\n\nStatus: approved\n\nScope: `tools/guardrails/**`\n", encoding="utf-8")
        checker.write_text("trusted base checker\n", encoding="utf-8")
        self.git("add", "design/lanlink/tasks/T00a-fixture.md", "tools/guardrails/ci.py")
        self.git("commit", "-qm", "docs: fixture approved policy base")
        base = self.git("rev-parse", "HEAD")

        candidate = self.repo / "tools/guardrails/new_policy.py"
        candidate.write_text("def candidate_data():\n    return 'clean'\n", encoding="utf-8")
        self.git("add", "tools/guardrails/new_policy.py")
        self.git("commit", "-m", "feat: add fixture policy data", "-m", "TvLink-Task: T00a")
        head = self.git("rev-parse", "HEAD")
        tree = self.git("rev-parse", f"{head}^{{tree}}")
        merge = subprocess.run(["git", "commit-tree", tree, "-p", base, "-p", head],
                               cwd=self.repo, env=self.env, input=b"Merge pull request #9\n",
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True).stdout.decode().strip()

        owner = "fixture-owner"
        comment_time = "2026-01-01T00:00:00Z"
        pull = {"state": "open", "title": "Fixture policy", "body": "Clean review text.",
                "base": {"ref": "lan-mobile-control", "sha": base},
                "head": {"sha": head}, "labels": [{"name": "opus-approved"}]}
        comments = [{"body": f"Opus-Reviewed-Head: {head}",
                     "user": {"login": owner, "type": "User"},
                     "created_at": comment_time, "updated_at": comment_time}]
        timeline = [{"event": "labeled", "label": {"name": "opus-approved"},
                     "actor": {"login": owner, "type": "User"},
                     "created_at": "2026-01-01T00:01:00Z"}]
        result = evaluate_candidate_policy(self.repo, base, head, merge, base, pull,
                                           comments, timeline, owner, ["Fixture Builder"],
                                           selfscan_boundary=base)
        self.assertEqual(result, {"policy_state": "success", "opus_state": "success", "head": head})

        private_ip = ".".join(("10", "42", "53", "64"))
        pull["body"] = f"Reach this address: {private_ip}"
        with self.assertRaisesRegex(CiError, "P_IP"):
            evaluate_candidate_policy(self.repo, base, head, merge, base, pull,
                                      comments, timeline, owner, ["Fixture Builder"],
                                      selfscan_boundary=base)


if __name__ == "__main__":
    unittest.main()
