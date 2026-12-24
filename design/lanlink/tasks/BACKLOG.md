# TV Link backlog

- **TV resume rewind limitation (known, P4 sync).** TV handoff resumes from the farther of the phone position and the TV's saved position so playback never rewinds the TV. Rewatching an episode from an earlier position cannot rewind the TV until P4 sync/portable watch state exists.
- **Transport follow-up.** Defer P0.1b.3 terminal hardening and single-receiver ownership. Cover abnormal receiver or keepalive setup exit, distinct socket I/O failure, duplicate receiver ownership, deadline-after-close, and exact reads at timed queue capacity in focused behavioral tests before any fix.
- **Device checks (parked by Director).** Real LAN address change (manual), PIN-profile device check, and API 23 component heap remain open. The full-process heap comparison is not an allocation claim. Simulated endpoint change passed at `b2ea9db0e` (temporary TCP proxy, same peer, no re-pair) and was not rerun.
- **HOME path bug: resolved at `64d32f676`.** Real-TV HOME returns pass 15/15. The observed service diagnosis is: first request `null_service`, second request starts and attaches. Root cause is not established beyond that.
- **Supervisor coverage gaps.** Add tests for actual Main/Settings lifecycle, and for separate stop, fence, configure-race and runtime-failure cases.
- **Pairing instrumentation (parked by Director).** `TvLinkPairingScreenTest` fails 0/3; control `SettingsEntryTest` fails 1/1 while the manual route works. Parked, not in scope for this gate.
- **TV storage (superseded).** At `b2ea9db0e`, ARM-only install failed on insufficient storage twice. Only our stale test package was removed. At `885c2b071`, the correct artifacts installed with app data preserved. Prior reboot PASS stands; no second reboot.
- **Trust duplicates (low).** Same static key with a new device ID can create a duplicate peer entry. Decide whether to merge or reject.
- **TV per-phone revoke.** Moved to [T02-UX §4](T02-UX-send-discoverability.md); TV paired-phones list with per-peer Forget/revoke, explicit confirm, exact-peer trust/session/profile-approval deletion, DPAD acceptance, and fresh approval after re-pair. Future code after Track B actor stage.
- **Scanner device checks.** NOT TESTED: actual phone camera scan, scanner open and cancel, download module flow, and API 23 scanner device. The emulator covers only the plain unavailable path.
- **No exported deeplink.** Retained by decision; the obsolete camera-optional note is removed.
- **P1.2 URL policy: resolved.** Allowlist merged at `1de28066b` after both reviewers PASS. The earlier escalation notes are superseded.
- **P1.4 profile binding: resolved.** Random 128-bit `bindingId` merged at `e0156538e`. Earlier generation, tombstone and repair failures are superseded. Device checks not run.
- **P1 host-scoped credentials.** Allowlist policy is merged. Cookie and Authorization forwarding stays fail-closed per link and subtitle until an approved H1–H6 hook exists.
- **HTTP-cache credential metadata (headers audit).** Possible Cronet HTTP-cache/ExoPlayer disk-cache footprint for remote links remains follow-up, non-blocking; no values are claimed absent.
