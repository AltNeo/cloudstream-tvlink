# 031 · Identity replacement cleanup

Identity replacement must clear the previous owned private-key array; D008 also requires clearing temporary write buffers. Guarded by `replacing_identity_clears_old_private_key`, verified on `b5bc6205`. Status: closed.
