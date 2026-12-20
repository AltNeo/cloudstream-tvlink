# 050 · Receiver lifecycle red followed a second unspecced red

Opus blocked the receiver red because it preceded its slice spec, used unregistered markers, left out required lifecycle cases, and did not distinguish callback evidence from real listener and connection acceptance.

T01 now specifies the callback gate, the separate real-socket and admission tests, and the per-action authorization slice. The revised red registers the real test IDs and exercises authorized and unauthorized starts, immediate background stop, repeated transitions, stale stops, and main-thread enforcement.

The guardrails hard check is specified under T00b red spec linkage. The local hook and trusted CI regression suite passed at `23f7168e`.

The second Opus attempt blocked on missing immediate fence evidence and missing proof that ineligible hosts cannot retain the receiver. The revised red checks both before worker dispatch.

All nine receiver callback regressions passed at `8a51aff1`. Actual socket acceptance still belongs to the separate P0.4c.2 device and host integration slice.

Status: closed.
