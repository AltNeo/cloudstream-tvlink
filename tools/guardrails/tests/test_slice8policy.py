import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from ci import CiError, evaluate_candidate_policy, run_policy, run_protected_push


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

    def test_ci_policy_entry_uses_mocked_github_and_pinned_objects(self):
        task = self.repo / "design/lanlink/tasks/T00a-fixture.md"
        checker = self.repo / "tools/guardrails/ci.py"
        task.parent.mkdir(parents=True, exist_ok=True)
        checker.parent.mkdir(parents=True, exist_ok=True)
        task.write_text("# Fixture\n\nStatus: approved\n\nScope: `tools/guardrails/**`\n", encoding="utf-8")
        checker.write_text("trusted base checker\n", encoding="utf-8")
        self.git("add", "design/lanlink/tasks/T00a-fixture.md", "tools/guardrails/ci.py")
        self.git("commit", "-qm", "docs: fixture approved policy base")
        base = self.git("rev-parse", "HEAD")
        candidate = self.repo / "tools/guardrails/new_policy.py"
        candidate.write_text("candidate bytes only\n", encoding="utf-8")
        self.git("add", "tools/guardrails/new_policy.py")
        self.git("commit", "-m", "feat: add candidate policy bytes", "-m", "TvLink-Task: T00a")
        head = self.git("rev-parse", "HEAD")
        tree = self.git("rev-parse", f"{head}^{{tree}}")
        merge = subprocess.run(["git", "commit-tree", tree, "-p", base, "-p", head],
                               cwd=self.repo, env=self.env, input=b"Merge pull request #10\n",
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True).stdout.decode().strip()
        self.git("checkout", "-q", "--detach", base)
        owner = "fixture-owner"
        created = "2026-01-01T00:00:00Z"
        pull = {"number": 10, "state": "open", "title": "Fixture policy", "body": "Clean body.",
                "base": {"ref": "lan-mobile-control", "sha": base}, "head": {"sha": head},
                "labels": [{"name": "opus-approved"}]}
        class Client:
            def get_pull(self, number):
                return pull

            def list_comments(self, number):
                return [{"body": f"Opus-Reviewed-Head: {head}",
                         "user": {"login": owner, "type": "User"},
                         "created_at": created, "updated_at": created}]

            def list_timeline(self, number):
                return [{"event": "labeled", "label": {"name": "opus-approved"},
                         "actor": {"login": owner, "type": "User"},
                         "created_at": "2026-01-01T00:01:00Z"}]

            def get_repository_variable(self, name):
                return {"name": name, "value": "Fixture Builder"}

        event = {"action": "synchronize", "number": 10,
                 "repository": {"full_name": "fixture/repository"}, "pull_request": pull}
        event_path = Path(self.temporary.name) / "event.json"
        event_path.write_text(__import__("json").dumps(event), encoding="utf-8")
        result = run_policy(self.repo, str(event_path), client=Client(), upstream_sha=base,
                            merge_sha=merge, fetch_objects=False, selfscan_boundary=base,
                            owner_login=owner)
        self.assertEqual(result, {"policy_state": "success", "opus_state": "success", "head": head})

    def test_ci_protected_push_uses_pre_push_checker_and_trusted_PR_metadata(self):
        task = self.repo / "design/lanlink/tasks/T00a-fixture.md"
        checker = self.repo / "tools/guardrails/ci.py"
        task.parent.mkdir(parents=True, exist_ok=True)
        checker.parent.mkdir(parents=True, exist_ok=True)
        task.write_text("# Fixture\n\nStatus: approved\n\nScope: `tools/guardrails/**`\n", encoding="utf-8")
        checker.write_text("trusted base checker\n", encoding="utf-8")
        self.git("add", "design/lanlink/tasks/T00a-fixture.md", "tools/guardrails/ci.py")
        self.git("commit", "-qm", "docs: fixture approved policy base")
        base = self.git("rev-parse", "HEAD")
        candidate = self.repo / "tools/guardrails/new_policy.py"
        candidate.write_text("candidate data only\n", encoding="utf-8")
        self.git("add", "tools/guardrails/new_policy.py")
        self.git("commit", "-m", "feat: add candidate policy data", "-m", "TvLink-Task: T00a")
        head = self.git("rev-parse", "HEAD")
        tree = self.git("rev-parse", f"{head}^{{tree}}")
        merge = subprocess.run(["git", "commit-tree", tree, "-p", base, "-p", head],
                               cwd=self.repo, env=self.env, input=b"Merge pull request #11\n",
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True).stdout.decode().strip()
        self.git("checkout", "-q", "--detach", base)
        owner, created = "fixture-owner", "2026-01-01T00:00:00Z"
        pull = {"number": 11, "state": "closed", "merged_at": "2026-01-01T00:02:00Z",
                "merge_commit_sha": merge, "title": "Fixture policy", "body": "Clean body.",
                "base": {"ref": "lan-mobile-control", "sha": base},
                "head": {"sha": head}, "labels": [{"name": "opus-approved"}]}

        class Client:
            def list_closed_pulls(self, base_ref):
                return [pull]

            def list_comments(self, number):
                return [{"body": f"Opus-Reviewed-Head: {head}",
                         "user": {"login": owner, "type": "User"},
                         "created_at": created, "updated_at": created}]

            def list_timeline(self, number):
                return [{"event": "labeled", "label": {"name": "opus-approved"},
                         "actor": {"login": owner, "type": "User"},
                         "created_at": "2026-01-01T00:01:00Z"}]

        event = {"before": base, "after": merge, "ref": "refs/heads/lan-mobile-control",
                 "repository": {"full_name": "fixture/repository"}}
        event_path = Path(self.temporary.name) / "push-event.json"
        event_path.write_text(__import__("json").dumps(event), encoding="utf-8")
        result = run_protected_push(self.repo, str(event_path), client=Client(), upstream_sha=base,
                                    fetch_objects=False, selfscan_boundary=base,
                                    owner_login=owner, public_names=["Fixture Builder"])
        self.assertEqual(result, {"policy_state": "success", "head": merge})


if __name__ == "__main__":
    unittest.main()
