# 002 · T00a final Android build gate frozen

Gate: `./gradlew assemblePrereleaseDebug lint check` for T00a candidate `145e5b8a`.

1. The isolated worktree did not have an Android SDK configured.
2. With the installed SDK selected, upstream `:app:generateGitHash` failed because it expects a Git directory and a linked worktree uses a Git pointer file.
3. A disposable full clone resolved the Git hash failure. The build then failed in `:library:checkKotlinAbi` because the generated JVM ABI includes `addFirst`, `addLast`, `removeFirst`, and `removeLast`.

The owner reset the environment-gate strike counter and authorized Sol to author the wrapper for this incident. Temurin JDK 17 and a disposable full clone resolved the failures. The wrapper passed the full Gradle gate at `96064546` using UTC, and all 203 host tests passed independently.

Status: closed. The executable wrapper checks JDK 17, SDK resolution and a Git directory before starting Gradle. `test_android_gate.py` covers those checks.
