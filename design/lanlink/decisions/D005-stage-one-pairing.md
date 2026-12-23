# D005 · Carry forward Stage 1 pairing decisions

Pairing and engine choices carried into Phase 0.

## Pairing engine

Use the qualified Kotlin Noise engine and pinned private Bouncy Castle lightweight closure under `lanlink/**`. The engine is pinned at `6588ddb9c4a737ba3d2fe3d2b62bb37fb824d2a3`, verified against independent Cacophony and Snow interoperability fixtures. Scope remains the two patterns in Architecture §§4.3 and 4.5. Preserve the source notices, isolated artifact input and output pins, class inventory, and fixture provenance. Run known vectors and key pinning checks, and verify API 23 and integrated DEX parity before H2. Target a 1 MiB unminified APK and 3 MB idle heap.

## Reproducible runtime delivery

- Maven Central input is `org.bouncycastle:bcprov-jdk18on:1.87`, SHA-256 `12d2d3dd82a9ec15e92ec7c7943ee64f6097c6dc12c07e984f1693b77565b9aa`. Resolve it only for isolated tool input and keep the raw JAR off runtime classpaths.
- Import `lanlink/tools/MinimizeBc.java` byte for byte from the qualified commit. Git blob `b967ad09a2b521556d405932b34f46d6eeeac48e`, SHA-256 `fe7a9c959ce8030a73b1238a61b0d3da917d033599817bf1585d25c01adb9bb1`. The output pin is `aaeadfe345755f01a584a4e750c093d8163da1b4a5b7b182de79f7c2ead1faec`. Require all 362 manifest classes and the redistributed notice. Run the transformer on host JDK 17.
- Qualified source blobs are `3ed2a491a80c54c0810eb6375c9f30ad73d7e639` for `NoiseEngineFactory.kt` and `4bf103255f22efb4608c9320e7d21bf65c30d217` for `NoiseHandshake.kt`. Finish the standalone import at those exact blobs before app runtime integration.
- `generateRawX25519Artifact` produces the output and the separate consumer-side verifier checks it. Offline nested Gradle wiring tests require the dependencies to be cached. They run in `:lanlink:check`.
- Before H2, compare standalone API 23 DEX and scratch integrated prerelease debug and release builds against the canonical upstream baseline. Require zero original Bouncy Castle symbols in the standalone probe, zero original definitions or added references in the integrated comparison, and exact private manifest coverage with compiler-attributed synthetics. Match the app's AGP, D8, desugaring artifact and flags. R8 is supplementary. Run interoperable vectors on Android API 23 and host JVM 11. Repeat the evidence for the integrated candidate.

`NoiseArtifactTest` covers the exact output pin, manifest and notice, original class exclusions, and rejection of tampered input and output. Wiring tests cover stale-jar runtime exclusion from `05e72ab4`, lazy resolution, configuration-cache behavior, and descriptor closure.

## QR entry

The TV displays an opaque QR on a measured 1:1 box with a 4-module quiet zone, in a safe two-column layout with shaped focus ring and insets. This supersedes the earlier deferred-scanner decision.

- Primary phone scanner: Google code scanner, `com.google.android.gms:play-services-code-scanner:16.1.0`, run through Play services. It needs no camera permission and adds no exported intent filter. Its AAR manifest declares minSdk 21, and the app stays minSdk 23.
- Fallback: pasted URI entry, collapsed by default and expanded only by a manual action. It uses the same shared parser and validation as scanned input.
- Acceptable pairing evidence: the shared parser accepts both scanner and fallback input. Pairing values are decoded from TV screenshots. Emulator injection is not accepted as pairing evidence.
- Actual phone camera scan, scanner open and cancel, download module flow and API 23 scanner device are NOT TESTED. The emulator covers only the plain unavailable path.
- Size and minSdk evidence per build are recorded in T01.

## Foreground receiver

The app tracks started MainActivity and TV Link Settings instances. The receiver starts synchronously from an eligible activity start and stops with the last eligible foreground instance, per Architecture §11. Only eligible MainActivity and TV Link Settings may start or retain the receiver. Account selection or lock fences receiver authorization and invalidates the outstanding QR token immediately. A fresh eligible start issues a fresh token. Persisted trust, grants and bindings survive the fence. The Settings activity uses the same attach path and account authorization on cold restore. Require authorization before QR issue, peer admission, forget or grant operations. Keep the Settings activity non-exported and keep upstream edits within the H1–H6 paths.
