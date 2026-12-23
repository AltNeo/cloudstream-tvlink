# T01 receiver transport

Scope: the fork-owned Android TV Link listener and tests. See T01 Phase 0 P0.4c.2 and P0.4c.3. This slice tests binding, shutdown and connection admission. Authenticated receiver dispatch and readiness have their own P0.4c.4 evidence.

<a id="receiver-listener-and-cap"></a>

## Receiver listener and connection cap

Call the injected LAN interface chooser and bind only to its selected address. Reject wildcard addresses and non-positive connection caps. Binding, accepting and socket I/O run off the main thread. Adopt each socket with the existing timed binding. Reserve a bounded slot before handing it to any worker, including both pending authentication and active connections. Close excess sockets before scheduling work. Release a slot once when its owner exits, including submission failure. Idle pre-authentication sockets expire on the shared handshake deadline and free the slot even if their worker has not run. The default cap is four. Check capacity before adopting.

Closing stops the listener and closes all owned sockets before returning, including ones handed to workers that have not started yet. A concurrent accept cannot escape that close. Run the actual callback on the supplied worker executor and treat every socket as untrusted until the separate authorized handshake path succeeds. Do not send a response or mutate trust here.

Only the supplied acceptor and worker executor own threads. Tests use real loopback sockets to verify that a foreground listener binds to the selected address, two admitted connections can exchange framed payloads, a third is closed before work dispatch, a released slot is reusable, and closing stops both the listener and all connections. Positive acceptance means a transport connection only. Real authorized pairing/reconnect and denial outside foreground are verified by P0.4c.2 integration and P0.4c.4 dispatch assertions.

P0.4c.2 owns `receiver_accepts_authorized_xxpsk3_peer_over_tcp` and `receiver_accepts_pinned_ik_peer_over_tcp`. Both run the qualified Noise engines through the real listener and require authenticated acceptance before readiness. P0.4c.4 owns `receiver_dispatch_rejects_unauthenticated_session` and `receiver_dispatch_rejects_session_after_account_fence`. Raw framed socket checks here assert transport mechanics only.

Listener tests: `receiver_bounds_pending_connections`, `receiver_close_releases_listener_and_active_sessions`, `receiver_binds_only_the_chosen_interface`, `receiver_default_cap_is_four_and_nonpositive_caps_are_rejected`, and `receiver_expires_unstarted_handshake_and_reclaims_its_slot`.

<a id="receiver-accept-recovery"></a>

## Receiver accept recovery

While open, retry an accept IOException after 25, 50, 100, 100 and 100 ms for the first five consecutive failures. An accepted socket resets the count. On the sixth consecutive failure close the listener and all owned sockets, then report the original failure once through the failure callback. A close-induced exception ends quietly. Closing wakes the production backoff without waiting for another accept.

Close a newly accepted raw socket if reading the clock fails before adoption. The supplied executor must dispatch asynchronously. An interrupted close may return before in-flight admissions settle. Require a site-local, non-loopback bind address in production. Only explicit loopback test fixtures may opt into loopback.

<a id="receiver-terminal-failure"></a>

### Receiver terminal failure and shutdown

After a clock failure on an accepted socket, close that raw socket, settle its admission, close the listener and all owned sockets, then report the cause through the accept failure callback. An interrupt during retry wait follows the same shutdown and reporting path, then restores the interrupt flag. A normal close wakes the default retry wait and ends quietly. Reject inline executor tasks before running the session callback and close the rejected socket.

The service-facing listener binding passes its own explicit failure callback. It requests receiver stop before publishing the failure to the service's error sink. P0.4c.2 attaches that binding and sink to the Android foreground service.
<a id="receiver-authenticated-wire-accept"></a>

## Receiver authenticated wire acceptance

For P0.4c.2, accept connections through the bounded listener. Run the existing qualified receive-side XXpsk3 exchange for an active pairing offer, or the qualified IK responder for reconnect. The first frame carries the Noise message. Keep both paths provisional until the corresponding admission callback authorizes the authenticated static key. A pairing acceptance callback must persist trust before returning its acknowledgement. Reconnect must obtain authorization for an existing pinned key. Seal the existing Hello with the negotiated transport. Mark the socket handshake complete only after sending that authenticated acknowledgement. Close provisional resources on rejection or failure.

The loopback tests `receiver_accepts_authorized_xxpsk3_peer_over_tcp` and `receiver_accepts_pinned_ik_peer_over_tcp` use real client and receiver sockets, the qualified engine on both ends, expected static keys and an authenticated Hello the client decrypts. The tests also reject a reconnect from an unknown static. End-to-end app lifecycle, expired-offer admission and per-action authorization remain the distinct P0.4c.2 service integration, P0.4c.3 and P0.4c.4 checks.

<a id="receiver-foreground-service-wiring"></a>

### Android receiver service wiring

Register a non-exported connected-device foreground service using H6. Start it only from the existing foreground callback gate and upstream-authorized TV app hosts. Use the service-facing listener factory and its failure callback to stop the service and report failure. Close the live listener, sessions and outstanding pairing offer when eligibility is fenced or the last eligible host stops. Use the qualified Noise wire paths and production trust from the TV Link app. Keep Android API 23 compatibility and the H3 and H6 upstream edits small. An unknown authorization state must keep the receiver stopped.

<a id="receiver-live-authorization"></a>

### Live receiver authorization

A cold-restored Settings activity cannot obtain receiver authorization from a persisted account record alone. Start from an upstream-authorized Main activity in the current process before Settings may retain the receiver. A same-process Settings return after a plain background stop may take a new token while an in-memory flag from Main's authorization (or an account hand-off) is still set, the account is unlocked and no fence happened since; account selection or change clears the flag, it is never persisted, and tokens from before the background stop stay rejected. Fence the current authorization when account selection starts, when account authorization changes, or when receiver eligibility ends. Pin an admission attempt to the authorization it started with. Linearize trust writes with fencing so a late handshake cannot create trust under a newer or fenced authorization. Keep replacement runtimes isolated from stale failure callbacks.

<a id="receiver-explicit-pairing-and-service-termination"></a>

### Explicit pairing sessions and service termination

A running receiver advertises no pairing offer by default. The TV Settings pairing screen must be visible, the receiver must be authorized, and the user must request Pair a phone before issuing an offer. Closing or hiding that screen, fencing authorization, or stopping the receiver invalidates the offer. PIN-protected accounts never run the receiver under the current authorization policy. Existing pinned reconnect remains available on authorized receivers without an offer.

If the foreground service cannot create its runtime, stop it and publish a startup error. When its current listener exits normally, request receiver stop. Retired listener callbacks must leave a replacement runtime alone.
