# 017 · Transformer host JDK selection

Review found that the artifact transformer uses the Gradle runtime JDK without enforcing D005's JDK 17 requirement. Select a JDK 17 launcher or fail fast when the host feature version differs.

Status: open; regression guard and green verification pending.
