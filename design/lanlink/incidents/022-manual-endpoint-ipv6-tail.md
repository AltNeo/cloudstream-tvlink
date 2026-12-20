# 022 · Invalid embedded IPv4 position

QC found that the manual address parser accepted an embedded IPv4 address before a trailing IPv6 compression marker. The address is syntactically invalid. Guarded by `manual_endpoint_rejects_ambiguous_input`; verify the corrected parser before closing.

The corrected parser passed `manual_endpoint_rejects_ambiguous_input` and the JVM suite at `aced97fc`.

Status: closed.
