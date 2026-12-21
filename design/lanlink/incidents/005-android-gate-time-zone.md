# 005 · Android build gate inherits host time zone

The JDK 17 rerun reached upstream `EpisodeDateTest`. The suite failed under the host default time zone and the same candidate passed with UTC.

The gate will set UTC for its Gradle child process. A Sol-authored host test supplies a non-UTC caller setting and checks the process environment observed by Gradle.

Status: closed. The guard failed on `bbef5529` and passed on `d7f3ae24`. The exact green full-clone JDK 17 run passed all 186 Gradle tasks with a non-UTC caller, and the independent host suite passed 204 tests. Opus approved the green diff.
