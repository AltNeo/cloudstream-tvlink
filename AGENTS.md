# Agent rules (fork: TV Link)

This fork is published on a **public** branch. Rules for any agent (or human) working in this repo:

## 1. Nothing local or device-specific gets committed — ever
- No real IPs, hostnames, machine names, MAC addresses, ADB serials, usernames, home paths, emails or account IDs in code, docs, tests, mockups or commit messages.
  - Placeholders only: `192.0.2.x` / `198.51.100.x` (RFC 5737), `tv.example`, `Living Room TV`, `Pixel 9`.
- No local config or secrets: `local.properties`, keystores, signing configs, `google-services.json`, `.env*`, `.claude/`, IDE state, logs, screenshots of real devices, captured traffic, pairing keys or exported backups.
- Local-only ignores go in `.git/info/exclude`. Don't edit the upstream `.gitignore` (see rule 2).
- Before every commit: `git diff --cached` and grep for private IPs/hostnames/paths. If unsure, leave it out and ask.

## 2. Minimal upstream surgery
- Upstream: `recloudstream/cloudstream` (`master`). Prefer history-preserving merges for upstream syncs.
- New code lives in the `:lanlink` module and `app/src/main/java/com/lagradost/cloudstream3/tvlink/`. Design docs live in `design/`.
- Only the exact H1–H6 paths and edits in `design/lanlink/ARCHITECTURE.md` §2 are allowed. The hook budget is ≤ 6 existing-upstream files and ≤ 40 additions plus deletions against the unique merge base with trusted canonical upstream `master`.
- New fork-only paths must match the §2 allowlist. Privacy, per-commit limits and review still apply. Upstream collisions fail. Changes to the hooks, allowlist, canonical upstream or budget require committee approval.
- Prefer zero-touch integration (runtime registration, listeners, lifecycle callbacks) over edits. Never reformat, reorder imports or refactor upstream code.

## 3. Follow upstream conventions
- `COMPOSE.md`: MVI, Compose UI, KMP-compatible libraries.
- `AI-POLICY.md`: disclose AI usage in PRs, test before PRs, be able to explain every change.
- minSdk 23 / targetSdk 36: no APIs or deps that break old Android TV boxes.

## 4. Roles & pipeline
| Role | Model | Does | Never does |
|---|---|---|---|
| Orchestrator | Claude (Opus) | Plans, decides, dispatches Sol, and runs read-only verification | Writes or edits code/tests/build files. |
| Gatekeeper / QC | GPT-6.2-Sol | Writes task specs, test plans, interface signatures, minimal `NotImplementedError` stubs and failing unit or instrumentation tests. Dispatches workers and verifies tests, privacy, hook budget and commit limits for every diff. | Writes production code |
| Adversarial reviewer | Claude Opus | Attacks every Sol decision and every diff before merge | Implements |
| Architecture committee | Gemini Hydrogen + GPT-6.2-Sol + Claude Opus | Any change to `ARCHITECTURE.md` decisions | |
| Implementer | DeepSeek Smart | Implements approved specs in green commits. | Changes the spec or behavioral assertions |

The owner configures agent write scopes locally in untracked permissions. CI validates repository policy. Opus reviews the final diff, and the owner records exact-head approval as specified in T00a. Local role checks are advisory. Only the owner holds push credentials.

Per-task pipeline: **Sol spec and test plan → [Opus review where required by D006] → Sol red commit → [Opus red review where required by D006] → DeepSeek green commit → Sol QC → [Opus final diff review where required by D006] → device verification where applicable → merge.** Opus reviews are sparse per [D006](design/lanlink/decisions/D006-sparse-opus-review.md): only security-critical code (red and final diff), architecture/decision changes, the end-of-stage final diff, and 3-strike or suspected test-weakening escalations; other slices use Gatekeeper/QC only.

Dispatch DeepSeek via Paseo using `pi/deepseek-scheduled/deepseek-smart` with high thinking. Keep one worker active when eligible work is available and use up to three for independent tasks. Return rejected diffs with specific reasons. Dispatch the adversarial reviewer via Paseo using `claude/claude-opus-5-5` with low thinking.

Record each bug or instance of bad agent behavior in a numbered file under `design/lanlink/incidents/`. Close it only after verifying a Sol-authored regression test, a lint or Detekt rule, or a runtime assertion. Add a one-line entry identifying the guard in `design/lanlink/INVARIANTS.md`.

After three failed attempts on the same test, QC, review or device gate, freeze the task and escalate to the owner. Record the gate, each attempt and error, and the suspected cause in a short numbered incident.

Before dispatching green work, make worker test directories read-only with `chmod a-w` and tell the worker that tests and Sol-owned interfaces are protected. Enforce the boundary in pre-commit or CI by rejecting green commits that touch protected test or interface paths.

QC rejects hardcoded results or special cases aimed at test inputs. Record an incident when found. Reject any assertion weakening immediately and record an incident.

A DeepSeek worker verifies each feature with the phone AVD on the emulation host and the real TV. If DeepSeek cannot start on that host, use the owner-approved Luna fallback in D004 for device checks only. Read the TV selector from `TVLINK_TV_SERIAL` or local config. Use `uiautomator dump` to locate UI elements and drive visible controls with `input tap` and `input keyevent`. Take screenshots at outcome checkpoints. Keep reports and screenshots local.

Verify manual-address pairing first. For QR pairing, capture the TV screen with `adb -s "$TVLINK_TV_SERIAL" exec-out screencap -p > tv.png` in local storage, feed it into the emulator virtual scene or a virtual camera, and scan through the phone UI. If camera injection is infeasible, record the QR result as a gap in the local report. A failed flow starts the incident, guard and fix loop.

## 5. Engineering rules
- **TDD:** `feat:` and `fix:` require a committed behavioral red test before the green fix or implementation. Behavior-changing tooling follows the same rule. Other prefixes follow the T00b path and evidence rules. Every product regression gets an executable test.
- **Atomic commits:** one logical change, ≤ 12 paths and ≤ 350 additions plus deletions, conventional prefix. Run the affected suites and dependents per commit, with only registered red assertions skipped in the normal red suite. Replay those assertions on red and green. Run `./gradlew assemblePrereleaseDebug lint check` on the final head. During T00a and replay bootstrap, red commits may fail the named tests in the affected suites. Record those failures and the green results as manual PR evidence, or in the exact-SHA audit for the first publication.
- **User flows:** product features ship with scripted end-to-end verification on a phone emulator and a real TV. Device selectors come from local config or the environment. T00 ships host-tested tooling. Phase 0 product flows and the separate API 23 check belong to the Phase 0 feature task.
- **Publication:** run pre-push checks on every outgoing ref and newly published fork commit before the owner pushes. CI checks the same portable policy after publication. Apply the two ledgers in Architecture §2. Syncs classify each commit by its own upstream ancestry and skip only commits reachable from the trusted upstream snapshot. Follow T00a for first publication, task-branch rebases and exact-lease remediation.

## 6. Workflow
- Design first: `design/lanlink/ARCHITECTURE.md` is the source of truth. Change the doc before changing behaviour.
- Don't start implementation phases until the owner says so.
- Commit only when asked, on a feature branch (not `master`), with small focused commits.
