# TV Link backlog

- **Transport follow-up.** Defer P0.1b.3 terminal hardening and single-receiver ownership. Cover abnormal receiver or keepalive setup exit, distinct socket I/O failure, duplicate receiver ownership, deadline-after-close, and exact reads at timed queue capacity in focused behavioral tests before any fix.
- **Device checks.** Verify manual-address and QR pairing, reconnect after a TV reboot or LAN address change, and the API 23 idle footprint on a phone emulator and a real TV. Still open: real-TV pairing, DPAD focus, reboot, foreground and relaunch; real LAN address change (manual); simulated endpoint change (not run). Footprint needs an isolated component measurement before any allocation claim.
- **Pairing instrumentation.** `TvLinkPairingScreenTest` fails 0/3 (Sonnet escalation); control `SettingsEntryTest` fails 1/1 while the manual route works. Repro: run both instrumentation classes by name with bounded waits; symptom is focusability and text lookup on the pairing screen. Fix before the merge gate.
- **TV storage.** ARM-only TV install failed on insufficient storage twice. Only our stale test package was removed. Free space needs owner action; no further cleanup authorized.
- **Trust duplicates (low).** Same static key with a new device ID can create a duplicate peer entry. Decide whether to merge or reject.
- **TV paired-phone list and revoke.** Absent from the TV UI. Needed before exit.
- **Camera and deeplink.** Not integrated. An optional selectable TV URI fallback exists.
