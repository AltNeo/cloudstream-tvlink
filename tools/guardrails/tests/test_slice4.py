import unittest
import os
from pathlib import Path
import subprocess
import tempfile
from unittest import mock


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

        self.assertEqual(scan_local_terms("the host is local", ("host",)), ("P_TERM",))
        self.assertEqual(scan_local_terms("ghostly", ("host",)), ())
        self.assertEqual(scan_local_terms("host: fixture", ("host",)), ("P_TERM",))
        self.assertEqual(scan_local_terms("prefixfixturetail", ("fixture",)), ("P_TERM",))

    def test_runtime_terms_match_on_boundaries_and_drop_generic_hosts(self):
        from tools.guardrails.privacy import effective_local_terms, scan_local_terms

        fixture_home = "/" + "home/" + "fixture-user"
        terms = effective_local_terms(
            ("configuredfixture",),
            {
                "hostname": "ubuntu",
                "fqdn": "localhost.localdomain",
                "login": "fixture-user",
                "home": fixture_home,
                "git_name": "Fixture Maintainer",
            },
        )
        self.assertEqual(scan_local_terms("ubuntu has updates", terms), ("P_TERM",))
        self.assertEqual(scan_local_terms("an ubuntuish example", terms), ())
        self.assertEqual(scan_local_terms("localhost.localdomain is generic", terms), ())

    def test_runtime_terms_read_global_git_config(self):
        from tools.guardrails.privacy import effective_local_terms

        with tempfile.TemporaryDirectory() as temporary:
            home = Path(temporary)
            config = home / "global-config"
            config.write_text(
                "[user]\n\tname = Fixture Global Name\n\temail = global-fixture@tv.example\n",
                encoding="utf-8",
            )
            with mock.patch.dict(os.environ, {
                "HOME": str(home), "GIT_CONFIG_GLOBAL": str(config),
                "GIT_CONFIG_SYSTEM": os.devnull, "GIT_CONFIG_NOSYSTEM": "1",
            }, clear=False):
                subprocess.run(["git", "init", "-q"], cwd=home, check=True)
                previous = Path.cwd()
                try:
                    os.chdir(home)
                    terms = effective_local_terms(("configuredfixture",))
                finally:
                    os.chdir(previous)
        self.assertIn("Fixture Global Name", terms)
        self.assertIn("global-fixture", terms)

    def test_git_hub_and_trusted_bot_noreply_idents(self):
        from tools.guardrails.privacy import validate_git_ident

        self.assertEqual(
            validate_git_ident(
                "GitHub", "noreply@github.com", public_names=("GitHub",),
                trusted_bot_emails=("noreply@github.com",),
            ),
            (),
        )
        self.assertEqual(
            validate_git_ident(
                "github-actions[bot]", "123+github-actions[bot]@users.noreply.github.com",
                trusted_bot_names=("github-actions[bot]",),
                trusted_bot_emails=("123+github-actions[bot]@users.noreply.github.com",),
            ),
            (),
        )


if __name__ == "__main__":
    unittest.main()
