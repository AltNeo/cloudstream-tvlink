import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from ci import CiError, run_policy, run_protected_push


class SliceEightG3Tests(unittest.TestCase):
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

    def write(self, path, value):
        target = self.repo / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(value, encoding="utf-8")

    def commit(self, paths, subject, trailer=None):
        self.git("add", *paths)
        message = subject + ("\n\n" + trailer + "\n" if trailer else "\n")
        message_path = Path(self.temporary.name) / "message.txt"
        message_path.write_text(message, encoding="utf-8")
        self.git("commit", "-F", str(message_path))
        return self.git("rev-parse", "HEAD")

    def fixture(self, untagged_fork_commit=False):
        common = self.git("rev-parse", "HEAD")
        self.git("checkout", "-qb", "upstream")
        self.write(".github/workflows/tvlink-guardrails.yml", "name: fixture upstream workflow\n")
        upstream = self.commit([".github/workflows/tvlink-guardrails.yml"],
                               "ci: update upstream workflow")
        self.git("checkout", "-qb", "fork", common)
        self.write("design/lanlink/tasks/T00a-fixture.md",
                   "# Fixture\n\nStatus: approved\n\nScope: `app/src/main/java/com/lagradost/cloudstream3/tvlink/**`\n")
        self.write("tools/guardrails/ci.py", "trusted policy fixture\n")
        base = self.commit(["design/lanlink/tasks/T00a-fixture.md", "tools/guardrails/ci.py"],
                           "docs: fixture trusted policy base")
        self.write("app/src/main/java/com/lagradost/cloudstream3/tvlink/Feature.kt", "package fixture\n")
        task = self.commit(["app/src/main/java/com/lagradost/cloudstream3/tvlink/Feature.kt"],
                           "feat: add fixture feature", "TvLink-Task: T00a")
        if untagged_fork_commit:
            self.write("app/src/main/java/com/lagradost/cloudstream3/tvlink/Other.kt", "package fixture\n")
            task = self.commit(["app/src/main/java/com/lagradost/cloudstream3/tvlink/Other.kt"],
                               "feat: untagged fork change")
        automatic = self.git("merge-tree", "--write-tree", task, upstream).splitlines()[0]
        sync_message = f"chore: sync upstream {upstream}\n\nTvLink-Task: T00a\n"
        sync = subprocess.run(["git", "commit-tree", automatic, "-p", task, "-p", upstream],
                              cwd=self.repo, env=self.env, input=sync_message.encode(),
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True).stdout.decode().strip()
        merge = subprocess.run(["git", "commit-tree", automatic, "-p", base, "-p", sync],
                               cwd=self.repo, env=self.env, input=b"Merge pull request #13\n",
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True).stdout.decode().strip()
        self.git("checkout", "-q", "--detach", base)
        owner, created = "fixture-owner", "2026-01-01T00:00:00Z"
        pull = {"number": 13, "state": "open", "merged_at": "2026-01-01T00:02:00Z",
                "merge_commit_sha": merge, "title": "Fixture sync", "body": "Clean body.",
                "base": {"ref": "lan-mobile-control", "sha": base},
                "head": {"sha": sync}, "labels": [{"name": "opus-approved"}]}
        comments = [{"body": f"Opus-Reviewed-Head: {sync}",
                     "user": {"login": owner, "type": "User"},
                     "created_at": created, "updated_at": created}]
        timeline = [{"event": "labeled", "label": {"name": "opus-approved"},
                     "actor": {"login": owner, "type": "User"},
                     "created_at": "2026-01-01T00:01:00Z"}]

        class Client:
            def get_pull(self, number):
                return pull

            def get_repository_variable(self, name):
                return {"name": name, "value": "Fixture Builder"}

            def list_comments(self, number):
                return comments

            def list_timeline(self, number):
                return timeline

            def list_closed_pulls(self, base_ref):
                closed = dict(pull, state="closed")
                return [closed]

        event_path = Path(self.temporary.name) / "event.json"
        event_path.write_text(json.dumps({"action": "synchronize", "number": 13,
                                         "repository": {"full_name": "fixture/repository"},
                                         "pull_request": pull}), encoding="utf-8")
        push_path = Path(self.temporary.name) / "push.json"
        push_path.write_text(json.dumps({"before": base, "after": merge,
                                        "ref": "refs/heads/lan-mobile-control",
                                        "repository": {"full_name": "fixture/repository"}}), encoding="utf-8")
        return base, upstream, sync, merge, event_path, push_path, Client(), owner

    def test_ci_sync_pr_audits_fork_commits_only(self):
        base, upstream, head, merge, event, _, client, owner = self.fixture()
        result = run_policy(self.repo, str(event), client=client, upstream_sha=upstream,
                            merge_sha=merge, fetch_objects=False,
                            selfscan_boundary=base, owner_login=owner)
        self.assertEqual(result["policy_state"], "success")

    def test_ci_protected_push_audits_pinned_upstream_sync(self):
        base, upstream, _, _, _, push, client, owner = self.fixture()
        result = run_protected_push(self.repo, str(push), client=client, upstream_sha=upstream,
                                    fetch_objects=False, selfscan_boundary=base, owner_login=owner,
                                    public_names=["Fixture Builder"])
        self.assertEqual(result["policy_state"], "success")

    def test_ci_untagged_fork_change_still_fails_inside_sync_pr(self):
        base, upstream, _, merge, event, _, client, owner = self.fixture(untagged_fork_commit=True)
        result = run_policy(self.repo, str(event), client=client, upstream_sha=upstream,
                            merge_sha=merge, fetch_objects=False,
                            selfscan_boundary=base, owner_login=owner)
        self.assertEqual(result.get("error"), "P_TASK")


if __name__ == "__main__":
    unittest.main()
