# 027 · Trust writes exceeded reload limits

The AtomicFile implementation accepted peer data that its own reload parser rejects, risking loss of previously saved trust. Guarded by `oversized_peer_fields_are_rejected_without_losing_trust`.

The regression and full app suite passed on `4966be41`.

Status: closed; the trust-store Opus gate remains pending.
