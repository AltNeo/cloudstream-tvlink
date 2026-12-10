import unittest


class SliceTwoPrivacyTests(unittest.TestCase):
    def scan(self, path, text):
        from tools.guardrails.privacy import scan_text

        return scan_text(path, text)

    def test_privacy_allowlisted_literals(self):
        allowed = " ".join((
            "192.0.2.4", "198.51.100.27", "203.0.113.9", "0.0.0.0",
            "127.0.0.1", "::", "::1", "2001:db8::4", "localhost",
            "fixture@tv.example", "report@example.com",
        ))
        result = self.scan("src/main/Example.kt", allowed)
        self.assertEqual(result.findings, ())
        self.assertEqual(result.waiver_count, 0)

    def test_privacy_test_pragma_audited(self):
        private_ip = ".".join(("192", "168", "42", "7"))
        plain = self.scan("src/test/kotlin/Fixture.kt", private_ip)
        self.assertEqual(plain.findings, ("P_IP",))
        annotated = self.scan(
            "src/test/kotlin/Fixture.kt",
            f"val sample = {private_ip} // tvlink-privacy-allow: P_IP isolated fixture",
        )
        self.assertEqual(annotated.findings, ())
        self.assertEqual(annotated.waiver_count, 1)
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

    def test_privacy_attribution_trailer_passes(self):
        text = (
            "Co-authored-by: Fixture Builder "
            "<987654+fixture@users.noreply.github.com>\n"
            "Contact: fixture@tv.example\n"
        )
        result = self.scan("design/lanlink/notes.md", text)
        self.assertEqual(result.findings, ())

    def test_privacy_split_address(self):
        split_ip = "10" + " . " + "23" + " . " + "4" + " . " + "8"
        result = self.scan("src/main/res/raw/sample.txt", f"endpoint: {split_ip}")
        self.assertEqual(result.findings, ("P_IP",))
        multiline_ip = "\n".join(("10", ".23", ".4", ".8"))
        self.assertEqual(
            self.scan("src/main/res/raw/sample.txt", multiline_ip).findings,
            ("P_IP",),
        )

    def test_privacy_home_path_anchored(self):
        home_path = "/" + "home" + "/fixture/.config/settings"
        absolute = self.scan("src/main/Example.kt", f"config={home_path}")
        self.assertEqual(absolute.findings, ("P_HOME",))
        embedded = self.scan("src/main/Example.kt", "bundle/home/fixture/.config/settings")
        self.assertEqual(embedded.findings, ())
        file_url = "file://" + home_path
        self.assertEqual(self.scan("src/main/Example.kt", file_url).findings, ("P_HOME",))


if __name__ == "__main__":
    unittest.main()
