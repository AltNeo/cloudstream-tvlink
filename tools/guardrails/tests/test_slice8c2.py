import unittest

from ci import CiError, publish_statuses, required_app_status_passes


class SliceEightC2Tests(unittest.TestCase):
    def status_client(self, head):
        class Client:
            def __init__(self):
                self.created = []
                self.pull = {"number": 7, "state": "open", "base": {"ref": "lan-mobile-control"},
                             "head": {"sha": head}}

            def get_pull(self, number):
                return self.pull

            def list_open_pulls(self, base_ref):
                return [self.pull]

            def create_status(self, **status):
                self.created.append(status)

        return Client()

    def test_ci_status_targets_tested_head(self):
        head = "a" * 40
        client = self.status_client(head)
        published = publish_statuses(client, 7, "lan-mobile-control", head, "success", "failure")
        self.assertEqual([record["sha"] for record in client.created], [head, head])
        self.assertEqual([record["context"] for record in client.created], ["TVLink / policy", "TVLink / opus"])
        self.assertEqual(published[0][0], head)

        client.pull["head"]["sha"] = "b" * 40
        with self.assertRaisesRegex(CiError, "P_HEAD"):
            publish_statuses(client, 7, "lan-mobile-control", head, "success", "success")
        self.assertEqual(len(client.created), 2)

    def test_ci_status_from_actions_token_ignored(self):
        head, context, app_id = "a" * 40, "TVLink / policy", "fixture-app"
        statuses = [{"sha": head, "context": context, "state": "success", "app_id": "actions"}]
        self.assertFalse(required_app_status_passes(statuses, head, context, app_id))
        statuses.append({"sha": head, "context": context, "state": "success", "app_id": app_id})
        self.assertTrue(required_app_status_passes(statuses, head, context, app_id))


if __name__ == "__main__":
    unittest.main()
