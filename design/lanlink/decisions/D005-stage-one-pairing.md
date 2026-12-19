# D005 · Carry forward Stage 1 pairing decisions

Record the prior TV Link committee decisions from `2fced51c539495c230369bbc8bdf2df399d38c36`, `cb1507f583f97e3b4562de4538a492aefd8dd948` and `16dfefdb51fdce180500d29de3d63fcd51e76197` on the Stage 1 line. D002 retains its bootstrap registry meaning here.

## Pairing engine

Use the qualified Kotlin Noise engine and pinned private Bouncy Castle lightweight closure under `lanlink/**`. The prior committee qualified the engine at `6588ddb9c4a737ba3d2fe3d2b62bb37fb824d2a3` against independent Cacophony and Snow interoperability fixtures. Scope remains the two exact patterns in Architecture §§4.3 and 4.5. Preserve the corresponding source notices, isolated artifact input and output pins, class inventory, and fixture provenance. The stage line will rerun known vectors, key pinning and scope checks. Apply the earlier API 23 and integrated DEX parity rules before H2. Preserve the 1 MiB unminified APK and 3 MB idle heap return-to-committee thresholds.

Carry reviewed code in bounded red/green slices. Sol owns the behavioral fixtures and exact-head verification. DeepSeek ports the reviewed implementation and Opus reviews each delta. Prior verification applies to byte-identical inputs and artifacts. Reverify the build and behavior at the new heads.

## Reproducible runtime delivery

- Maven Central input is `org.bouncycastle:bcprov-jdk18on:1.87`, SHA-256 `12d2d3dd82a9ec15e92ec7c7943ee64f6097c6dc12c07e984f1693b77565b9aa`. Resolve it only for isolated tool input and keep the raw JAR off runtime classpaths.
- Import `lanlink/tools/MinimizeBc.java` byte for byte from the qualified commit. Git blob `b967ad09a2b521556d405932b34f46d6eeeac48e`, SHA-256 `fe7a9c959ce8030a73b1238a61b0d3da917d033599817bf1585d25c01adb9bb1`. The output pin is `aaeadfe345755f01a584a4e750c093d8163da1b4a5b7b182de79f7c2ead1faec`. Require all 362 manifest classes and the redistributed notice. Run the transformer on host JDK 17.
- Qualified source blobs are `3ed2a491a80c54c0810eb6375c9f30ad73d7e639` for `NoiseEngineFactory.kt` and `4bf103255f22efb4608c9320e7d21bf65c30d217` for `NoiseHandshake.kt`. Finish the standalone import at those exact blobs before app runtime integration.
- `generateRawX25519Artifact` produces the output and the separate consumer-side verifier checks it. Offline nested Gradle wiring tests require the dependencies to be cached. They run in `:lanlink:check`.
- Before H2, compare standalone API 23 DEX and scratch integrated prerelease debug and release builds against the canonical upstream baseline. Require zero original Bouncy Castle symbols in the standalone probe, zero original definitions or added references in the integrated comparison, and exact private manifest coverage with compiler-attributed synthetics. Match the app's AGP, D8, desugaring artifact and flags. R8 is supplementary. Run interoperable vectors on Android API 23 and host JVM 11. Repeat the evidence for the integrated candidate.

`NoiseArtifactTest` is a Sol-authored derivative of the qualified branch's `NoiseBcPackagingTest.kt`. The first slice covers the exact output pin, manifest and notice, original class exclusions, and rejection of tampered input and output. The wiring slice owns stale-jar runtime exclusion from `05e72ab4`, lazy resolution and configuration-cache coverage, and descriptor closure tests.

## QR entry

The approved minimum flow displays the QR on TV and uses the shared URI parser for phone entry and emulator injection. The phone exposes pasted URI entry for devices without a camera scanner. C1 in `cb1507f5` defers scanner and physical-camera acceptance. Record any camera acceptance evidence locally. Any new scanner dependency or exported intent filter still requires the matching hook decision.

## Foreground receiver

The app tracks started MainActivity and TV Link Settings instances. The receiver starts synchronously from an eligible activity start and stops with the last eligible foreground instance. Apply C3-Rfinal in Architecture §11 at `cb1507f5`. Only eligible MainActivity and TV Link Settings may start or retain the receiver. Account selection or lock fences receiver authorization and invalidates the outstanding QR token immediately. A fresh eligible start issues a fresh token. Persisted trust, grants and bindings survive the fence. The fork-owned Settings activity uses the same attach path and account authorization on cold restore. Require authorization before QR issue, peer admission, forget or grant operations. Keep the Settings activity non-exported and preserve the Architecture §2 hook inventory.
