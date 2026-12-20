# 021 · Unqualified identity primitive in worker diff

The trust-store worker introduced a handwritten X25519 implementation despite D005 and the task instruction requiring the qualified engine. QC rejected the uncommitted diff and the worker removed that implementation.

Guard: a protected identity-derivation interface and executable known-vector regression expose the qualified engine to the app. QC must also verify the implementation delegates to the qualified artifact. Status: open until the adapter and store pass those checks.
