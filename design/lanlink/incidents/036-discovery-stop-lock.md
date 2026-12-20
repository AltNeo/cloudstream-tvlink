# 036 · Multicast lock leaked on browse stop failure

QC found that a stop failure could leave the multicast lock held. Guarded by `multicast_lock_released_when_browse_stop_fails`, verified on `ca9543d4`. Status: closed.
