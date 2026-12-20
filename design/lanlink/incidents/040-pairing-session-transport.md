# 040 · Pairing exchange omitted the session transport

The initial gatekeeper contract returned peer keys but discarded the live Noise transport, preventing the required authenticated acknowledgement. The corrected contract transfers the transport to the caller. Guarded by the acknowledgement round trip in `pairing_exchange_authenticates_both_peers`.

Status: open pending green verification and Opus gate.
