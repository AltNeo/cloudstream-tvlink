# TV Link invariants

Record one line per invariant with the executable guard that enforces it.

- The Android gate runs its Gradle child in UTC. Guarded by `test_android_gate_uses_utc_for_gradle`.
- Inbound transport stops socket reads at capacity and wakes blocked operations on shutdown. Guarded by `transport_queue_backpressure_and_close` and `transport_cancel_wakes_waiters`.
- Transport deadlines expire inclusively and prior callbacks cannot close a renewed session. Guarded by `transport_keepalive_and_deadlines` and `transport_idle_expires_with_full_queue`.
