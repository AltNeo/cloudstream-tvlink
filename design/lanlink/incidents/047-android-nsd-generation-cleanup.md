# 047 · Framework NSD cleanup crossed browse sessions

QC found that a delayed start-failure callback canceled active resolutions from the replacement browse session. A failure for the current browse also cleared the listener while retaining its multicast lock until the next lifecycle stop.

The injectable framework driver runs the real framework-operation code with controlled Android callbacks. `FrameworkNsdLifecycleTest` verifies that a stale callback cannot stop the next session and a current start failure releases multicast exactly once.

Status: open until the callback regressions execute on Android.
