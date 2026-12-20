# 023 · Saved Unicode peer names failed to reload

QC found that a peer name accepted on save can exceed the parser's byte limit after UTF-8 encoding, causing a later reload to discard trust. Guarded by `unicode_peer_name_survives_relaunch`.

The regression and full app suite passed on `4966be41`.

Status: closed; the trust-store Opus gate remains pending.
