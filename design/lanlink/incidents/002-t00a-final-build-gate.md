# 002 · T00a final Android build gate frozen

Gate: `./gradlew assemblePrereleaseDebug lint check` for T00a candidate `145e5b8a`.

1. The isolated worktree did not have an Android SDK configured.
2. With the installed SDK selected, upstream `:app:generateGitHash` failed because it expects a Git directory and a linked worktree uses a Git pointer file.
3. A disposable full clone resolved the Git hash failure. The build then failed in `:library:checkKotlinAbi` because the generated JVM ABI includes `addFirst`, `addLast`, `removeFirst`, and `removeLast`.

Suspected cause of the last failure: the available JDK 21 adds sequenced collection methods. The required JDK 17 run is unverified. The candidate has zero upstream hook changes. Freeze T00a under the three-strike rule and escalate. The incident stays open pending verification and an executable guard.
