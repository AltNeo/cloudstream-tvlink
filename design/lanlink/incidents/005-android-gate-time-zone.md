# 005 · Android build gate inherits host time zone

The JDK 17 rerun reached upstream `EpisodeDateTest`. The suite failed under the host default time zone and the same candidate passed with UTC.

The gate will set UTC for its Gradle child process. A Sol-authored host test supplies a non-UTC caller setting and checks the process environment observed by Gradle.

Status: open pending the regression guard and exact-head rerun.
