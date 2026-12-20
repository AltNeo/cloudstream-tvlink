# D007 · Handshake construction amendments

The orchestrator approved two narrow amendments to the frozen handshake source in D005 after the Stage 1 review. No other handshake behavior is changed by this decision.

- Validate constructor inputs before taking owned copies, or clear all owned handshake key material if construction fails after copying.
- Report an incomplete handshake from `handshakeHash` and `toTransport` as `NoiseException`.

Add executable regression evidence before implementation. The existing interoperability and runtime qualification requirements remain in force.

The requested follow-up also permits a documentation-only note that handshake and transport instances are single-thread owned; it does not authorize further handshake behavior changes.
