# D008 · Atomic trust and identity state

The trust store uses `androidx.core.util.AtomicFile` for state-file writes and recovery on API 23 and later: `startWrite`, `finishWrite` and `failWrite`, with reads through `AtomicFile` so legacy backup recovery runs. The app already depends on AndroidX Core through `core-ktx`.

A failed replacement must preserve previously committed state across relaunch, and a leftover legacy backup must be recovered on read. Clear temporary identity-write buffers and any old owned private-key array when replacing the identity.
