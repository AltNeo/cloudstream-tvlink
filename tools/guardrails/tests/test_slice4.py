import unittest
import os
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from unittest import mock

ROOT = Path(__file__).resolve().parents[3]


class SliceFourTermsTests(unittest.TestCase):
    def test_staged_applies_enrollment_terms_and_idents_but_allows_empty_bootstrap(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / "repo"
            home = Path(temporary) / "home"
            root.mkdir()
            home.mkdir()
            env = dict(
                os.environ, HOME=str(home), GIT_CONFIG_GLOBAL=os.devnull,
                GIT_CONFIG_SYSTEM=os.devnull, GIT_CONFIG_NOSYSTEM="1",
            )

            def git(*args):
                return subprocess.run(
                    ["git", *args], cwd=root, env=env,
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                )

            self.assertEqual(git("init", "-q", "-b", "master").returncode, 0)
            self.assertEqual(git("config", "user.name", "Fixture Maintainer").returncode, 0)
            self.assertEqual(git("config", "tvlink.bootstrap", "true").returncode, 0)
            self.assertEqual(
                git("config", "user.email", "123+fixture@users.noreply.github.com").returncode, 0,
            )
            enrollment = root / ".git" / "info" / "tvlink-enrollment.json"
            enrollment.write_text(json.dumps({
                "private_terms": ["projectpineapple"],
                "public_ident_names": ["Fixture Maintainer"],
            }), encoding="utf-8")
            private_ips = (
                ".".join(("10", "41", "52", "63")),
                ".".join(("10", "61", "72", "83")),
            )
            (root / "note.txt").write_text(
                "projectpineapple " + " ".join(private_ips) + "\n", encoding="utf-8",
            )
            self.assertEqual(git("add", "note.txt").returncode, 0)
            result = subprocess.run(
                [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            with self.subTest("terms and occurrence counts"):
                self.assertEqual(result.returncode, 1)
                self.assertEqual(result.stdout, "")
                self.assertEqual(result.stderr.strip().splitlines(), ["P_IP count=2", "P_TERM count=1"])

            self.assertEqual(git("reset", "-q").returncode, 0)
            self.assertEqual(git("config", "user.email", "fixture-author@tv.example").returncode, 0)
            (root / "clean.txt").write_text("clean content\n", encoding="utf-8")
            self.assertEqual(git("add", "clean.txt").returncode, 0)
            identity = subprocess.run(
                [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            with self.subTest("commit ident"):
                self.assertEqual(identity.returncode, 1)
                self.assertEqual(identity.stderr.strip(), "P_IDENT count=1")

            enrollment.write_text(json.dumps({"private_terms": [], "public_ident_names": []}), encoding="utf-8")
            self.assertEqual(git("config", "user.email", "123+fixture@users.noreply.github.com").returncode, 0)
            bootstrap = subprocess.run(
                [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            with self.subTest("empty bootstrap enrollment"):
                self.assertEqual(bootstrap.returncode, 0)
                self.assertEqual(bootstrap.stderr, "")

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
