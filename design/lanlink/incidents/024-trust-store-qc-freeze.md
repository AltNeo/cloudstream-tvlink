# 024 · Trust-store QC freeze

Status: closed after the owner selected D008 and reset the strike count; the trust-store Opus gate remains pending.

1. The worker introduced an unqualified handwritten identity primitive; QC rejected it and opened incident 021.
2. An accepted Unicode peer name failed to reload; QC reproduced it and opened incident 023.
3. The revised atomic-write fallback deletes the existing target after a failed rename, then can fail the second rename. Previously durable state can be lost, so the required atomic replacement is not guaranteed.

Suspected cause: the implementation was developed against a narrow initial red suite without fault-injection coverage for filesystem failures. The owner discarded that diff and chose D008. `failed_replacement_preserves_previous_trust` and `legacy_backup_is_recovered_on_relaunch` passed on `4966be41`.
