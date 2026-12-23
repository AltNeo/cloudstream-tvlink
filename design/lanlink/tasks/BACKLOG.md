# TV Link backlog

- **Transport follow-up.** Defer P0.1b.3 terminal hardening and single-receiver ownership. Cover abnormal receiver or keepalive setup exit, distinct socket I/O failure, duplicate receiver ownership, deadline-after-close, and exact reads at timed queue capacity in focused behavioral tests before any fix.
- **Device checks (parked by Director).** Real LAN address change (manual), PIN-profile device check, and API 23 component heap remain open. The full-process heap comparison is not an allocation claim. Simulated endpoint change passed at `b2ea9db0e` (temporary TCP proxy, same peer, no re-pair) and was not rerun.
- **HOME path bug: resolved at `64d32f676`.** Real-TV HOME returns pass 15/15. The observed service diagnosis is: first request `null_service`, second request starts and attaches. Root cause is not established beyond that.
- **Supervisor coverage gaps.** Add tests for actual Main/Settings lifecycle, and for separate stop, fence, configure-race and runtime-failure cases.
- **Pairing instrumentation (parked by Director).** `TvLinkPairingScreenTest` fails 0/3; control `SettingsEntryTest` fails 1/1 while the manual route works. Parked, not in scope for this gate.
- **TV storage (superseded).** At `b2ea9db0e`, ARM-only install failed on insufficient storage twice. Only our stale test package was removed. At `885c2b071`, the correct artifacts installed with app data preserved. Prior reboot PASS stands; no second reboot.
- **Trust duplicates (low).** Same static key with a new device ID can create a duplicate peer entry. Decide whether to merge or reject.
- **TV per-phone revoke.** Deferred.
- **Scanner device checks.** NOT TESTED: actual phone camera scan, scanner open and cancel, download module flow, and API 23 scanner device. The emulator covers only the plain unavailable path.
- **No exported deeplink.** Retained by decision; the obsolete camera-optional note is removed.
- **P1.2 URL policy escalation (PARKED, Director notified).** Flash blocker: Unicode-space prefix in userinfo is not rejected, and malformed `Referer` ports and brackets. Escalation tip `aff69edfd`. `PortabilityCheckTest` 1 FAIL (referer expectation). No third attempt; no merge until approved.
- **P1.4 profile binding fail-closed failures.** Two `ProfileBindingStoreTest` cases fail (pending-marker and stale-tombstone). Routed to author for correction.
- **P1 URL and header policy.** Full host-scoped policy not implemented. Credential headers fail closed per link and subtitle until an approved H1–H6 hook exists.
