# 018 · Incomplete handshake exception type

Review found that two incomplete-handshake operations report an inconsistent exception type. D007 requires `NoiseException` for both.

The dedicated hash and split regressions, existing transport checks and full JVM suite passed on green `271ff12f`. Dependent app tests passed with the registered trust-store reds excluded.

Status: closed.
