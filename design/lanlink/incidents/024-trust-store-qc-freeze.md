# 024 · Trust-store QC freeze

Status: frozen after three failed trust-store QC attempts; owner escalation required.

1. The worker introduced an unqualified handwritten identity primitive; QC rejected it and opened incident 021.
2. An accepted Unicode peer name failed to reload; QC reproduced it and opened incident 023.
3. The revised atomic-write fallback deletes the existing target after a failed rename, then can fail the second rename. Previously durable state can be lost, so the required atomic replacement is not guaranteed.

Suspected cause: the implementation was developed against a narrow initial red suite without fault-injection coverage for filesystem failures. The trust-store diff remains uncommitted and frozen. Before resuming, the owner must decide the remediation; add and verify a behavioral regression or executable guard for the failed replacement path.
