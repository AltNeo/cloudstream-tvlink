# 038 · Pairing URI limits and host resolution

Opus found that pairing URI parsing had no input bound and used a potentially resolving host API. Guarded by `pairing_uri_enforces_length_and_ttl_before_decoding` and `pairing_uri_canonicalizes_ipv6_without_dns`; the same batch covers related URI validation and secret cleanup.

Status: open pending green QC and Opus re-gate.
