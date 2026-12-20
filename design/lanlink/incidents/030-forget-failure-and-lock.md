# 030 · Forget failure and callback lock

Failed persistence must return false and preserve trust; the session-close callback must run outside the store lock. Guarded by `failed_forget_keeps_peer_and_returns_false` and `forget_callback_runs_outside_store_lock`, verified on `b5bc6205`. Status: closed.
