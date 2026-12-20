# D008 · Atomic trust and identity state

The orchestrator directs the trust store to use `androidx.core.util.AtomicFile` for state-file writes and recovery on API 23 and later. Use `startWrite`, `finishWrite` and `failWrite`; do not implement a custom rename or replacement sequence. Read through `AtomicFile` so its legacy backup recovery runs. The app already depends on AndroidX Core through `core-ktx`.

A failed replacement must preserve previously committed state across relaunch. A leftover legacy backup must be recovered on read. Both behaviors require executable regression evidence.

Clear temporary identity-write buffers and any old owned private-key array when replacing the identity.
