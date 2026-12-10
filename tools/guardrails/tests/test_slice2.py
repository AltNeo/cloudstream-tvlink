import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[3]


class SliceTwoPrivacyTests(unittest.TestCase):
    def scan(self, path, text):
        from tools.guardrails.privacy import scan_text

        return scan_text(path, text)

    def test_privacy_allowlisted_literals(self):
        allowed = " ".join((
            "192.0.2.4", "198.51.100.27", "203.0.113.9", "0.0.0.0",
            "127.0.0.1", "::", "::1", "2001:db8::4", "localhost",
            ".".join(("192", "0", "2", "5")) + ":8765",
            ".".join(("127", "0", "0", "1")) + ":8080",
            "fixture@tv.example", "report@example.com",
        ))
        result = self.scan("src/main/Example.kt", allowed)
        self.assertEqual(result.findings, ())
        self.assertEqual(result.waiver_count, 0)

    def test_privacy_test_pragma_audited(self):
        private_ip = ".".join(("192", "168", "42", "7"))
        plain = self.scan("app/src/test/kotlin/Fixture.kt", private_ip)
        self.assertEqual(plain.findings, ("P_IP",))
        annotated = self.scan(
            "app/src/test/kotlin/Fixture.kt",
            f"val sample = {private_ip} // tvlink-privacy-allow: P_IP isolated fixture",
        )
        self.assertEqual(annotated.findings, ())
        self.assertEqual(annotated.waiver_count, 1)
        link_local = ":".join(("fe80", "", "1"))
        link_annotated = self.scan(
            "lanlink/src/jvmTest/kotlin/Fixture.kt",
            f"val sample = {link_local} // tvlink-privacy-allow: P_IP link local fixture",
        )
        self.assertEqual(link_annotated.findings, ())
        self.assertEqual(link_annotated.waiver_count, 1)
        outside_test = self.scan(
            "src/main/kotlin/Fixture.kt",
            f"val sample = {private_ip} // tvlink-privacy-allow: P_IP isolated fixture",
        )
        self.assertEqual(outside_test.findings, ("P_IP",))
        malformed = self.scan(
            "src/jvmTest/kotlin/Fixture.kt",
            f"val sample = {private_ip} // tvlink-privacy-allow: P_IP",
        )
        self.assertEqual(malformed.findings, ("P_IP",))

    def test_privacy_link_local_test_pragma_is_audited(self):
        link_local = ":".join(("fe80", "", "1"))
        result = self.scan(
            "lanlink/src/jvmTest/kotlin/Fixture.kt",
            f"val sample = {link_local} // tvlink-privacy-allow: P_IP link local fixture",
        )
        self.assertEqual(result.findings, ())
        self.assertEqual(result.waiver_count, 1)

    def test_privacy_padded_ipv4_is_detected(self):
        padded_ip = ".".join(("0010", "0000", "0000", "0001"))
        self.assertEqual(self.scan("src/main/Example.kt", padded_ip).findings, ("P_IP",))

    def test_privacy_attribution_trailer_passes(self):
        anthropic = "noreply" + "@" + "anthropic.com"
        text = (
            "Co-authored-by: Fixture Builder "
            "<987654+fixture@users.noreply.github.com>\n"
            "Contact: fixture@tv.example\n"
            f"Co-authored-by: Claude <{anthropic}>\n"
        )
        result = self.scan("design/lanlink/notes.md", text)
        self.assertEqual(result.findings, ())

    def test_privacy_split_address(self):
        split_ip = "10" + " . " + "23" + " . " + "4" + " . " + "8"
        result = self.scan("src/main/res/raw/sample.txt", f"endpoint: {split_ip}")
        self.assertEqual(result.findings, ("P_IP",))
        sentence_ip = ".".join(("10", "23", "4", "8"))
        self.assertEqual(
            self.scan("src/main/res/raw/sample.txt", f"reach it at {sentence_ip}.").findings,
            ("P_IP",),
        )
        padded_ip = ".".join(("0010", "0000", "0000", "0001"))
        self.assertEqual(self.scan("src/main/Example.kt", padded_ip).findings, ("P_IP",))
        multiline_ip = "\n".join(("10", ".23", ".4", ".8"))
        self.assertEqual(
            self.scan("src/main/res/raw/sample.txt", multiline_ip).findings,
            ("P_IP",),
        )

    def test_privacy_staged_checks_changed_blobs_only(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / "repo"
            home = Path(temporary) / "home"
            root.mkdir()
            home.mkdir()
            env = dict(
                os.environ,
                HOME=str(home),
                GIT_CONFIG_GLOBAL=os.devnull,
                GIT_CONFIG_SYSTEM=os.devnull,
                GIT_CONFIG_NOSYSTEM="1",
            )

            def git(*args):
                return subprocess.run(
                    ["git", *args], cwd=root, env=env, text=True,
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                )

            self.assertEqual(git("init", "-q", "-b", "master").returncode, 0)
            self.assertEqual(git("config", "user.name", "Fixture User").returncode, 0)
            self.assertEqual(git("config", "user.email", "fixture@tv.example").returncode, 0)
            self.assertEqual(git("config", "tvlink.bootstrap", "true").returncode, 0)
            private_ip = ".".join(("10", "8", "7", "6"))
            (root / "old.txt").write_text(f"old endpoint: {private_ip}\n")
            self.assertEqual(git("add", "old.txt").returncode, 0)
            self.assertEqual(git("commit", "-qm", "chore: fixture baseline").returncode, 0)
            (root / "new.txt").write_text("new staged content\n")
            self.assertEqual(git("add", "new.txt").returncode, 0)
            result = subprocess.run(
                [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            self.assertEqual(result.returncode, 0, result.stderr)

    def _new_fixture_repo(self, temporary):
        root = Path(temporary) / "repo"
        home = Path(temporary) / "home"
        root.mkdir()
        home.mkdir()
        env = dict(
            os.environ,
            HOME=str(home),
            GIT_CONFIG_GLOBAL=os.devnull,
            GIT_CONFIG_SYSTEM=os.devnull,
            GIT_CONFIG_NOSYSTEM="1",
        )

        def git(*args):
            result = subprocess.run(
                ["git", *args], cwd=root, env=env, text=True,
                stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            return result

        git("init", "-q", "-b", "master")
        git("config", "user.name", "Fixture User")
        git("config", "user.email", "fixture@tv.example")
        git("config", "tvlink.bootstrap", "true")
        return root, env, git

    def _run_staged(self, root, env):
        return subprocess.run(
            [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
            cwd=root, env=env, text=True, stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )

    def test_privacy_kotlin_class_references_are_not_addresses(self):
        result = self.scan(
            "app/src/main/Example.kt",
            "MainActivity" + "::" + "class\nType" + "::" + "class\nitems" + "::" + "iterator",
        )
        self.assertEqual(result.findings, ())

    def test_privacy_staged_private_address_is_redacted(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            private_ip = ".".join(("10", "1", "2", "3"))
            path = root / "src/main/Fixture.kt"
            path.parent.mkdir(parents=True)
            path.write_text(f"reach it at {private_ip}.\n")
            git("add", "src/main/Fixture.kt")
            result = subprocess.run(
                [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stderr.strip(), "P_IP count=1")
            self.assertNotIn(private_ip, result.stderr)

    def test_privacy_staged_email_and_home_are_redacted(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            email = "fixture" + "@" + "corp" + ".internal"
            home_path = "/" + "home" + "/fixture/.config/settings"
            (root / "contact.txt").write_text(f"contact: {email}\n")
            (root / "settings.txt").write_text(f"path: {home_path}\n")
            git("add", "contact.txt", "settings.txt")
            result = subprocess.run(
                [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stderr.strip(), "P_EMAIL count=1\nP_HOME count=1")
            self.assertNotIn(email, result.stderr)
            self.assertNotIn(home_path, result.stderr)

    def test_privacy_staged_scans_introduced_text_not_old_lines(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            personal_email = "fixture" + "@" + "corp" + ".internal"
            lines = [f"Contact: {personal_email}", "line two", "line three", "line four"]
            path = root / "Existing.kt"
            path.write_text("\n".join(lines) + "\n")
            git("add", "Existing.kt")
            git("commit", "-qm", "chore: fixture baseline")
            path.write_text("\n".join(lines + ["new benign line"]) + "\n")
            git("add", "Existing.kt")
            result = subprocess.run(
                [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            self.assertEqual(result.returncode, 0, result.stderr)

    def test_privacy_staged_scans_hunks_for_binary_marked_tracked_files(self):
        private_ip = ".".join(("10", "9", "8", "7"))
        scenarios = (
            ("nul", b"prefix\x00\nsafe line\n", None),
            ("attribute", b"prefix\nsafe line\n", b"*.txt binary\n"),
        )
        for name, baseline, attributes in scenarios:
            with self.subTest(name=name), tempfile.TemporaryDirectory() as temporary:
                root, env, git = self._new_fixture_repo(temporary)
                path = root / "tracked.txt"
                path.write_bytes(baseline)
                if attributes is not None:
                    (root / ".gitattributes").write_bytes(attributes)
                    git("add", ".gitattributes")
                git("add", "tracked.txt")
                git("commit", "-qm", "chore: fixture baseline")
                path.write_bytes(baseline + f"new endpoint: {private_ip}.\n".encode())
                git("add", "tracked.txt")
                result = subprocess.run(
                    [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                    cwd=root, env=env, text=True, stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                )
                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertEqual(result.stderr.strip(), "P_IP count=1")
                self.assertNotIn(private_ip, result.stderr)

    def test_privacy_staged_hunk_offsets_count_lf_only(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            private_ip = ".".join(("10", "9", "8", "6"))
            path = root / "tracked.txt"
            path.write_bytes(b"one\ftwo\fthree\ffour\nline two\nline three\n")
            git("add", "tracked.txt")
            git("commit", "-qm", "chore: fixture baseline")
            with path.open("ab") as staged:
                staged.write(f"new endpoint: {private_ip}.\n".encode())
            git("add", "tracked.txt")
            result = subprocess.run(
                [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            self.assertEqual(result.returncode, 1, result.stderr)
            self.assertEqual(result.stderr.strip(), "P_IP count=1")
            self.assertNotIn(private_ip, result.stderr)

    def test_privacy_forbidden_paths(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            path = root / ".env.local"
            path.write_text("fixture config\n")
            git("add", ".env.local")
            result = subprocess.run(
                [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stderr.strip(), "P_PATH count=1")
            self.assertNotIn(".env.local", result.stderr)

    def test_gitattributes_cannot_hide_content(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            path = root / "tracked.txt"
            path.write_text("safe baseline\n")
            git("add", "tracked.txt")
            git("commit", "-qm", "chore: fixture baseline")
            private_ip = ".".join(("10", "9", "8", "5"))
            path.write_text(f"safe baseline\nnew endpoint: {private_ip}.\n")
            attributes = root / ".gitattributes"
            attributes.write_text("tracked.txt -diff\n")
            git("add", "tracked.txt", ".gitattributes")
            result = subprocess.run(
                [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stderr.strip(), "P_IP count=1\nP_PATH count=1")
            self.assertNotIn(private_ip, result.stderr)

    def test_privacy_rejects_symlinks(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            (root / "alias.txt").symlink_to("tracked.txt")
            git("add", "alias.txt")
            result = subprocess.run(
                [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stderr.strip(), "P_PATH count=1")

    def test_privacy_rejects_gitlinks(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            git("commit", "--allow-empty", "-qm", "chore: fixture baseline")
            head = git("rev-parse", "HEAD").stdout.strip()
            git("update-index", "--add", "--cacheinfo", f"160000,{head},submodule")
            result = subprocess.run(
                [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stderr.strip(), "P_PATH count=1")

    def test_privacy_raw_line_counts_ignore_nuls_and_attributes(self):
        from tools.guardrails.privacy import raw_line_delta

        before = b"prefix\x00\nsafe line\nremoved line\n"
        after = b"prefix\x00\nsafe line\nadded line\n"
        self.assertEqual(raw_line_delta(before, after), (1, 1))
        self.assertEqual(raw_line_delta(after, before), (1, 1))

    def test_privacy_plain_removal_of_forbidden_path_passes(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            path = root / ".env.local"
            path.write_text("fixture config\n")
            git("add", ".env.local")
            git("commit", "-qm", "chore: fixture baseline")
            git("rm", ".env.local")
            result = subprocess.run(
                [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            self.assertEqual(result.returncode, 0, result.stderr)

    def test_privacy_forbidden_paths_cover_required_names(self):
        from tools.guardrails.privacy import scan_path

        forbidden = (
            "credentials-prod.json", "keystore.properties", "signing.properties",
            ".netrc", "fixture.log", "fixture.pem", "fixture.key", "fixture.p8",
            "fixture.jar", "fixture.aar", ".gitmodules", "id_ed25519",
        )
        for path in forbidden:
            with self.subTest(path=path):
                self.assertEqual(scan_path(path, True), ("P_PATH",))
        self.assertEqual(scan_path("id_generator.kt", True), ())
        self.assertEqual(scan_path("ScreenshotHelper.kt", True), ())

    def test_privacy_scans_changed_path_values(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            private_ip = ".".join(("10", "18", "5", "7"))
            name = f"endpoint-{private_ip}.md"
            (root / name).write_text("benign content\n")
            git("add", name)
            result = subprocess.run(
                [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stderr.strip(), "P_IP count=1")
            self.assertNotIn(private_ip, result.stderr)

    def test_privacy_rejects_opaque_binary_blobs(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            png_header = bytes((137, 80, 78, 71, 13, 10, 26, 10))
            (root / "picture.bin").write_bytes(png_header + bytes((0, 1, 2, 3)))
            git("add", "picture.bin")
            result = subprocess.run(
                [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stderr.strip(), "P_PATH count=1")

    def test_privacy_disguised_signatures(self):
        secret = "A9z_" * 7
        private_key = "-----BEGIN " + "OPENSSH PRIVATE KEY" + "-----\n"
        private_key += "QWxhZGRpbjpPcGVuU2VzYW1l" * 2
        private_key += "\n-----END " + "OPENSSH PRIVATE KEY" + "-----"
        label = "pass" + "word"
        pairing_url = "tv" + "link" + "://pair?psk=" + secret
        logcat = (
            "--------- beginning of main\n"
            "12-10 10:10:10.123 123 456 I Fixture: message\n"
        )
        host = "fixture-node-7.tv.example"
        junit = (
            '<testsuite><properties><property name="hostname" '
            f'value="{host}"/></properties></testsuite>'
        )
        samples = (
            (private_key, ("P_SECRET",)),
            (bytes((254, 237, 254, 237)), ("P_SECRET",)),
            (f"{label}={secret}", ("P_SECRET",)),
            (pairing_url, ("P_SECRET",)),
            (logcat, ("P_DEVICE_LOG",)),
            (junit, ("P_DEVICE_LOG",)),
        )
        for sample, expected in samples:
            with self.subTest(expected=expected):
                self.assertEqual(self.scan("disguised.txt", sample).findings, expected)
        self.assertEqual(self.scan("plain.txt", f"{label}=<redacted>").findings, ())
        self.assertEqual(self.scan("plain.txt", f"{label}=").findings, ())

    def test_privacy_legacy_r2_review_passes(self):
        review = ROOT / "design/lanlink/reviews/t00-opus-r2.md"
        findings = self.scan("reviews/t00-opus-r2.md", review.read_bytes()).findings
        self.assertNotIn("P_SECRET", findings)
        self.assertNotIn("P_DEVICE_LOG", findings)

    def test_privacy_bmp_signature_requires_header(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            (root / "note.bin").write_bytes(b"BM means baseline metrics here\n")
            git("add", "note.bin")
            result = subprocess.run(
                [sys.executable, str(ROOT / "tools/guardrails/check.py"), "staged"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
            )
            self.assertEqual(result.returncode, 0, result.stderr)

    def test_privacy_legacy_review_blobs_from_pinned_commit_pass(self):
        legacy = "cbc7145bc9c99f11353058670aa4f474961c5bde"
        paths = (
            "design/lanlink/reviews/t00-opus-r2.md",
            "design/lanlink/reviews/t00-opus.md",
            "design/lanlink/decisions/D001-budget-and-t00-split.md",
        )
        env = dict(os.environ, GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_SYSTEM=os.devnull, GIT_CONFIG_NOSYSTEM="1")
        for key in list(env):
            if key in ("GIT_CONFIG_PARAMETERS", "GIT_CONFIG_COUNT") or key.startswith(("GIT_CONFIG_KEY_", "GIT_CONFIG_VALUE_")):
                env.pop(key)
        for path in paths:
            with self.subTest(path=path):
                result = subprocess.run(
                    ["git", "show", f"{legacy}:{path}"], cwd=ROOT, env=env,
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                )
                self.assertEqual(result.returncode, 0, result.stderr.decode("utf-8", "replace"))
                self.assertEqual(self.scan(path, result.stdout).findings, ())

    def test_privacy_legacy_history_replays_in_disposable_repo(self):
        legacy = "cbc7145bc9c99f11353058670aa4f474961c5bde"
        paths = (
            "design/lanlink/reviews/t00-opus-r2.md",
            "design/lanlink/reviews/t00-opus.md",
            "design/lanlink/decisions/D001-budget-and-t00-split.md",
        )
        with tempfile.TemporaryDirectory() as temporary:
            _, _, git = self._new_fixture_repo(temporary)
            git("fetch", "--quiet", str(ROOT), legacy)
            for path in paths:
                with self.subTest(path=path):
                    historical = git("show", f"{legacy}:{path}").stdout
                    self.assertEqual(self.scan(path, historical).findings, ())

    def test_privacy_actual_pairing_scheme_and_secret_shapes(self):
        token = "A9z_" * 7
        lower_hex = "a1b2c3d4" * 5
        samples = (
            "cs" + "tvlink://pair?h=fixture&p=1234&psk=" + token,
            "store" + "Password=" + token,
            "key" + "Password=" + token,
            "DB_" + "PASSWORD=" + token,
            "KEYSTORE_" + "PASSWORD=" + token,
            "my" + "ApiKey=" + token,
            '"password": "' + token + '"',
            "password: " + token,
            "token=" + lower_hex,
            "pwd=" + token,
            "private" + "_key=" + token,
            "auth=" + token,
            "Authorization: Bearer " + token,
        )
        for sample in samples:
            with self.subTest(sample=sample[:18]):
                self.assertEqual(self.scan("fixture.txt", sample).findings, ("P_SECRET",))

    def test_privacy_junit_suite_hostname_attribute(self):
        host = "fixture-node-8.tv.example"
        xml = f'<testsuite name="fixture" hostname="{host}"></testsuite>'
        self.assertEqual(self.scan("report.txt", xml).findings, ("P_DEVICE_LOG",))

    def test_privacy_private_key_variants_and_multiple_blocks(self):
        body = "QWxhZGRpbjpPcGVuU2VzYW1l" * 2
        begin = "-----BEGIN " + "PRIVATE KEY" + "-----"
        end = "-----END " + "PRIVATE KEY" + "-----"
        cases = (
            "Example only: " + begin + "\nnot key text\n" + begin + "\n" + body + "\n" + end,
            "-----BEGIN " + "ENCRYPTED PRIVATE KEY" + "-----\n" + body + "\n-----END " + "ENCRYPTED PRIVATE KEY" + "-----",
            "-----BEGIN " + "PGP PRIVATE KEY BLOCK" + "-----\nVersion: fixture\n\n" + body,
            "-----BEGIN " + "RSA PRIVATE KEY" + "-----\nProc-Type: 4,ENCRYPTED\nDEK-Info: AES-256-CBC,fixture\n" + body + "\n-----END " + "RSA PRIVATE KEY" + "-----",
            begin + "\n" + body,
        )
        for sample in cases:
            with self.subTest(sample=sample[:24]):
                self.assertEqual(self.scan("note.txt", sample).findings, ("P_SECRET",))

    def test_privacy_device_logs_without_section_header(self):
        log_lines = "\n".join(
            f"12-10 10:10:1{index}.123 123 456 I Fixture: message {index}"
            for index in range(3)
        )
        self.assertEqual(self.scan("notes.txt", log_lines).findings, ("P_DEVICE_LOG",))

    def test_privacy_scrubbed_rename(self):
        private_ip = ".".join(("10", "21", "22", "23"))
        content = "\n".join((f"endpoint: {private_ip}", *(f"stable line {n}" for n in range(12)))) + "\n"
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            source = root / "logs" / "source.txt"
            source.parent.mkdir()
            source.write_text(content)
            git("add", "logs/source.txt")
            git("commit", "-qm", "chore: fixture baseline")
            git("mv", "logs/source.txt", "safe.txt")
            destination = root / "safe.txt"
            destination.write_text(destination.read_text().replace(private_ip, "scrubbed"))
            git("add", "safe.txt")
            result = self._run_staged(root, env)
            self.assertEqual(result.returncode, 0, result.stderr)

    def test_privacy_clean_copy_similar_source(self):
        private_ip = ".".join(("10", "21", "22", "24"))
        content = "\n".join((f"endpoint: {private_ip}", *(f"stable line {n}" for n in range(12)))) + "\n"
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            source = root / "upstream-source.txt"
            source.write_text(content)
            git("add", source.name)
            git("commit", "-qm", "chore: fixture baseline")
            destination = root / "clean-copy.txt"
            destination.write_text(content.replace(private_ip, "scrubbed"))
            git("add", destination.name)
            result = self._run_staged(root, env)
            self.assertEqual(result.returncode, 0, result.stderr)

    def test_privacy_transfer_retained_destination_leak(self):
        private_ip = ".".join(("10", "21", "22", "25"))
        content = "\n".join((f"endpoint: {private_ip}", *(f"stable line {n}" for n in range(12)))) + "\n"
        for operation in ("rename", "copy"):
            with self.subTest(operation=operation), tempfile.TemporaryDirectory() as temporary:
                root, env, git = self._new_fixture_repo(temporary)
                source = root / "source.txt"
                source.write_text(content)
                git("add", source.name)
                git("commit", "-qm", "chore: fixture baseline")
                destination = root / f"{operation}.txt"
                if operation == "rename":
                    git("mv", source.name, destination.name)
                else:
                    destination.write_text(content)
                    git("add", destination.name)
                result = self._run_staged(root, env)
                self.assertEqual(result.returncode, 1)
                self.assertEqual(result.stderr.strip(), "P_IP count=1")
                self.assertNotIn(private_ip, result.stderr)

    def test_privacy_changed_surviving_source(self):
        private_ip = ".".join(("10", "21", "22", "26"))
        clean = "\n".join(("clean endpoint", *(f"stable line {n}" for n in range(12)))) + "\n"
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            source = root / "source.txt"
            source.write_text(clean)
            git("add", source.name)
            git("commit", "-qm", "chore: fixture baseline")
            copy = root / "copy.txt"
            copy.write_text(clean)
            git("add", copy.name)
            source.write_text(clean.replace("clean endpoint", f"endpoint: {private_ip}"))
            git("add", source.name)
            result = self._run_staged(root, env)
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stderr.strip(), "P_IP count=1")
            self.assertNotIn(private_ip, result.stderr)

    def test_privacy_gitlink_to_regular_leak(self):
        private_ip = ".".join(("10", "21", "22", "27"))
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            git("commit", "--allow-empty", "-qm", "chore: fixture baseline")
            head = git("rev-parse", "HEAD").stdout.strip()
            git("update-index", "--add", "--cacheinfo", f"160000,{head},module")
            git("commit", "-qm", "chore: fixture gitlink")
            module = root / "module"
            module.write_text(f"endpoint: {private_ip}\n")
            git("add", "module")
            result = self._run_staged(root, env)
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stderr.strip(), "P_IP count=1")
            self.assertNotIn(private_ip, result.stderr)

    def _fixture_with_gitlink(self, temporary, path="module"):
        root, env, git = self._new_fixture_repo(temporary)
        git("commit", "--allow-empty", "-qm", "chore: fixture baseline")
        head = git("rev-parse", "HEAD").stdout.strip()
        git("update-index", "--add", "--cacheinfo", f"160000,{head},{path}")
        git("commit", "-qm", "chore: fixture gitlink")
        return root, env, git

    def test_privacy_plain_removal_and_scrubbed_overwrite_controls(self):
        private_ip = ".".join(("10", "30", "31", "32"))
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            leaking = root / "logs" / "leak.txt"
            leaking.parent.mkdir()
            leaking.write_text(f"endpoint: {private_ip}\n")
            git("add", "logs/leak.txt")
            git("commit", "-qm", "chore: fixture baseline")
            git("rm", "logs/leak.txt")
            result = self._run_staged(root, env)
            self.assertEqual(result.returncode, 0, result.stderr)

        for scrub in (True, False):
            with self.subTest(scrub=scrub), tempfile.TemporaryDirectory() as temporary:
                root, env, git = self._new_fixture_repo(temporary)
                path = root / "tracked.txt"
                lines = [f"endpoint: {private_ip}"] + [f"stable line {n}" for n in range(12)]
                path.write_text("\n".join(lines) + "\n")
                git("add", path.name)
                git("commit", "-qm", "chore: fixture baseline")
                if scrub:
                    lines[0] = "endpoint removed"
                else:
                    lines[-1] = "edited distant line"
                path.write_text("\n".join(lines) + "\n")
                git("add", path.name)
                result = self._run_staged(root, env)
                self.assertEqual(result.returncode, 0, result.stderr)

    def test_privacy_symlink_to_regular_transition_controls(self):
        private_ip = ".".join(("10", "30", "31", "33"))
        for leaking in (True, False):
            with self.subTest(leaking=leaking), tempfile.TemporaryDirectory() as temporary:
                root, env, git = self._new_fixture_repo(temporary)
                (root / "target.txt").write_text("target\n")
                link = root / "tracked.txt"
                link.symlink_to("target.txt")
                git("add", "target.txt", "tracked.txt")
                git("commit", "-qm", "chore: fixture baseline")
                link.unlink()
                link.write_text(f"endpoint: {private_ip}\n" if leaking else "clean replacement\n")
                git("add", "tracked.txt")
                result = self._run_staged(root, env)
                if leaking:
                    self.assertEqual(result.returncode, 1)
                    self.assertEqual(result.stderr.strip(), "P_IP count=1")
                else:
                    self.assertEqual(result.returncode, 0, result.stderr)

    def test_privacy_clean_gitlink_to_regular_transition_passes(self):
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._fixture_with_gitlink(temporary)
            module = root / "module"
            module.write_text("clean replacement\n")
            git("add", "module")
            result = self._run_staged(root, env)
            self.assertEqual(result.returncode, 0, result.stderr)

    def test_privacy_transfer_path_and_waiver_controls(self):
        private_ip = ".".join(("10", "30", "31", "34"))
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            source = root / "source.txt"
            source.write_text("clean transfer\n")
            git("add", source.name)
            git("commit", "-qm", "chore: fixture baseline")
            (root / "logs").mkdir()
            git("mv", source.name, "logs/moved.txt")
            result = self._run_staged(root, env)
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stderr.strip(), "P_PATH count=1")

        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            name = f"destination-{private_ip}.txt"
            (root / name).write_text("clean content\n")
            git("add", name)
            result = self._run_staged(root, env)
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stderr.strip(), "P_IP count=1")

        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            source = root / "src" / "test" / "Fixture.kt"
            source.parent.mkdir(parents=True)
            source.write_text(
                f"val endpoint = {private_ip} // tvlink-privacy-allow: P_IP test fixture\n"
            )
            git("add", "src/test/Fixture.kt")
            git("commit", "-qm", "chore: fixture baseline")
            (root / "src" / "main").mkdir()
            git("mv", "src/test/Fixture.kt", "src/main/Fixture.kt")
            result = self._run_staged(root, env)
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stderr.strip(), "P_IP count=1")

    def test_privacy_executable_only_change_controls(self):
        secret = "A9z_" * 7
        for value in ("clean line", f"password={secret}"):
            with self.subTest(secret="password=" in value), tempfile.TemporaryDirectory() as temporary:
                root, env, git = self._new_fixture_repo(temporary)
                path = root / "script.txt"
                path.write_text(value + "\n")
                git("add", path.name)
                git("commit", "-qm", "chore: fixture baseline")
                path.chmod(0o755)
                git("add", path.name)
                result = self._run_staged(root, env)
                if "password=" in value:
                    self.assertEqual(result.returncode, 1)
                    self.assertEqual(result.stderr.strip(), "P_SECRET count=1")
                else:
                    self.assertEqual(result.returncode, 0, result.stderr)

    def test_privacy_hstyle_edit_keeps_full_signature_scan(self):
        secret = "A9z_" * 7
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = self._new_fixture_repo(temporary)
            path = root / "tracked.txt"
            path.write_text("password=" + secret + "\n" + "\n".join(f"line {n}" for n in range(12)) + "\n")
            git("add", path.name)
            git("commit", "-qm", "chore: fixture baseline")
            path.write_text(path.read_text().replace("line 11", "edited far line"))
            git("add", path.name)
            result = self._run_staged(root, env)
            self.assertEqual(result.returncode, 1)
            self.assertEqual(result.stderr.strip(), "P_SECRET count=1")

    def test_privacy_renamed_symlink_and_opaque_binary_fail(self):
        png = bytes((137, 80, 78, 71, 13, 10, 26, 10)) + bytes((0, 1, 2, 3))
        for kind in ("symlink", "binary"):
            with self.subTest(kind=kind), tempfile.TemporaryDirectory() as temporary:
                root, env, git = self._new_fixture_repo(temporary)
                if kind == "symlink":
                    (root / "target.txt").write_text("target\n")
                    (root / "source.txt").symlink_to("target.txt")
                    git("add", "target.txt", "source.txt")
                else:
                    (root / "source.bin").write_bytes(png)
                    git("add", "source.bin")
                git("commit", "-qm", "chore: fixture baseline")
                old_name = "source.txt" if kind == "symlink" else "source.bin"
                new_name = "moved.txt" if kind == "symlink" else "moved.bin"
                git("mv", old_name, new_name)
                result = self._run_staged(root, env)
                self.assertEqual(result.returncode, 1)
                self.assertIn("P_PATH count=", result.stderr)

    def test_privacy_home_path_anchored(self):
        home_path = "/" + "home" + "/fixture/.config/settings"
        absolute = self.scan("src/main/Example.kt", f"config={home_path}")
        self.assertEqual(absolute.findings, ("P_HOME",))
        embedded = self.scan("src/main/Example.kt", "bundle/home/fixture/.config/settings")
        self.assertEqual(embedded.findings, ())
        file_url = "file://" + home_path
        self.assertEqual(self.scan("src/main/Example.kt", file_url).findings, ("P_HOME",))
        escaped_windows = "C:" + "\\\\" + "Users" + "\\\\" + "fixture" + "\\\\" + "settings"
        self.assertEqual(self.scan("src/main/Example.kt", escaped_windows).findings, ("P_HOME",))


if __name__ == "__main__":
    unittest.main()
