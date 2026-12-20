import tempfile
import unittest

from tools.guardrails.crypto_policy import scan_crypto_source
from tools.guardrails.tests import test_slice2


PRODUCT = "app/src/main/java/com/lagradost/cloudstream3/tvlink/Fixture.kt"
QUALIFIED = "lanlink/src/main/kotlin/com/lagradost/cloudstream3/lanlink/noise/NoiseHandshake.kt"


class CryptoPolicyTests(unittest.TestCase):
    def test_product_crypto_implementations_are_rejected(self):
        samples = (
            "class Curve25519 { }",
            "fun hkdfExpand() { }",
            "class HmacSha256 { }",
            "class ChaCha20 { }",
            "class AesBlockCipher { }",
            "private val fieldPrime = BigInteger.ONE.shiftLeft(255)",
            "scalar[0] = (scalar[0].toInt() and 248).toByte()",
        )
        for sample in samples:
            with self.subTest(sample=sample):
                self.assertTrue(scan_crypto_source(PRODUCT, sample))
                self.assertTrue(scan_crypto_source("lanlink/src/main/kotlin/example/Fixture.kt", sample))

    def test_only_exact_qualified_sources_are_exempt(self):
        sample = "class Curve25519 { }"
        self.assertFalse(scan_crypto_source(QUALIFIED, sample))
        self.assertFalse(scan_crypto_source(QUALIFIED.replace("NoiseHandshake.kt", "NoiseEngineFactory.kt"), sample))
        self.assertFalse(scan_crypto_source(QUALIFIED.replace("NoiseHandshake.kt", "QualifiedIdentityPublicKey.kt"), sample))
        self.assertTrue(scan_crypto_source(QUALIFIED.replace("NoiseHandshake.kt", "Other.kt"), sample))
        self.assertTrue(scan_crypto_source(PRODUCT.replace("tvlink/", "tvlink/latest/"), sample))
        self.assertFalse(scan_crypto_source("lanlink/src/test/kotlin/Fixture.kt", sample))

    def test_library_usage_and_comments_are_allowed(self):
        source = '''
            // class ChaCha20 is supplied by the qualified library
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val mac = Mac.getInstance("HmacSHA256")
            val digest = MessageDigest.getInstance("SHA-256")
        '''
        self.assertFalse(scan_crypto_source(PRODUCT, source))

    def test_staged_checker_rejects_new_unqualified_primitive(self):
        fixture = test_slice2.SliceTwoPrivacyTests()
        with tempfile.TemporaryDirectory() as temporary:
            root, env, git = fixture._new_fixture_repo(temporary)
            path = root / PRODUCT
            path.parent.mkdir(parents=True)
            path.write_text("class Curve25519 { }\n")
            git("add", PRODUCT)
            result = fixture._run_staged(root, env)
            self.assertNotEqual(0, result.returncode)
            self.assertIn("P_CRYPTO", result.stderr)


if __name__ == "__main__":
    unittest.main()
