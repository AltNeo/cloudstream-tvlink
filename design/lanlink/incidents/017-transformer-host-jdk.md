# 017 · Transformer host JDK selection

Review found that the artifact transformer uses the Gradle runtime JDK without enforcing D005's JDK 17 requirement. Select a JDK 17 launcher or fail fast when the host feature version differs.

The host regression reproduced the issue on a non-17 JDK and passed on green `9bf01ed6`. The JVM suite and dependent app tests passed on JDK 17, with the registered trust-store reds excluded.

Status: closed.
