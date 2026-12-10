import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from ci import CiError, evaluate_candidate_policy, run_protected_push, validate_pr_text, verify_merge_envelope


class SliceEightG1Tests(unittest.TestCase):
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

    def fixture(self, merge_ident=True):
        spec = self.repo / "design/lanlink/tasks/T00a-fixture.md"
        checker = self.repo / "tools/guardrails/ci.py"
        spec.parent.mkdir(parents=True)
        checker.parent.mkdir(parents=True)
        spec.write_text("# Fixture\n\nStatus: approved\n\nScope: `tools/guardrails/**`\n", encoding="utf-8")
        checker.write_text("trusted policy bytes\n", encoding="utf-8")
        self.git("add", "design/lanlink/tasks/T00a-fixture.md", "tools/guardrails/ci.py")
        self.git("commit", "-qm", "docs: fixture policy base")
        base = self.git("rev-parse", "HEAD")
        candidate = self.repo / "tools/guardrails/new_policy.py"
        candidate.write_text("candidate data only\n", encoding="utf-8")
        self.git("add", "tools/guardrails/new_policy.py")
        self.git("commit", "-m", "feat: fixture policy data", "-m", "TvLink-Task: T00a")
        head = self.git("rev-parse", "HEAD")
        tree = self.git("rev-parse", f"{head}^{{tree}}")
        env = dict(self.env)
        if merge_ident:
            env.update(GIT_COMMITTER_NAME="GitHub", GIT_COMMITTER_EMAIL="noreply@github.com")
        merge = subprocess.run(["git", "commit-tree", tree, "-p", base, "-p", head],
                               cwd=self.repo, env=env, input=b"Merge pull request #11\n",
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True).stdout.decode().strip()
        self.git("checkout", "-q", "--detach", base)
        return base, head, merge

    def test_ci_platform_merge_identity(self):
        base, head, merge = self.fixture()
        owner = "fixture-owner"
        created = "2026-01-01T00:00:00Z"
        pull = {"number": 11, "state": "open", "merged_at": "2026-01-01T00:02:00Z",
                "merge_commit_sha": merge, "title": "Fixture policy", "body": "Clean body.",
                "base": {"ref": "lan-mobile-control", "sha": base},
                "head": {"sha": head}, "labels": [{"name": "opus-approved"}]}
        comments = [{"body": f"Opus-Reviewed-Head: {head}",
                     "user": {"login": owner, "type": "User"},
                     "created_at": created, "updated_at": created}]
        timeline = [{"event": "labeled", "label": {"name": "opus-approved"},
                     "actor": {"login": owner, "type": "User"},
                     "created_at": "2026-01-01T00:01:00Z"}]
        result = evaluate_candidate_policy(
            self.repo, base, head, merge, base, pull, comments, timeline, owner,
            ["Fixture Builder"], selfscan_boundary=base,
        )
        self.assertEqual(result["policy_state"], "success")
        pull["state"] = "closed"

        class Client:
            def list_closed_pulls(self, base_ref):
                return [pull]

            def list_comments(self, number):
                return comments

            def list_timeline(self, number):
                return timeline

        event_path = Path(self.temporary.name) / "push.json"
        import json
        event_path.write_text(json.dumps({"before": base, "after": merge,
                                          "ref": "refs/heads/lan-mobile-control",
                                          "repository": {"full_name": "fixture/repository"}}), encoding="utf-8")
        pushed = run_protected_push(self.repo, str(event_path), client=Client(), upstream_sha=base,
                                    fetch_objects=False, selfscan_boundary=base, owner_login=owner,
                                    public_names=["Fixture Builder"])
        self.assertEqual(pushed["policy_state"], "success")

        mismatch_env = dict(self.env, GIT_COMMITTER_NAME="Other Bot",
                            GIT_COMMITTER_EMAIL="noreply@github.com")
        mismatched = subprocess.run(
            ["git", "commit-tree", self.git("rev-parse", f"{merge}^{{tree}}"),
             "-p", base, "-p", head, "-m", "Merge pull request #12"],
            cwd=self.repo, env=mismatch_env, stdout=subprocess.PIPE,
            stderr=subprocess.PIPE, check=True,
        ).stdout.decode().strip()
        with self.assertRaises(CiError):
            verify_merge_envelope(self.repo, mismatched, base, head)

    def test_ci_null_pr_body(self):
        self.assertTrue(validate_pr_text("Fixture title", None))


if __name__ == "__main__":
    unittest.main()
