# 019 · Incomplete exception regression alignment

The gatekeeper changed the incomplete-handshake exception contract without updating all existing exact-type expectations. Two green-suite attempts failed in `noise_clears_owned_secrets`: first on XX expectations and then on the remaining IK expectation. Red commits `95da4096` and `e97c49e9` align those assertions with D007 while retaining the underlying behavior checks.

The complete JVM suite, including `noise_clears_owned_secrets` and the dedicated exception regressions, passed on green `271ff12f`.

Status: closed.
