# T01 receiver transport

Scope: the fork-owned Android TV Link listener and tests. See T01 Phase 0 P0.4c.2 and P0.4c.3. This slice tests binding, shutdown and connection admission. Authenticated receiver dispatch and readiness have their own P0.4c.4 evidence.

<a id="receiver-listener-and-cap"></a>

## Receiver listener and connection cap

Bind only to the caller-selected LAN interface address. Binding, accepting and socket I/O run off the main thread. Treat an idle listener wait separately from an individual accept so a valid late arrival still has its handshake budget. Adopt each socket with the existing timed binding. Reserve a bounded slot before handing it to any worker, including both pending authentication and active connections. Close excess sockets before scheduling work. Release a slot once when its owner exits, including submission failure. Use a configurable positive cap, with four as the initial app default.

Closing stops the listener and closes all owned sockets before returning, including ones handed to workers that have not started yet. A concurrent accept cannot escape that close. Run the actual callback on the supplied worker executor and treat every socket as untrusted until the separate authorized handshake path succeeds. Do not send a response or mutate trust here.

The host red uses real loopback sockets to prove a foreground listener binds to the selected address, two admitted connections can exchange framed payloads, a third is closed before work dispatch, a released slot is reusable, and closing stops both the listener and all connections. Positive acceptance means a transport connection only. Real authorized pairing/reconnect and denial outside foreground are verified by P0.4c.2 integration and P0.4c.4 dispatch assertions.
