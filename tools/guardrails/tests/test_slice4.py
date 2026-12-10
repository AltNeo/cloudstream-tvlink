import unittest


class SliceFourTermsTests(unittest.TestCase):
    def test_privacy_runtime_terms_hostname_user(self):
        from tools.guardrails.privacy import effective_local_terms

        fixture_home = "/" + "home/" + "fixture-user"
        terms = effective_local_terms(
            ["configured-private-term"],
            {
                "hostname": "fixture-host",
                "fqdn": "fixture-host.tv.example",
                "login": "fixture-user",
                "home": fixture_home,
                "git_name": "Fixture Maintainer",
                "git_email": "fixture-part@tv.example",
                "adb_serials": ["fixture-device-serial"],
            },
        )
        for term in (
            "configured-private-term", "fixture-host", "fixture-host.tv.example",
            "fixture-user", fixture_home, "Fixture Maintainer",
            "fixture-part", "fixture-device-serial",
        ):
            self.assertIn(term, terms)

    def test_privacy_missing_terms(self):
        from tools.guardrails.privacy import require_local_terms

        with self.assertRaisesRegex(ValueError, "E_TERMS"):
            require_local_terms([])
        with self.assertRaisesRegex(ValueError, "E_TERMS"):
            require_local_terms(["", "  "])
        self.assertEqual(require_local_terms(["fixture-term"]), ("fixture-term",))

    def test_meta_author_email_not_noreply(self):
        from tools.guardrails.privacy import validate_git_ident

        self.assertEqual(
            validate_git_ident("Fixture Maintainer", "fixture-author@tv.example"),
            ("P_IDENT",),
        )

    def test_meta_display_name_in_ident_allowed(self):
        from tools.guardrails.privacy import validate_git_ident

        self.assertEqual(
            validate_git_ident(
                "Fixture Maintainer", "123+fixture@users.noreply.github.com",
                public_names=("Fixture Maintainer",),
            ),
            (),
        )

    def test_display_name_in_content_blocked(self):
        from tools.guardrails.privacy import scan_text_with_local_terms

        result = scan_text_with_local_terms(
            "design/fixture.md", "Reviewed by Fixture Maintainer.\n",
            ("Fixture Maintainer",),
        )
        self.assertEqual(result.findings, ("P_TERM",))

    def test_local_terms_token_boundary(self):
        from tools.guardrails.privacy import scan_local_terms

        self.assertEqual(scan_local_terms("the host is local", ("host",)), ())
        self.assertEqual(scan_local_terms("host: fixture", ("host",)), ("P_TERM",))
        self.assertEqual(scan_local_terms("prefixfixturetail", ("fixture",)), ("P_TERM",))


if __name__ == "__main__":
    unittest.main()
