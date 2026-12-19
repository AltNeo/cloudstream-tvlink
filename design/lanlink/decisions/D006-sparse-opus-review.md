# D006 · Sparse Opus review gates

Owner decision: Opus reviews are sparse. Use Opus only at these gates:

1. Security-critical code (Noise/crypto, pairing handshake, key storage, auth/trust decisions): red commit and final diff.
2. Any `ARCHITECTURE.md` or decision change.
3. End-of-stage final diff: one review over the whole stage.
4. A 3-strike escalation or a suspected test-weakening/hardcoding case.

All other work (transport plumbing, discovery, UI, stores, docs) uses Gatekeeper/QC review only, with no Opus dispatch. The per-task pipeline in `AGENTS.md` §4 applies these gates.

Recorded locally on the Stage 1 line during the owner-approved Gatekeeper/QC stand-in for Sol.
