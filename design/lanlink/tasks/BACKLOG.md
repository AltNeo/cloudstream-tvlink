# TV Link tooling backlog

The owner timeboxed Stage 0. The local product gate uses staged privacy review, the canonical two-ledger hook budget, read-only worker test and interface paths with a production-only pre-commit allowlist, and the JDK 17 Android gate. Record manual red/green evidence until replay is activated. Owner-private enrollment, protected-branch and App setup remain pending publication actions.

- **T00b · Automated replay.** Defer isolated snapshots, exact test replay and report parsing, dependent graph validation, runner sandboxing, and protected replay status activation. Evidence classification, batch transitions, and global registry IDs are available on the local `tvlink/t00b-evidence` branch. Resume from the task spec when automated replay is scheduled.
- **T00c · Device runner.** Defer host and device leases, fencing, mutation journal and recovery, disposable APK actions, lab-action enrollment, and full flow runner orchestration. The local `tvlink/t00c-local` branch contains the host CLI, private config, result schema, attestation checks, and bounded fake-tested device preflight. Keep product manual UI acceptance and device-host setup separate.
- **Product device acceptance.** Provision the emulator and ADB tools on the device-check host before the first feature check. D004 defines the fallback agent. Keep selectors, screenshots, and reports local.
