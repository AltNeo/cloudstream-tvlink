#!/usr/bin/env python3
"""Run the Android check gate with its build prerequisites."""
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys


GRADLE_TASKS = ("assemblePrereleaseDebug", "lint", "check")


def sdk_directory(repo: Path) -> Path | None:
    properties = repo / "local.properties"
    if properties.is_file():
        for line in properties.read_text(encoding="utf-8").splitlines():
            key, _, value = line.partition("=")
            if key.strip() == "sdk.dir":
                path = Path(value.strip())
                return repo / path
    configured = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    return Path(configured) if configured else None


def checked_java_home() -> Path | None:
    configured = os.environ.get("JAVA_HOME")
    java = str(Path(configured) / "bin/java") if configured else shutil.which("java")
    if not java:
        return None
    version = subprocess.run(
        [java, "-version"], capture_output=True, text=True,
        errors="replace", timeout=10, check=False,
    )
    match = re.search(r'(?m)^(?:openjdk|java) version "([0-9]+)(?:[."+-])',
                      version.stdout + "\n" + version.stderr)
    if version.returncode or not match or match.group(1) != "17":
        return None
    return Path(configured).resolve() if configured else Path(java).resolve().parent.parent


def fail(message: str) -> int:
    print(message, file=sys.stderr)
    return 2


def main() -> int:
    repo = Path(__file__).resolve().parents[2]
    try:
        java_home = checked_java_home()
    except (OSError, subprocess.TimeoutExpired):
        java_home = None
    if java_home is None:
        return fail("Android gate requires JDK 17.")
    try:
        sdk = sdk_directory(repo)
        sdk_ready = sdk is not None and any(
            platform.is_file() for platform in (sdk / "platforms").glob("*/android.jar")
        )
    except (OSError, UnicodeError):
        sdk_ready = False
    if not sdk_ready:
        return fail("Android gate could not resolve the Android SDK.")
    if not (repo / ".git").is_dir():
        return fail("Android gate requires a full clone with a Git directory.")
    env = dict(os.environ, JAVA_HOME=str(java_home), ANDROID_HOME=str(sdk.resolve()))
    env["PATH"] = str(java_home / "bin") + os.pathsep + env.get("PATH", "")
    env["TZ"] = "UTC"
    try:
        return subprocess.run(["./gradlew", *GRADLE_TASKS], cwd=repo, env=env).returncode
    except OSError:
        return fail("Android gate could not start Gradle.")


if __name__ == "__main__":
    raise SystemExit(main())
