# T00c · Device flow runner

Status: proposed

Scope: `tools/flows/**`, `design/lanlink/**`

Requires T00a and T00b. Owner authorizes after Opus spec review. Sol adds fake-driver tests first. DeepSeek implements the green slices. Limit each red or green commit to 12 paths and 350 added plus deleted lines. Stop for a spec revision if a slice exceeds either cap.

## Runner contract

- `tools/flows/run.py list|status|run <id>|phase <number>|recover`. Explicit case registry with capability requirements and named assertions. No ADB calls on import or list. Per-flow monotonic deadline, default 180 seconds, valid range 1–900. Bound every command and poll, including cleanup with its own finite deadline.
- Read Git-private `info/tvlink-flow.conf` with environment overrides. Parse data-only `KEY=value`, reject duplicate or unknown keys. Require explicit phone/TV serials and fingerprint digests and a dedicated `TVLINK_TEST_PACKAGE` for mutations. Accept explicit APK paths, an optional replacement TV selector and optional `TVLINK_ADB_SERVER` for a trusted tunneled host/port. Use `adb -H/-P` when configured and `-s` for every targeted command. Check distinct, authorized, online devices, phone emulator vs physical TV form factor and driver capability. Verify the configured digest of `ro.serialno|android_id` on every connect, reconnect and recovery before acting. Identity mismatch returns 3.
- Use an argv allowlist per action and strict arguments. Block arbitrary shell and global ADB operations including `kill-server`, `disconnect`, `tcpip` and `usb`. For disposable runs, build with `./gradlew assemblePrereleaseDebug` and configure the application ID read from that APK. It must pass the package checks on every applicable user. Read-only `status` reports pre-existing package refusal. If it belongs to an earlier manual test, the owner can remove it manually after checking its data. Inspect APK package metadata before install and verify device package state. Hard-deny mutations of `com.lagradost.cloudstream3` and any foreign or pre-existing install, even if prerelease or configured as the test package. Isolate test state in a dedicated disposable install/profile. Allow `install -r` only after verifying absence or ownership by this run, with no downgrade flag and no uninstall fallback on signature mismatch. Reset or remove only the verified run-owned package. Check all applicable Android users before treating the package as absent. Refuse ambiguous ownership.
- Reboot or an operator-assisted network change requires `--allow-lab-actions`, the target device's `TVLINK_TV_LAB=1` enrollment and interactive confirmation. Permit unattended execution only in a separately provisioned `CI_LAB=1` environment. No router automation. Reverify identity before any command at the replacement endpoint.
- Acquire host flock and an atomic device lease with owner nonce and TTL. Renew while active. After expiry, fence stale owners before takeover and recheck ownership before mutations. Write a private durable journal before each mutation, including original state and run ownership evidence. Recover idempotently at startup or explicitly after acquiring leases and revalidating identity. Restore changed settings and remove only verified run-owned installs. On ambiguity or failed recovery retain the journal and stop. Normal errors/timeouts use the same recovery path. Leases, journals and raw observations stay local.
- Emit one redacted `tvlink-flow/v1` JSONL record per selected case, with `flow`, `phase`, `mode`, `status`, `duration_ms` and stable step IDs/status/reason enums. No raw output, selectors, fingerprints, QR payloads or exceptions. Exit 0 pass, 1 assertion/deadline failure, 2 usage/config/runner error, 3 unavailable device, capability or authorization. Phase precedence is 2, 1, 3, 0. Only real-device exit 0 with tested commit SHA qualifies as product verification.

## Ordered red/green pairs

| Red commit and named tests | Green commit | Estimate per commit (paths/lines) |
|---|---|---:|
| 1a · `test: specify CLI and config` · `flow_cli_list_no_adb`, `flow_config_data_only` | `chore: add CLI, config and case dispatch` | 6/250 |
| 1b · `test: specify outcomes and fake driver` · `flow_result_schema_and_redaction`, `flow_phase_exit_precedence`, `flow_fake_cannot_attest` | `chore: add results and fake driver` | 6/270 |
| `test: specify device selection` · `flow_explicit_target_and_remote_server`, `flow_fingerprint_mismatch`, `flow_device_roles`, `flow_adb_subcommand_allowlist` | `chore: add bounded device preflight` | 7/300 |
| `test: specify device lease ownership` · `flow_device_lease_contended`, `flow_stale_owner_fenced` | `chore: add host and device leases` | 7/300 |
| `test: specify journal recovery` · `flow_recover_after_kill`, `flow_timeout_cleanup`, `flow_recovery_ambiguous_owner` | `chore: add journal and idempotent recovery` | 7/320 |
| `test: specify safe package actions` · `flow_refuses_foreign_package`, `flow_stable_package_always_refused`, `flow_never_uninstalls_preexisting`, `flow_signing_mismatch_no_fallback`, `flow_status_preexisting_package` | `chore: gate disposable package actions` | 7/320 |
| `test: specify lab authorization` · `flow_reboot_requires_device_lab_flag`, `flow_lab_confirmation_required`, `flow_reconnect_revalidates_identity` | `chore: gate lab actions and reconnect` | 7/240 |

## Acceptance

Fake-driver suite covers targeting, wrong APK and existing installs, contention, timeout and crash recovery, lab authorization, and redacted outcomes. An absent real driver yields unavailable. Covers B5, M6 and M9.

Architecture §13 assigns product cases, fixtures and device verification to the Phase 0 feature task.

## Deferred review minors

- m-12 wake and stay-awake or animation changes go with Phase 0's real-TV flows. Those cases can establish whether wake handling is needed and exercise settings restoration on a real device. T00c leaves these settings untouched.
