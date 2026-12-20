# 044 · Discovery callback held the state lock

QC found that the adapter invoked external resolution callbacks under its state lock, allowing reentrant work on another thread to deadlock. `android_nsd_callback_does_not_hold_discovery_lock` reproduces the failure.

Status: open pending green verification.
