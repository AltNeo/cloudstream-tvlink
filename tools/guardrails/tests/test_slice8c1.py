import unittest

from ci import CiError, validate_opus_approval


class SliceEightC1Tests(unittest.TestCase):
    def approval_fixture(self):
        owner, head = "fixture-owner", "a" * 40
        created = "2026-01-01T00:00:00Z"
        labels = [{"name": "opus-approved"}]
        comments = [{"body": f"Opus-Reviewed-Head: {head}",
                     "user": {"login": owner, "type": "User"},
                     "created_at": created, "updated_at": created}]
        timeline = [{"event": "labeled", "label": {"name": "opus-approved"},
                     "actor": {"login": owner, "type": "User"},
                     "created_at": "2026-01-01T00:01:00Z"}]
        return head, owner, labels, comments, timeline

    def test_ci_approval_stale_head_rejected(self):
        head, owner, labels, comments, timeline = self.approval_fixture()
        comments[0]["body"] = "Opus-Reviewed-Head: " + "b" * 40
        with self.assertRaisesRegex(CiError, "P_APPROVAL"):
            validate_opus_approval(head, owner, labels, comments, timeline)

    def test_ci_label_by_non_owner_rejected(self):
        head, owner, labels, comments, timeline = self.approval_fixture()
        timeline[0]["actor"]["login"] = "other-reviewer"
        with self.assertRaisesRegex(CiError, "P_APPROVAL"):
            validate_opus_approval(head, owner, labels, comments, timeline)

    def test_ci_marker_by_non_owner_rejected(self):
        head, owner, labels, comments, timeline = self.approval_fixture()
        comments[0]["user"]["login"] = "other-reviewer"
        with self.assertRaisesRegex(CiError, "P_APPROVAL"):
            validate_opus_approval(head, owner, labels, comments, timeline)

    def test_ci_marker_edited_by_non_owner_rejected(self):
        head, owner, labels, comments, timeline = self.approval_fixture()
        comments[0]["user"]["login"] = "other-reviewer"
        comments[0]["updated_at"] = "2026-01-01T00:00:30Z"
        with self.assertRaisesRegex(CiError, "P_APPROVAL"):
            validate_opus_approval(head, owner, labels, comments, timeline)

    def test_ci_label_must_follow_marker(self):
        head, owner, labels, comments, timeline = self.approval_fixture()
        timeline[0]["created_at"] = "2025-12-31T23:59:59Z"
        with self.assertRaisesRegex(CiError, "P_APPROVAL"):
            validate_opus_approval(head, owner, labels, comments, timeline)

    def test_ci_current_owner_marker_and_later_label_are_accepted(self):
        head, owner, labels, comments, timeline = self.approval_fixture()
        self.assertTrue(validate_opus_approval(head, owner, labels, comments, timeline))


if __name__ == "__main__":
    unittest.main()
