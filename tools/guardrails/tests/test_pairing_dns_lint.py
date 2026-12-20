import unittest
import tempfile

from tools.guardrails.pairing_dns_lint import check_pairing_dns
from tools.guardrails.tests import test_slice2


class PairingDnsLintTests(unittest.TestCase):
    def test_forbids_resolver_calls_and_imports_in_codec_and_wrapper(self):
        codec = "lanlink/src/main/kotlin/com/lagradost/cloudstream3/lanlink/pairing/DefaultPairingUriCodec.kt"
        wrapper = "lanlink/src/main/kotlin/com/lagradost/cloudstream3/lanlink/discovery/AddressHelper.kt"
        for sample in (
            "import java.net.InetAddress\nval a = InetAddress.getByName(host)",
            "import java.net.InetAddress as Addr\nval a = Addr.getAllByName(host)",
            "val a = java.net.InetAddress.getByName(host)",
            "import java.net.InetAddress\nfun resolve(h: String) = InetAddress.getAllByName(h)",
            'val result = "${java.net.InetAddress.getByName(host)}"',
            'val result = """${java.net.InetAddress.getAllByName(host)}"""',
        ):
            for path in (codec, wrapper):
                with self.subTest(path=path, sample=sample):
                    self.assertTrue(check_pairing_dns({path: sample}))

    def test_allows_numeric_parser_and_comments(self):
        path = "lanlink/src/main/kotlin/com/lagradost/cloudstream3/lanlink/pairing/DefaultPairingUriCodec.kt"
        self.assertFalse(check_pairing_dns({path: '// InetAddress.getByName(host)\nval value = parseNumeric(host)'}))

    def test_staged_guard_scans_wrapper_sources(self):
        fixture = test_slice2.SliceTwoPrivacyTests()
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = fixture._new_fixture_repo(temporary)
            path = "lanlink/src/main/kotlin/example/AddressHelper.kt"
            target = root / path
            target.parent.mkdir(parents=True)
            target.write_text('val address = java.net.InetAddress.getAllByName(host)\n')
            git("add", path)
            result = fixture._run_staged(root, env)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("P_DNS", result.stderr)


if __name__ == "__main__":
    unittest.main()
