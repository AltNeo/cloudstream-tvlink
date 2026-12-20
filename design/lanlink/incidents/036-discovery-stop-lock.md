# 036 · Multicast lock leaked on browse stop failure

QC found that a stop failure could leave the multicast lock held. Guarded by `multicast_lock_released_when_browse_stop_fails`. Status: open until green verification.
