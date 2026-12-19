import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest


class AndroidGateTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.repo = Path(temp.name) / "fixture"
        self.tool = self.repo / "tools/guardrails/android_gate.py"
        self.tool.parent.mkdir(parents=True)
        shutil.copy2(Path(__file__).resolve().parents[1] / self.tool.name, self.tool)
        (self.repo / ".git").mkdir()
        self.java = self.repo / "jdk/bin/java"
        self.java.parent.mkdir(parents=True)
        self.java_version(17)
        self.sdk = self.repo / "android-sdk"
        platform = self.sdk / "platforms/android-fixture"
        platform.mkdir(parents=True)
        (platform / "android.jar").touch()
        self.env = dict(os.environ, JAVA_HOME=str(self.java.parent.parent),
                        ANDROID_HOME=str(self.sdk))
        self.env.pop("ANDROID_SDK_ROOT", None)
        gradle = self.repo / "gradlew"
        gradle.write_text(
            '#!/bin/sh\nprintf "%s\\n" "$@" > invocation\nprintf "%s\\n" "$TZ" > zone\nexit 7\n',
            encoding="utf-8",
        )
        gradle.chmod(0o700)

    def java_version(self, major):
        self.java.write_text(
            f'''#!/bin/sh
printf '%s\\n' 'openjdk version "{major}.0.1"' >&2
''',
            encoding="utf-8",
        )
        self.java.chmod(0o700)

    def run_gate(self):
        return subprocess.run(
            [sys.executable, self.tool], env=self.env, cwd=self.repo.parent,
            capture_output=True, text=True, timeout=10,
        )

    def test_android_gate_preflight_runs_gradle(self):
        run = self.run_gate()
        self.assertEqual(run.returncode, 7, "TVLINK-RED:android_gate_preflight")
        self.assertEqual((self.repo / "invocation").read_text().splitlines(),
                         ["assemblePrereleaseDebug", "lint", "check"])

    def test_android_gate_preflight_accepts_local_sdk(self):
        self.env.pop("ANDROID_HOME")
        (self.repo / "local.properties").write_text(
            f"sdk.dir={self.sdk}\n", encoding="utf-8",
        )
        self.assertEqual(self.run_gate().returncode, 7, "TVLINK-RED:android_gate_preflight")

    def test_android_gate_preflight_refuses_wrong_java_missing_sdk_and_worktree(self):
        self.java_version(21)
        for reason in ("JDK 17", "Android SDK", "Git directory"):
            with self.subTest(reason=reason):
                run = self.run_gate()
                self.assertEqual(run.returncode, 2, "TVLINK-RED:android_gate_preflight")
                self.assertIn(reason, run.stderr)
                self.assertFalse((self.repo / "invocation").exists())
            if reason == "JDK 17":
                self.java_version(17)
                self.env.pop("ANDROID_HOME")
            if reason == "Android SDK":
                self.env["ANDROID_HOME"] = str(self.sdk)
                (self.repo / ".git").rmdir()
                (self.repo / ".git").write_text("gitdir: fixture\n", encoding="utf-8")



    def test_android_gate_uses_utc_for_gradle(self):
        self.env["TZ"] = "Asia/Kolkata"
        self.assertEqual(self.run_gate().returncode, 7)
        self.assertEqual((self.repo / "zone").read_text().strip(), "UTC",
                         "TVLINK-RED:android_gate_uses_utc_for_gradle")
