# T01 · Phase 0 phone-to-TV pairing

Status: proposed

Scope: `lanlink/**`, `tools/flows/**`, `app/src/main/java/com/lagradost/cloudstream3/tvlink/**`, `app/src/test/java/com/lagradost/cloudstream3/tvlink/**`, `app/src/androidTest/java/com/lagradost/cloudstream3/tvlink/**`, `settings.gradle.kts`, `app/build.gradle.kts`, `app/src/main/java/com/lagradost/cloudstream3/MainActivity.kt`, `app/src/main/java/com/lagradost/cloudstream3/ui/settings/SettingsFragmentScreen.kt`, `app/src/main/AndroidManifest.xml`

Base local development on the verified T00a candidate `d7f3ae24`. The owner authorized local Stage 1 after the timeboxed privacy, hook budget, test-path lock and JDK 17 gate. Track tagged behavioral red/green evidence manually while automated replay is deferred. Use read-only test and interface paths and a scoped production-only pre-commit check for each green. Owner enrollment and protected-branch setup remain publication prerequisites. Update this spec through a separate docs change. Device mutation automation remains deferred and real reboot or network changes require authorization.

## User flow

Open **Settings → TV Link → Pair a phone** on the foreground TV. It advertises `_cstvlink._tcp` when enabled and discoverable and displays a single-use, five-minute QR. Re-issuing the QR cancels the outstanding QR. The phone uses the pairing URI to authenticate the TV and both sides store trust. Pairing has no additional TV approval prompt. The phone shows **Ready** after authentication and **Open CloudStream on TV** when the receiver is unavailable. Returning to the app reconnects to the pinned peer, cached endpoint first and NSD second. Manual IP supplies an endpoint for an already paired TV. Forget removes trust and closes its session. Keep the Settings UI Compose/MVI and focusable with a TV remote.

Architecture §13 puts Direct handoff and the TV profile gate in P1, and playback controls, the player port and phone media bar in P2. Phase 0 sends only pairing, session and readiness traffic. Keep PIN pairing in P6 and retain all Architecture §2 restrictions.

## P0.1 · Standalone JVM deliverable

Add one separate `include(":lanlink")` line in `settings.gradle.kts` (H1). Keep the existing include line intact. Use the existing Kotlin JVM and serialization plugin aliases and test dependencies in `lanlink/build.gradle.kts`. Keep Android, app wiring and Noise dependency resolution out of this slice. A minimal build and H1 can accompany the first compile-safe behavioral red as its test prerequisite. Verify `./gradlew :lanlink:test` and the affected suites. The test harness runs in-process or over loopback with synthetic payloads, an injected monotonic clock and bounded waits.

- **Frame codec.** Encode a four-byte unsigned big-endian length followed by opaque bytes. Accept payload lengths 1 through 262144 bytes inclusive, excluding the header. Expose the limit as `MAX_FRAME` in the Sol-owned contract. Use synchronous `FrameSource` and `FrameSink` interfaces with positive partial progress, and reject zero progress rather than spinning. Return null only at clean EOF before a header. Reject zero and larger lengths before allocation or body read and reject truncated header or payload. Clean EOF is valid between frames. Read and write complete frames despite partial socket reads, without interpreting the opaque payload.
- **Inbound queue.** Queue at most 64 frames, in FIFO order. Reserve capacity before the next header read. Verify that filling the queue consumes exactly 64 frames from a fake socket and that freeing one slot permits exactly one more read. Use distinct payloads. Local close is idempotent and wakes a receiver waiting for capacity, a consumer waiting for data, and a blocked socket read. Cancellation of the owning receive operation closes the transport and wakes these operations. Discard queued frames on close and expose a stable terminal result.
- **Keepalive and deadlines.** Enable TCP keepalive before the first handshake read. The handshake expires at five seconds from the start of connect or accept. The owner marks successful handshake completion, which starts the 45-second receive-idle interval. A complete incoming frame restarts that interval, including when it fills the queue. Partial frames, writes and TCP keepalive traffic leave the deadline unchanged. Idle time continues while the queue is full. Check the instant before and at each deadline with an injected monotonic clock. Exercise clean peer EOF and framing failures with a fake socket and distinguish their terminal results from local close, handshake timeout and idle timeout. Use bounded waits for blocked operations. P0.1 defines no application heartbeat message.
- **Deadline ownership.** Use an additive timed factory that takes a keepalive-capable frame source, a monotonic nanosecond clock and scheduler, and the connect/accept start timestamp. The Android owner injects elapsed realtime nanoseconds. Scheduler callbacks must be safe during a blocked read or full-queue wait. Local close and cancel retain the first terminal result when racing a deadline. A deadline expires inclusively, so a frame or handshake transition observed at the deadline does not advance it. Late or duplicate handshake completion is inert. A transport created after its handshake budget expires terminates immediately. Replacing or cancelling a timer invalidates a callback already queued. A keepalive setup failure closes the transport with a socket-error result. Fake clock tests advance due callbacks explicitly without real sleeps.
- **Terminal results.** Drain queued frames after peer EOF or a framing error. Local close, cancellation, and deadline expiry discard the queue when they establish the terminal result. Socket I/O failure has a distinct result. An unexpected receiver failure wakes waiters, discards queued frames and propagates the exception or error to the receiver owner. A second receiver invocation fails before accessing the source.
- **Wire types.** Model §5's versioned JSON envelope and typed `Hello` and `Bye` without Android or app classes. Round-trip known DTOs, ignore unknown message types under a supported major, and surface the version-mismatch result used to send `Bye(version)`. Reject malformed required fields. P0.2 binds this codec to authenticated Noise sessions. The `MAX_FRAME` frame ceiling does not override Noise's own per-message limit.
- **Pairing exchange.** Use the qualified XXpsk3 engine for the three handshake messages. The phone verifies the QR key ID before sending its final message. The TV redeems the outstanding offer only after the final message succeeds and before returning an authenticated peer. Each successful side transfers its live Noise transport to the session owner. The offer secret is never sent as a raw frame. A successful handshake alone must not mark the phone ready before a subsequent authenticated acknowledgement.
- Before processing the first message, the TV checks that the offered token is still current and unexpired without consuming it; final redemption remains authoritative. If final redemption fails, close the derived transport. An internal injectable handshake-to-transport function permits the cleanup regression to observe that transport. The phone transport remains provisional until authenticated acknowledgement; a PSK mismatch must not produce TV acceptance or trust.

## Ordered red/green pairs

Each row is one behavioral red followed by its green unless a row calls for bounded historical slices. After the deadline slice, prioritize pairing and saved TVs, discovery with manual address fallback, then the minimum phone and TV UI. Additional transport hardening moves to BACKLOG.md. Estimates are per commit in paths and added plus deleted lines. Stop and revise the slice if its estimate would be exceeded. Red cases must fail for the named behavior and green must pass the same assertions. Run affected suites and dependents per pair and `./gradlew assemblePrereleaseDebug lint check` on the final head.

| Slice and named evidence | Green scope | Estimate |
|---|---|---:|
| P0.1a · `frame_round_trip_partial_reads`, `frame_length_bound_before_body`, `frame_eof_and_truncation` | JVM module, H1, opaque framing | 6/220 |
| P0.1b.1 · `transport_queue_backpressure_and_close`, `transport_cancel_wakes_waiters` | Bounded queue and shutdown | 6/250 |
| P0.1b.2 · `transport_keepalive_and_deadlines`, `transport_idle_expires_with_full_queue` | Keepalive and monotonic deadlines | 6/250 |
| P0.1c · `wire_hello_bye_round_trip`, `wire_unknown_type_and_major_mismatch`, `wire_rejects_malformed_envelope` | Pure JVM wire DTOs and dispatch outcomes | 6/240 |
| P0.2a.1 · `noise_private_artifact_reproducible`, `noise_private_artifact_rejects_changed_input` | Import the exact approved standalone transformer through D005. The red suite resolves the pinned input solely for CLI tests. | 6/320 |
| P0.2a.2 · `noise_runtime_wiring_ignores_stale_legacy_jar`, `noise_build_reuses_configuration_cache`, `noise_closure_retains_descriptor_only_classes` | Artifact wiring and previously reviewed packaging guards | 7/300 |
| P0.2a.3a · `noise_factory_accepts_only_qualified_protocol_names`, `noise_constructor_checks_keys_before_handshake` | Carry exact factory, validated handshake construction, early peer visibility and close | 6/320 |
| P0.2a.3b · `noise_xxpsk3_vector`, `noise_ik_vector`, `pair_rejects_wrong_psk_and_tv_key` | Carry exact handshake methods and pinning, using independent Cacophony and Snow vectors | 6/320 |
| P0.2a.3c · `noise_transport_matches_independent_vectors`, `noise_transport_rejects_reserved_nonce`, `noise_clears_owned_secrets` | Carry the remaining exact split, transport and secret cleanup behavior | 6/320 |
| P0.2b · `pair_expired_replayed_and_concurrent_redemption` | Atomic single-use pairing window | 6/240 |
| P0.2c · `noise_ik_vector`, `ik_requires_both_pinned_keys`, `session_reestablishes_at_limits` | IK reconnect and session lifetime bounds | 7/300 |
| P0.3a · `trust_survives_relaunch`, `forget_closes_session`, `restore_mismatch_requires_repair` | App module use (H2), private trust and identity state | 7/300 |
| P0.3b · `wrapped_identity_key_loss_fails_closed`, `api23_fresh_keystore_fallback`, `tvlink_state_excluded_from_backups` | API 23 wrapping and fallback, backup checks | 7/300 |
| P0.4a · `nsd_serial_resolves_pre34`, `nsd_prefers_ipv4`, `discovery_cached_endpoint_fallback` | NSD resolve and endpoint selection | 7/300 |
| P0.4b · `browse_foreground_paired_only`, `multicast_lock_released_on_stop`, `ik_rejects_discovery_impostor` | Browse lifetime and authenticated discovery integration | 7/300 |
| P0.4c · `receiver_ready_across_settings`, `settings_cold_restore_restarts_receiver`, `receiver_background_stops_within_deadline`, `no_background_fgs_start` | Authorized callback gate after C3. See [P0.4c](#p04c-receiver-foreground). | 7/320 |
| P0.4c.2 · `receiver_accepts_authorized_xxpsk3_peer_over_tcp`, `receiver_accepts_pinned_ik_peer_over_tcp` | Real LAN listener, foreground service and authenticated readiness. | 9/340 |
| P0.4c.3 · `receiver_bounds_pending_connections`, `receiver_rejects_new_pairing_without_offer` | Bound inbound connection work and gate pairing admission. | 8/320 |
| P0.4c.4 · `receiver_dispatch_rejects_unauthenticated_session`, `receiver_dispatch_rejects_session_after_account_fence` | Require current session and account authorization before each receiver action. | 8/320 |
| P0.4d · `manual_endpoint_accepts_numeric_addresses`, `manual_endpoint_rejects_ambiguous_input`, `manual_endpoint_reconnect_requires_pinned_peer` | Manual saved-TV address entry and authenticated reconnect | 7/280 |
| P0.5a · `pairing_settings_state_and_focus`, `pairing_uri_entry_uses_shared_parser` | Settings entry, QR display and approved phone entry after C1 | 8/320 |
| P0.5b · `phase0_relaunch_and_foreground`, `phase0_same_peer_after_reboot` | T00c product flow cases and fixtures | 8/320 |
| P0.5c · `phase0_same_peer_after_address_change`, `phase0_api23_idle_footprint` | T00c address-change cases, impostor fixture and footprint measurement | 8/320 |

Use `noBackupFilesDir/tvlink/` for identity and trust. Check exclusion from both BackupUtils export and Android Auto Backup. An existing wrapped identity whose Keystore key cannot decrypt requires re-pairing. The private-file fallback is for fresh provisioning when Keystore is unavailable. Exercise both on API 23.

H2 wiring must assert that the store receives the app's `noBackupFilesDir/tvlink/` directory and its state files are private to the app.

Manual saved-TV endpoints accept numeric IPv4 or bracketed IPv6, with an optional decimal port from 1 through 65535 and default 46910. Reject schemes, userinfo, paths, CIDR, zone identifiers and unbracketed IPv6. This fallback supplies a network hint for pinned reconnect. Use RFC 5737 and RFC 3849 fixtures.

The shared pairing URI encodes `kid` and `psk` as lowercase hexadecimal and `exp` as Unix epoch milliseconds. Its host is numeric; the parser rejects duplicate required fields, malformed values and expired offers. URI values must not appear in logs or diagnostic string representations.

Reject URI input over 512 characters before decoding, names over 64 UTF-8 bytes or containing Unicode control or format characters, and expiry beyond the five-minute window. Canonicalize IPv6 to lowercase compressed form without DNS. Closing a parsed invite clears its owned secret.

## Council decisions

During P0.2a.3 keep the module standalone and preserve tagged stubs until each corresponding green. Verify both D005 source blobs at the final engine head. App consumers and H2 require the fully assembled engine and D005's API 23 and runtime qualification.

Apply the previously approved C1 URI entry, C2 qualified engine and C3-Rfinal receiver lifecycle as recorded in [D005](../decisions/D005-stage-one-pairing.md). The minimum stage flow displays the TV QR and supports shared-parser phone entry. Track a local camera acceptance gap if the camera path cannot be exercised. Use the pinned artifact and independent interoperability vectors before integrating the engine into app runtime.

## Device exit and budget

Use the same APK on a phone AVD and real TV. Verify manual-address fallback first. For QR, feed the TV screen capture into the AVD virtual camera and scan from the visible phone UI. Record a local gap if camera injection is infeasible. Drive navigation with UI hierarchy inspection and input events. Keep device selectors and checkpoint screenshots local. Use the D004 device-check fallback if needed. Test app relaunch, opening Settings without readiness loss, Settings restore after process death, Home then foreground, and a real TV reboot. Capture only redacted evidence and the tested SHA.

For reboot and address-change cases, compare the authenticated static-key fingerprint in memory, assert unchanged peer count and trust entry, and verify pinned IK with no new XXpsk3 pairing. Reboot must exercise decryption of the existing wrapped identity. After an authorized operator-performed DHCP or router change, assert the obsolete endpoint fails, NSD resolves the replacement address, and pinned IK succeeds there. Simulate endpoint change on an emulator with a port or interface change. A second emulator advertising the same name and `kid` with another static key must fail IK. Run a separate API 23 idle heap comparison against the architecture target of under 3 MB.

Track the ledger per commit. P0.1 is H1 only at one line. Project H1 1 + H2 1 + H3 2 + H5 about 9 + H6 about 8 for approximately 21 changed upstream lines, or 22 if the permitted test dependency is needed. Reserve about 13 for H4 in P2 (about 34–35 total). A council-approved H6 camera link estimated at three additional lines would put the projection at 37–38. Verify actual additions plus deletions against §2's 6-file/40-line cap and check the fork-only inventory. Architecture §2 grants no scanner or deep-link budget today.

<a id="p04c-receiver-foreground"></a>

## P0.4c receiver foreground

The first slice is a main-thread callback gate. Call it only with upstream-authorized MainActivity or TV Link Settings starts and matching stops. An unauthorized start or another host cannot start or keep the service. Overlapping eligible hosts share one receiver, including Main-to-Settings transition and Settings cold restore after authorization. The last eligible stop invalidates the offer and calls stop synchronously before returning. Account selection or locking fences authorization immediately and requires a fresh authorized start. Repeated events and stop without start do not duplicate work. Calls off the main thread fail before changing state.

P0.4c.2 uses the qualified P0.2b pairing and P0.2c pinned reconnect over real TCP with persisted trust from P0.3a and the P0.4d manual endpoint path. The fixture must actually bind and accept an authorized peer in the foreground, then demonstrate that backgrounding closes the listener and active connections before the last eligible stop returns, and rejects any new background connection. Run rapid foreground toggles and confirm no listeners remain. Run corresponding device checks for Settings cold restore and Main-to-Settings handoff.

P0.4c.3 caps active and pending inbound connections before starting a handshake. Excess sockets close promptly while existing sessions continue. New pairing requires a current offer; pinned reconnect still requires authenticated admission. P0.4c.4 tests that each action requires the current session and upstream account authorization and that fencing blocks actions immediately.

## Android TCP binding

The binding adopts an accepted socket with its monotonic start timestamp and schedules the handshake alarm during adoption, before returning ownership. It enables TCP keepalive before the first read and uses the existing timed inbound transport and frame codec. Connecting and socket I/O run off the main thread. Each send holds a lock for the entire frame and writes through a coalesced frame buffer or flushes a buffered stream once per frame. A send I/O failure terminates the binding before any later frame can use the stream. TCP and the timed inbound transport share the handshake timeout defined in lanlink.

## Receiver integration follow-ups

- **LAN listener bind.** Select the LAN interface for the receiver socket and verify the listener is unavailable on an unrelated interface.
- **Concurrent connection cap.** Scheduled in P0.4c.3 as a Stage 1 denial-of-service guard.
- **Pairing-window admission.** Admit new pairing handshakes only during an active offer. Keep previously pinned reconnect available under the receiver lifecycle.
- **P0.2 wire start.** With a real socket peer, assert the first framed payload is the qualified Noise handshake message. Validate it with the existing handshake engine.

The Stage 1 exit gate requires P0.4c.2, P0.4c.3 and P0.4c.4 to be green.

<a id="p04c4-dispatch-authorization"></a>

### P0.4c.4 receiver dispatch authorization

Dispatch only for a live authenticated session that matches the current receiver authorization. Beginning a fresh authorization invalidates prior session authorization. Account fencing or session closure revokes eligibility immediately. A denied action must not invoke its handler. An authorized current session must invoke its handler once. The gate runs on the receiver dispatch owner, which serializes session replacement, account fencing and effect dispatch.

A session registration binds the authenticated peer ID and the authorization token captured before the handshake. Reject stale tokens and closed sessions, and check that the peer remains pinned at every dispatch. A pairing-only session does not acquire dispatch rights from authentication alone. Fencing takes effect immediately, including for nested dispatch from a handler.
<a id="android-discovery-endpoint-handoff"></a>

### Android discovery endpoint handoff

Publish framework-resolved endpoints from app discovery as untrusted hints for the reconnect owner. Keep at most eight recent services, replace a service's older endpoints on a new resolution, deduplicate candidates and clear them when foreground discovery stops. Ignore resolutions while the app is backgrounded or no peer is paired, so callbacks already in flight cannot repopulate cleared hints. An empty resolution removes that service. The phone must verify the existing peer key with P0.2c before changing readiness or persisting an endpoint. This slice supplies in-memory hints only.

<a id="p04c4-live-dispatch-revocation"></a>

### P0.4c.4 live dispatch and revocation

Synchronize dispatch authorization and session registration with account fencing. No handler may begin after a completed fence unless a fresh authorization and pinned session exist. Registration must recheck current authorization after any pin lookup that can reenter the gate. Preserve nested-fence behavior. Session closure cannot retain a receiver-owned history of closed sessions.

The live receiver reads authenticated session messages and calls dispatch before each supported action. Stage 1 consumes only the existing Hello and Bye session controls. The account fence revokes dispatch authorization. A successful forget or unpin reaches persistent trust, revokes dispatch and closes all live sessions for that peer. Verify actual runtime wiring in addition to behavioral gate tests. An authenticated pairing-only session cannot dispatch until it has a pinned peer.
