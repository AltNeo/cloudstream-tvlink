import unittest

from tools.guardrails.history import validate_message_shape


class RoleTrailerTests(unittest.TestCase):
    def findings(self, message):
        return validate_message_shape(message, (), 0, 0)

    def test_green_requires_distinct_roles_in_final_trailer_block(self):
        for prefix in ("feat", "fix", "feat(ui)", "fix(store)"):
            for trailers in ("", "Gatekeeper: agent-a\n", "Implemented-By: agent-b\n",
                             "Gatekeeper: agent-a\nImplemented-By: agent-a\n",
                             "Gatekeeper: agent-a\nImplemented-By: \n",
                             "Gatekeeper: agent-a\nGatekeeper: agent-b\nImplemented-By: agent-c\n",
                             "Gatekeeper: agent-a\nImplemented-By: agent-b\n\nbody\n"):
                with self.subTest(prefix=prefix, trailers=trailers):
                    self.assertTrue(self.findings(f"{prefix}: example\n\n{trailers}"))
            self.assertFalse(self.findings(f"{prefix}: example\n\nGatekeeper: agent-a\nImplemented-By: agent-b\n"))

    def test_red_requires_gatekeeper(self):
        self.assertTrue(self.findings("test: behavior\n"))
        self.assertFalse(self.findings("test: behavior\n\nGatekeeper: agent-a\n"))

    def test_unrelated_prefix_remains_valid(self):
        self.assertFalse(self.findings("docs: explain behavior\n"))
