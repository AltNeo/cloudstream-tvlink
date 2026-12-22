# D007 · Handshake construction amendments

Two narrow amendments to the handshake source in D005:

- Validate constructor inputs before taking owned copies, or clear all owned handshake key material if construction fails after copying.
- Report an incomplete handshake from `handshakeHash` and `toTransport` as `NoiseException`.

The existing interoperability and runtime qualification requirements remain in force. Handshake and transport instances are single-thread owned; this does not authorize further handshake behavior changes.
