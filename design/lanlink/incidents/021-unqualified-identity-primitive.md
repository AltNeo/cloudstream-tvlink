# 021 · Unqualified identity primitive in worker diff

The trust-store worker introduced a handwritten X25519 implementation despite D005 and the task instruction requiring the qualified engine. QC rejected the uncommitted diff and the worker removed that implementation.

The protected identity interface, known-vector test and app delegation check passed. The staged checker additionally rejects common handwritten crypto patterns outside the qualified paths; `test_crypto_policy.py` passed on `215f7495`. This pattern guard cannot detect every possible implementation and does not replace review.

Status: closed.
