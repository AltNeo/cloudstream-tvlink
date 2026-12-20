import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest


class TransformerJdkTest(unittest.TestCase):
    def test_transformer_uses_jdk17_or_rejects_other_host(self):
        java = shutil.which("java")
        if not java:
            self.skipTest("A non-17 host JDK is required for this regression")
        settings = subprocess.run([java, "-XshowSettings:properties", "-version"], capture_output=True, text=True, check=True)
        version = re.search(r"java\.specification\.version\s*=\s*(\S+)", settings.stderr)
        home = re.search(r"java\.home\s*=\s*(.+)", settings.stderr)
        if not version or not home or version.group(1) == "17":
            self.skipTest("A non-17 host JDK is required for this regression")
        root = Path(__file__).resolve().parents[3]
        with tempfile.TemporaryDirectory() as tmp:
            init = Path(tmp) / "observe.gradle"
            init.write_text("""
gradle.projectsEvaluated {
  gradle.rootProject.project(':lanlink').tasks.named('generateRawX25519Artifact') {
    doFirst {
      def proc = [executable, '-version'].execute()
      def out = new StringBuffer()
      proc.consumeProcessErrorStream(out)
      proc.waitFor()
      if (proc.exitValue() != 0 || !(out.toString() =~ /version "17(?:[.\"])/)) {
        throw new GradleException('TVLINK_NON_17_TRANSFORMER')
      }
    }
  }
}
""")
            env = os.environ.copy()
            env["JAVA_HOME"] = home.group(1).strip()
            result = subprocess.run(
                [str(root / "gradlew"), "--offline", "--no-configuration-cache", "--rerun-tasks",
                 "-g", os.environ.get("TVLINK_GRADLE_HOME", str(Path(tmp) / "gradle")),
                 "-I", str(init), ":lanlink:generateRawX25519Artifact"],
                cwd=root, env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=180,
            )
            self.assertNotIn("TVLINK_NON_17_TRANSFORMER", result.stdout)
            if result.returncode:
                self.assertIn("JDK 17", result.stdout)


if __name__ == "__main__":
    unittest.main()
