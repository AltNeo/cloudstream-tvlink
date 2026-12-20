# 027 · Trust writes exceeded reload limits

The AtomicFile implementation accepted peer data that its own reload parser rejects, risking loss of previously saved trust. Guarded by `oversized_peer_fields_are_rejected_without_losing_trust`.

Status: open until verified green.
