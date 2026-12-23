# TV Link backlog

- **Transport follow-up.** Defer P0.1b.3 terminal hardening and single-receiver ownership. Cover abnormal receiver or keepalive setup exit, distinct socket I/O failure, duplicate receiver ownership, deadline-after-close, and exact reads at timed queue capacity in focused behavioral tests before any fix.
- **Device checks.** Verify manual-address and QR pairing, reconnect after a TV reboot or LAN address change, and the API 23 idle footprint on a phone emulator and a real TV. Still open: real LAN address change (manual); PIN profile device check (not run). Simulated endpoint change passed at `b2ea9db0e` (temporary TCP proxy, same peer, no re-pair) and was not rerun at `885c2b071`. API 23 component heap is parked; the full-process comparison is not an allocation claim.
- **HOME path bug (Director escalation).** From TV Link, press HOME, then reopen the CloudStream tile. Existing Settings resumes directly. The selector is never visible, no TvLinkService runs, and the phone is not Ready after 7 s. One extra BACK → Main Settings starts the service and reconnects. Timebox exhausted after 2 attempts.
- **Pairing instrumentation.** `TvLinkPairingScreenTest` fails 0/3 (Sonnet escalation); control `SettingsEntryTest` fails 1/1 while the manual route works. Repro: run both instrumentation classes by name with bounded waits; symptom is focusability and text lookup on the pairing screen. Fix before the merge gate.
- **TV storage (superseded).** At `b2ea9db0e`, ARM-only install failed on insufficient storage twice. Only our stale test package was removed. At `885c2b071`, the correct artifacts installed with app data preserved. Prior reboot PASS stands; no second reboot.
- **Trust duplicates (low).** Same static key with a new device ID can create a duplicate peer entry. Decide whether to merge or reject.
- **TV per-phone revoke.** Needed before exit.
- **Camera and deeplink.** Not integrated. An optional selectable TV URI fallback exists.
