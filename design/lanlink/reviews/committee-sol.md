# T00 architecture vote · Sol

- **Upstream hooks budget — Modify.** Keep ≤ 6 files and ≤ 40 added plus deleted lines. Derive a unique merge base from the candidate and a trusted canonical `upstream/master` snapshot. Require exact H1–H6 paths and review hook contents. Reject unauthorized additions outright, including Opus's proposed counted additions under resources, Gradle and debug trees.
- **Fork-only allowlist — Accept.** New paths get no aggregate line cap. Use the exact workflow currently proposed, `.github/workflows/tvlink-guardrails.yml`. Further workflows require an allowlist amendment. Scope, privacy, per-commit limits and review still apply. Both root Markdown files are absent at the old pin.
- **H2 — Accept.** Put noise-java in `:lanlink` as `implementation`. The wrapper owns its types. The app adds only `implementation(project(":lanlink"))`.
- **No-backup storage — Accept.** Use an app-private file under `noBackupFilesDir/tvlink/` for settings, trust and epochs. Keep these out of upstream export/sync and test both export and restore. Update §4.2, §10 and the risk table alongside H2 so the spec consistently drops the backup XML hooks.
- **No debug manifest — Accept.** Use existing instrumentation and UiAutomator from the allowlisted Android test package. Demonstrate the route on the intended variant. An additional hook requires committee approval.
- **T00a — Accept.** Ship hooks including pre-push, privacy, budget and minimal trusted CI first. Pre-push must check every outgoing ref and newly published fork commit, including history later cleaned at the tip. Reject unsupported ref types and missing history. CI runs after publication.
- **T00b — Modify.** Replay the same behavioral test red and green in isolated checkouts. Use targeted per-commit checks covering touched modules and dependents. Keep full HEAD checks. Reconcile any narrowing of build coverage with AGENTS §5 before adopting it.
- **T00c — Modify.** Ship runner and fake-driver tests first. Verify device identity and actual APK package, isolate test state, and cover leases and recovery. A configured package can still be the daily-use install. Mutating package actions require a dedicated disposable test install/profile. Keep reboot and network changes explicitly authorized lab steps.
- **Phase 0 flows — Accept.** Move product cases and their fixtures to the Phase 0 feature task. Keep the actual phone emulator/TV run and separate API 23 footprint gate there.

## Gaps to close in the revised spec

- A sync merge's final budget and privacy preflight can miss transient violations or changes hidden by a later commit. Check each new fork commit, including merge messages and merge-introduced content, and skip only commits reachable from the trusted upstream snapshot. Classify each historical commit against its own upstream ancestry. Keep the protected-fork replay boundary separate from the budget base.
- Pin the resolved upstream tip for each check run. Fail closed on missing history, ambiguous bases or a failed trusted fetch in CI. Compare the candidate's fork-only inventory with the upstream tip. During sync, also compare the pre-sync fork inventory with the incoming tip so a collision cannot disappear through reclassification.
- Align AGENTS §5 and T00's exemptions, tests, preflight and acceptance criteria with the replacement. Record who may approve the initial trusted CI enrollment. Keep candidate code out of the trusted policy job.

## Replacement for AGENTS.md §2

> ## 2. Minimal upstream surgery
>
> - Upstream is `recloudstream/cloudstream` on `master`. Prefer runtime registration, listeners and lifecycle callbacks.
> - Upstream changes are limited to the exact H1–H6 paths and edits in `design/lanlink/ARCHITECTURE.md` §2. Use the specified one-line hook or a single fenced `// region TvLink` block per file. Preserve upstream formatting, imports and structure.
> - The upstream hook budget is ≤ 6 changed files and ≤ 40 additions plus deletions in total, measured against the candidate's automatically derived merge base with trusted upstream `master` as specified in Architecture §2.
> - New fork-only paths are allowed only by the fixed list in Architecture §2. That inventory has no aggregate line cap. Privacy, per-commit limits and review apply to every change. Changes to the hooks, allowlist, canonical upstream or budget require architecture committee approval.

## Replacement for the Architecture §2 budget paragraph

> **Budget gate (local hooks and CI).** Resolve the trusted canonical `recloudstream/cloudstream` `master` tip to one SHA per run. CI fetches it using trusted configuration. Compute the unique `git merge-base --all <candidate-commit> <upstream-tip>`. For staged checks use `HEAD` as the candidate commit and the index tree as the candidate tree. For commit checks use the candidate commit's tree. Fail closed if history is incomplete, the canonical ref cannot be verified or there is no unique base.
>
> Compare the base tree directly with the candidate tree with rename detection disabled. Count every changed path present in the base, including deletions and mode changes. Only the exact repository paths implementing H1–H6 are permitted. Limit their combined delta to **6 files and 40 additions plus deletions**. A mode-only change counts as one file and zero lines. Reject uncountable hook deltas. Review each hook against its inventory entry.
>
> Inventory candidate paths absent from the base separately. Permit only root `CLAUDE.md`, root `AGENTS.md`, `.github/workflows/tvlink-guardrails.yml`, `tools/**`, `design/**`, `lanlink/**`, and `app/src/{main,test,androidTest}/java/com/lagradost/cloudstream3/tvlink/**` (the braces denote three source sets). Reject every other new path. A move is a deletion plus an addition. The fork-only inventory has no aggregate line cap and remains subject to privacy, per-commit limits and review. Fail on fork-only path collisions with the fetched upstream tip and check the pre-sync fork inventory against the incoming tip before accepting a sync.
