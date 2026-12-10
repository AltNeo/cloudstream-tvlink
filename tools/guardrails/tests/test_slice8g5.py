import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import ci


class SliceEightG5Tests(unittest.TestCase):
    def event(self, directory):
        head, base = "a" * 40, "b" * 40
        path = Path(directory) / "pull-event.json"
        path.write_text(json.dumps({
            "number": 18,
            "repository": {"full_name": "fixture/repository"},
            "pull_request": {"head": {"sha": head}, "base": {"ref": "lan-mobile-control"}},
        }), encoding="utf-8")
        return path, head

    def reporter(self, head):
        class Client:
            def __init__(self):
                self.writes = []
                self.pull = {"number": 18, "state": "open",
                             "head": {"sha": head},
                             "base": {"ref": "lan-mobile-control"},
                             "labels": [{"name": "opus-approved"}]}

            def get_pull(self, number):
                return self.pull

            def list_open_pulls(self, base_ref):
                return [self.pull]

            def list_comments(self, number):
                return [{"body": f"Opus-Reviewed-Head: {head}",
                         "user": {"login": "fixture-owner", "type": "User"},
                         "created_at": "2026-01-01T00:00:00Z",
                         "updated_at": "2026-01-01T00:00:00Z"}]

            def list_timeline(self, number):
                return [{"event": "labeled", "label": {"name": "opus-approved"},
                         "actor": {"login": "fixture-owner", "type": "User"},
                         "created_at": "2026-01-01T00:01:00Z"}]

            def create_status(self, **status):
                self.writes.append(status)

        return Client()

    def test_ci_reporter_requires_tested_head(self):
        with tempfile.TemporaryDirectory() as temporary:
            event, head = self.event(temporary)
            for extra, expected, expected_writes in (
                ([], 1, 0),
                (["--tested-head", "c" * 40], 1, 0),
                (["--tested-head", head], 0, 2),
            ):
                with self.subTest(extra=extra):
                    client = self.reporter(head)
                    with mock.patch.object(ci, "GitHubClient", return_value=client):
                        try:
                            status = ci.main(["report", "--event", str(event),
                                              "--policy", "success", "--opus", "success", *extra])
                        except SystemExit as exc:
                            status = exc.code
                    self.assertEqual(status, expected)
                    self.assertEqual(len(client.writes), expected_writes)

    def test_ci_trusted_checkouts_do_not_persist_credentials(self):
        workflow = (Path(__file__).resolve().parents[3] /
                    ".github/workflows/tvlink-guardrails.yml").read_text(encoding="utf-8")
        self.assertEqual(workflow.count("persist-credentials: false"), 2)
        self.assertIn("needs.policy.outputs.head_sha == github.event.pull_request.head.sha", workflow)


if __name__ == "__main__":
    unittest.main()
