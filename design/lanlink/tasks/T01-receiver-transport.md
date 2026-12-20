# T01 receiver transport

Scope: the fork-owned Android TV Link listener and tests. See T01 Phase 0 P0.4c.2 and P0.4c.3. This slice tests binding, shutdown and connection admission. Authenticated receiver dispatch and readiness have their own P0.4c.4 evidence.

<a id="receiver-listener-and-cap"></a>

## Receiver listener and connection cap

Call the injected LAN interface chooser and bind only to its selected address. Reject wildcard addresses and non-positive connection caps. Binding, accepting and socket I/O run off the main thread. Adopt each socket with the existing timed binding. Reserve a bounded slot before handing it to any worker, including both pending authentication and active connections. Close excess sockets before scheduling work. Release a slot once when its owner exits, including submission failure. Idle pre-authentication sockets expire on the shared handshake deadline and free the slot even if their worker has not run. The default cap is four. Check capacity before adopting.

Closing stops the listener and closes all owned sockets before returning, including ones handed to workers that have not started yet. A concurrent accept cannot escape that close. Run the actual callback on the supplied worker executor and treat every socket as untrusted until the separate authorized handshake path succeeds. Do not send a response or mutate trust here.

Only the supplied acceptor and worker executor own threads. The host red uses real loopback sockets to prove a foreground listener binds to the selected address, two admitted connections can exchange framed payloads, a third is closed before work dispatch, a released slot is reusable, and closing stops both the listener and all connections. Positive acceptance means a transport connection only. Real authorized pairing/reconnect and denial outside foreground are verified by P0.4c.2 integration and P0.4c.4 dispatch assertions.

P0.4c.2 owns `receiver_accepts_authorized_xxpsk3_peer_over_tcp` and `receiver_accepts_pinned_ik_peer_over_tcp`. Both run the qualified Noise engines through the real listener and require authenticated acceptance before readiness. P0.4c.4 owns `receiver_dispatch_rejects_unauthenticated_session` and `receiver_dispatch_rejects_session_after_account_fence`. Raw framed socket checks here assert transport mechanics only.

Registered listener tests are `receiver_bounds_pending_connections`, `receiver_close_releases_listener_and_active_sessions`, `receiver_binds_only_the_chosen_interface`, `receiver_default_cap_is_four_and_nonpositive_caps_are_rejected`, and `receiver_expires_unstarted_handshake_and_reclaims_its_slot`.

<a id="receiver-accept-recovery"></a>

## Receiver accept recovery

While open, retry an accept IOException after 25, 50, 100, 100 and 100 ms for the first five consecutive failures. An accepted socket resets the count. On the sixth consecutive failure close the listener and all owned sockets, then report the original failure once through the failure callback. A close-induced exception ends quietly. Closing wakes the production backoff without waiting for another accept.

Close a newly accepted raw socket if reading the clock fails before adoption. The supplied executor must dispatch asynchronously. An interrupted close may return before in-flight admissions settle. Require a site-local, non-loopback bind address in production. Only explicit loopback test fixtures may opt into loopback.

<a id="receiver-terminal-failure"></a>

### Receiver terminal failure and shutdown

After a clock failure on an accepted socket, close that raw socket, settle its admission, close the listener and all owned sockets, then report the cause through the accept failure callback. An interrupt during retry wait follows the same shutdown and reporting path, then restores the interrupt flag. A normal close wakes the default retry wait and ends quietly. Reject inline executor tasks before running the session callback and close the rejected socket.

The service-facing listener binding passes its own explicit failure callback. It requests receiver stop before publishing the failure to the service's error sink. P0.4c.2 owns attaching that binding and sink to the Android foreground service.
