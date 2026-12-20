# 048 · Pairing effect red only exercised rejection cases

Opus blocked the first pairing-effect red because it checked only failed reconnects and did not test acceptance one millisecond before the pairing URI expired. A handler could hardcode reconnect failure or reject a still-valid invitation and pass those assertions.

`DispatchTvLinkEffectTest` now checks both reconnect outcomes, both sides of the expiry boundary, cancellation and invite cleanup, dispatcher ownership, QR error mapping, and URI redaction.

Status: open until replayed on green.
