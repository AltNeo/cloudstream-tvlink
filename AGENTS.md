# Agent rules (fork: TV Link)

This fork is published on a **public** branch. Rules for any agent (or human) working in this repo:

## 1. Nothing local or device-specific gets committed — ever
- No real IPs, hostnames, machine names, MAC addresses, ADB serials, usernames, home paths, emails or account IDs in code, docs, tests, mockups or commit messages.
  - Placeholders only: `192.0.2.x` / `198.51.100.x` (RFC 5737), `tv.example`, `Living Room TV`, `Pixel 9`.
- No local config or secrets: `local.properties`, keystores, signing configs, `google-services.json`, `.env*`, `.claude/`, IDE state, logs, screenshots of real devices, captured traffic, pairing keys or exported backups.
- Local-only ignores go in `.git/info/exclude`. Don't edit the upstream `.gitignore` (see rule 2).
- Before every commit: `git diff --cached` and grep for private IPs/hostnames/paths. If unsure, leave it out and ask.

## 2. Minimal upstream surgery
- Upstream: `recloudstream/cloudstream` (`master`). We rebase/merge it regularly, so conflicts must stay tiny.
- New code lives in the `:lanlink` module and `app/src/main/java/com/lagradost/cloudstream3/tvlink/`. Design docs live in `design/`.
- Edits to upstream files are limited to the hook list in `design/lanlink/ARCHITECTURE.md` §2: one-line calls or a single fenced `// region TvLink` block per file. Budget: ≤ 6 upstream files / ≤ 40 lines.
- Prefer zero-touch integration (runtime registration, listeners, lifecycle callbacks) over edits. Never reformat, reorder imports or refactor upstream code.

## 3. Follow upstream conventions
- `COMPOSE.md`: MVI, Compose UI, KMP-compatible libraries.
- `AI-POLICY.md`: disclose AI usage in PRs, test before PRs, be able to explain every change.
- minSdk 23 / targetSdk 36: no APIs or deps that break old Android TV boxes.

## 4. Roles & pipeline (enforced by tooling, not by prompts)
| Role | Model | Does | Never does |
|---|---|---|---|
| Orchestrator | Claude (Sonnet) | Plans, writes task specs in `design/`, dispatches, runs read-only verification, merges docs | Writes or edits code/tests/build files. Local hooks make this impossible |
| Decider / spec author | GPT-6.2-Sol | Task specs, test plans, decisions | Ships its own decisions unreviewed |
| Adversarial reviewer | Claude Opus | Attacks every Sol decision and every diff before merge | Implements |
| Architecture committee | Gemini Hydrogen + GPT-6.2-Sol + Claude Opus | Any change to `ARCHITECTURE.md` decisions | |
| Implementer | GPT-6-Luna | TDD implementation of an approved task spec | Changes the spec, skips tests |

Per-task pipeline: **Sol spec + test plan → Opus attack → fixes → Luna red commit (failing tests) → Luna green commit → Opus diff review → user-flow verification on device → merge.**

## 5. Engineering rules
- **TDD:** a failing test is committed before the code that fixes it. Production code with no accompanying test change is rejected.
- **Regression:** every bug or failed check gets a code-backed test (unit, JVM property test, or scripted user-flow) in the same or an earlier commit. No "fixed it manually".
- **Atomic commits:** one logical change per commit, builds and tests pass at every commit, conventional prefix (`feat:`, `fix:`, `test:`, `refactor:`, `docs:`, `chore:`).
- **User flows, not just features:** each feature ships with a scripted end-to-end flow (pair → send → control → resume → sync …) run against an Android emulator (phone) and a real TV box. Device addresses and serials come from untracked local config / environment, never from the repo.
- **Upstream budget:** CI/tooling fails if changes outside `:lanlink`, the `tvlink` package and `design/` exceed the hook budget (§2 of the architecture doc).

## 6. Workflow
- Design first: `design/lanlink/ARCHITECTURE.md` is the source of truth. Change the doc before changing behaviour.
- Don't start implementation phases until the owner says so.
- Commit only when asked, on a feature branch (not `master`), with small focused commits.
