# 012 · Runtime wiring red seeded the stale artifact too late

Opus rejected wiring red `e5c8346c`. The test created the legacy JAR after Gradle had already resolved the test JVM's classpath. It also missed the main runtime configuration used by the app.

Red `cecc2907` pre-seeds the JAR in a scratch build directory, resolves both classpaths from a nested Gradle consumer, and reruns consumption with a tampered artifact and generation excluded. It fails on the old tree when the verified runtime artifact is absent. The closure and configuration-cache controls pass independently.

Status: closed. The consumer test and both controls passed in exact green `80b9593f`. The independent artifact digest and all 12 JUnit results matched. Opus approved the exact head.
