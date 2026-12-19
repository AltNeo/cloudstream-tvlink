# Independent Noise vectors

These fixtures are pinned outside the product implementation. Cacophony source is [revision `8ee9d41e34a1a596cfa3ab12aa4069ff87dc1247`](https://github.com/centromere/cacophony/tree/8ee9d41e34a1a596cfa3ab12aa4069ff87dc1247), Unlicense (`LICENSE`), corpus `vectors/cacophony.txt`, SHA-256 `3bde7c09a6f349ee11c825c50fcc02649f8f02a47c857a459206b357f9386cae`. The extracted `Noise_XXpsk3_25519_ChaChaPoly_SHA256` and `Noise_IK_25519_ChaChaPoly_SHA256` records are retained verbatim.

Snow source is [revision `043f45f2c68194f9ff03b7bf940e60c3b7df44c1`](https://github.com/mcginty/snow/tree/043f45f2c68194f9ff03b7bf940e60c3b7df44c1), dual MIT/Apache-2.0 (`LICENSE-MIT`, `LICENSE-APACHE`). `tests/vectors/snow.txt` has SHA-256 `69da433305fd045f6c9f01b656662a389d022688986fd39fbe7af009cd402fd3`; `snow-extended.txt` has SHA-256 `c14e284c79c07023e6ddb79c2cf4f73598278de982c0e97689dc2bd86abe4334`. The published IK record is retained verbatim.

## Reproduction

Use Rust 1.87.0 and the pinned Snow checkout. Apply `snow-cacophony-transcript.patch.b64` with `base64 -d snow-cacophony-transcript.patch.b64 | git apply -`, then run `cargo test --locked --features vector-tests test_vectors_cacophony`. The patch makes Snow compare both peer transcript hashes and each Cacophony `handshake_hash`; Snow's existing harness compares handshake and transport ciphertexts byte for byte. This check passed before generating the deterministic Snow fixture.

Next copy `generate-snow-vectors.rs` to the pinned Snow checkout's `examples/t01_vectors.rs` and run `SNOW_VECTOR_PATH=tests/vectors/snow.txt cargo run --locked --example t01_vectors`. The committed generated Snow records match that output. The XXpsk3 inputs are generated at runtime from 32-byte incrementing sequences seeded with `0x10`, `0x20`, `0x30`, `0x40`, and `0xa0` for initiator static, initiator ephemeral, responder static, responder ephemeral, and PSK. Both peers use the non-empty `T01 synthetic pairing prologue`; each handshake and transport direction carries a non-empty payload. PSK is applied at position 3.

The combined extracted fixture `noise-independent-vectors.json` has SHA-256 `f6f3131e549689313886da50322b7ec3930423575b02ea9f6844efe6540c34dd`. It includes both published Cacophony records and XXpsk3 replay, deterministic Snow XXpsk3 output, and Snow's published plus replayed IK record. JVM tests check the published handshake messages, transcript hashes, and initial transport messages in both directions against independent bytes.
