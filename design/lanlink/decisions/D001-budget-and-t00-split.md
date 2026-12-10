# D001 · Upstream budget model and T00 split

Status: **accepted** by the architecture committee (Opus proposal; Sol and Hydrogen voted).
Inputs: `reviews/t00-opus.md`, `reviews/committee-sol.md`, `reviews/committee-hydrogen.md`.

## Decisions
1. **Two budgets, not one.**
   - *Upstream hooks:* ≤ 6 existing-upstream files / ≤ 40 added+deleted lines, base = `merge-base(HEAD, trusted upstream/master)` computed per run. Fail closed on missing/ambiguous base. Only exact H1–H6 paths allowed.
   - *Fork-only new paths:* fixed allowlist, no aggregate line cap: root `CLAUDE.md`, `AGENTS.md`, `.github/workflows/tvlink-guardrails.yml`, `tools/**`, `design/**`, `lanlink/**`, `app/src/{main,test,androidTest}/java/com/lagradost/cloudstream3/tvlink/**`. Privacy, per-commit caps and review still apply. Path collision with upstream fails. Any other new path is rejected.
   - Changing hooks, allowlist, canonical upstream or budget needs committee approval.
2. **Shrink hooks.** noise-java is declared inside `:lanlink` (app adds only `implementation(project(":lanlink"))`). TV Link state lives under `noBackupFilesDir/tvlink/` (no backup XML edits). No debug manifest; UI driving via existing instrumentation/UiAutomator from the allowlisted androidTest package (one `androidTestImplementation` line allowed in the H2 file if needed).
3. **Split T00:**
   - **T00a** hooks incl. pre-push, privacy scan, budget gate, minimal trusted CI. Manual red/green + Opus review until T00b exists.
   - **T00b** red/green replay (isolated checkouts, same behavioural test).
   - **T00c** device flow runner + safety: verify device identity and actual package, refuse `com.lagradost.cloudstream3` and any pre-existing install, mutate only a dedicated disposable test install/profile, leases/recovery, fake-driver tests first.
   - Phase 0 product flows move to the Phase 0 feature task.
4. **Also required (Opus/Hydrogen/Sol gaps):** sync merges get their own rule (classify each commit against upstream ancestry, skip commits reachable from trusted upstream); pre-push checks every outgoing ref; `fix:`/`feat:` need red test, `refactor/chore/docs/test` get proportionate rules; allow `0.0.0.0`, `127.0.0.1`, `::1`, `localhost`, noreply emails and the Co-Authored-By trailer; block `adbkey`, adb backups, Gradle test reports with hostnames, `/Users/`, `/root/`; role separation is enforced by agent tool permissions, not commit signing — AGENTS.md must not overclaim; no org-only GitHub features.
5. **Doc sync** in the same doc commit: AGENTS.md §2/§4/§5, ARCHITECTURE §0, §2 table, §4.2, §10.

## Open for the owner
- `origin` currently points at upstream; owner must point it at the public fork and add an `upstream` remote.
