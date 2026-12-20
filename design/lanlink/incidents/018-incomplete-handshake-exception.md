# 018 · Incomplete handshake exception type

Review found that two incomplete-handshake operations report an inconsistent exception type. D007 requires `NoiseException` for both.

Status: open; regression guard and green verification pending.
