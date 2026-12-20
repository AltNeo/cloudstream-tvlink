from pathlib import Path
import unittest


class QualifiedIdentityGuard(unittest.TestCase):
    def test_app_identity_delegates_to_qualified_engine(self):
        root = Path(__file__).resolve().parents[3]
        source = (root / "app/src/main/java/com/lagradost/cloudstream3/tvlink/TvLinkStateStore.kt").read_text()
        self.assertNotIn("java.math.BigInteger", source)
        self.assertNotIn("BigInteger(", source)
        self.assertIn("QualifiedIdentityPublicKey", source)


if __name__ == "__main__":
    unittest.main()
