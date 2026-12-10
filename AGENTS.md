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

## 4. Workflow
- Design first: `design/lanlink/ARCHITECTURE.md` is the source of truth. Change the doc before changing behaviour.
- Don't start implementation phases until the owner says so.
- Commit only when asked, on a feature branch (not `master`), with small focused commits.
