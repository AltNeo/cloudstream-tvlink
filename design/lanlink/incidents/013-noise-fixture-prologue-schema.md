# 013 · Noise fixture prologue key mismatch in red test

During green P0.2a.3b the red test `noise_xxpsk3_vector` read `prologue_initiator`/`prologue_responder` from the Cacophony published fixture, but that record uses `init_prologue`/`resp_prologue`. The Snow-generated record uses the `prologue_*` names. The test failed with a missing-key exception before reaching the stub.

Red `796b263c` fixed the test to select keys by fixture type and kept both independent records. Guarded by `noise_xxpsk3_vector`, which now parses both records under the pinned fixture SHA-256. Verified green at `f5443790` and final engine head `1fee45a6`.

Status: closed.
