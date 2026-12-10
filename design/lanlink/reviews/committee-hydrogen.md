# Architecture Committee Vote — Gemini 4 Hydrogen

Target: Opus budget & T00-split proposal (`design/lanlink/reviews/t00-opus.md`), `AGENTS.md` §2, `design/lanlink/ARCHITECTURE.md` §2.

---

## 1. Votes

| # | Proposal | Vote | Reason |
|---|---|---|---|
| 1 | Upstream hooks budget (`<= 6` existing-upstream files / `<= 40` lines, `base = merge-base(HEAD, upstream/master)`) | **MODIFY** | Sound core fix for sync drift, but needs three guards: (a) **reject** any new file outside the fork-only allowlist (if you only count files present in `base`, new files in `res/` or `gradle/` go uncounted); (b) **pin the canonical URL** (`https://github.com/recloudstream/cloudstream.git`) and fail closed if `merge-base` is missing/ambiguous (`origin` is currently the only remote in this checkout; no `upstream` remote exists); (c) keep edits restricted to the H1–H6 paths in §2, not arbitrary 6 upstream files. |
| 2 | Fixed allowlist of fork-only NEW paths (`CLAUDE.md`, `AGENTS.md`, `.github/workflows/tvlink-*.yml`, `tools/`, `design/`, `lanlink/`, `app/src/{main,test,androidTest}/java/com/lagradost/cloudstream3/tvlink/`) with no line cap | **MODIFY** | Accept the inventory and no-line-cap rule for the upstream budget, with three constraints: (a) lock workflows to `.github/workflows/tvlink-*.yml` (not arbitrary `<ours>`); (b) keep `CLAUDE.md` frozen (`@AGENTS.md`) and both `AGENTS.md`/`CLAUDE.md` off-limits to Implementer; (c) clarify that "no line cap" means no *fork-total* upstream-budget cap — per-commit size caps (12 paths / 350 lines) still apply. Also require collision checks when `upstream/master` adds any allowlisted path. |
| 3a | Shrink hook: declare `noise-java` inside `:lanlink` (1 line in `app/build.gradle.kts`, no `libs.versions.toml` edit) | **ACCEPT** | `lanlink/build.gradle.kts` can read `libs` (`kotlin-jvm`, `kotlin-serialization`, `junit`, `kotlinx-serialization-json`) without editing `gradle/libs.versions.toml`, and `settings.gradle.kts` already includes `mavenCentral()` and `jitpack.io`. Keeps H2 at 1 line for `:lanlink`. |
| 3b | Shrink hook: store TV Link prefs under `noBackupFilesDir` (no backup XML edits) | **ACCEPT** | `app/src/main/res/xml/backup_descriptor.xml` and `data_extraction_rules.xml` are currently empty upstream; `noBackupFilesDir/tvlink/` (API 21+, `minSdk` 23) avoids touching either XML and keeps TV Link state out of `BackupUtils` and Auto Backup. Sync `ARCHITECTURE.md` §4.2 and §10 to specify file-backed storage rather than `shared_prefs/`. |
| 3c | Shrink hook: no extra debug manifest (drive via `androidTest/.../tvlink/`) | **MODIFY** | Accept dropping `app/src/debug/AndroidManifest.xml`. However, `uiautomator` is **not** in `app/build.gradle.kts` or `gradle/libs.versions.toml` right now (only `androidx.test:core`, `espresso-core`, `ext:junit`, `junit-ktx`, `kotlin-test` are). Either use `InstrumentationRegistry.getInstrumentation().uiAutomation` (0 extra lines) or allow 1 extra `androidTestImplementation` line in H2 (`app/build.gradle.kts` stays 1 file / 2 lines, well under 40). |
| 4 | Split T00 into T00a (hooks + `pre-push`, privacy, budget, minimal CI), T00b (red/green + replay), T00c (flow runner + safety); move Phase-0 flows to Phase 0 feature task | **ACCEPT** | Resolves the 350-line commit-cap conflict (M9), lands pre-push privacy protection first, and avoids writing fake-coupled P0 flow assertions before P0 app surfaces exist. Note: T00a lands before `replay.py` (T00b), so T00a relies on manual Python `unittest` red/green commits + Opus review; in T00b, per-commit affected-module tests + full `./gradlew assemblePrereleaseDebug lint check` on PR HEAD is accepted. |

---

## 2. Gaps Missed by Opus

1. **`uiautomator` missing from `app/build.gradle.kts` / `gradle/libs.versions.toml`:** Verified in both files. Either use framework `UiAutomation` via `androidx.test:core` or budget 1 extra `androidTestImplementation` line in H2.
2. **No `upstream` remote in the repo:** `git remote -v` currently has only `origin` (`https://github.com/recloudstream/cloudstream.git`). `budget.py` and `setup` must resolve/verify the canonical upstream URL (`recloudstream/cloudstream` `master`), not blindly assume a remote named `upstream` exists, and must fail closed on missing/ambiguous `merge-base` (e.g. criss-cross merges or shallow clones).
3. **Sync doc inconsistencies beyond `AGENTS.md` §2 & `ARCHITECTURE.md` §2:**
   - `AGENTS.md` §5 still says `changes outside :lanlink, the tvlink package and design/` — must be updated alongside §2.
   - `AGENTS.md` §4 still says `Local hooks make this impossible` (flagged in M8).
   - `ARCHITECTURE.md` §0 (C1 "pinned base"), §2 table (H2 `2` lines `+ noise-java`), §4.2 (`backup_descriptor`/`data_extraction_rules`), and §10 (`tvlink_prefs`) must be updated in the same doc-fix commit.
4. **Hardcoded stable-package floor for B5:** Beyond `TVLINK_TEST_PACKAGE` and `TVLINK_TV_LAB=1`, `tools/flows/run.py` should unconditionally refuse `pm clear` / `install` / `uninstall` on `com.lagradost.cloudstream3` (stable release) so a misconfigured `TVLINK_TEST_PACKAGE` can never touch daily-driver release data. Also note `install -r` fails if the TV already has `prereleaseDebug` signed with a different debug keystore; B5's no-uninstall rule implies pre-clean mismatch returns unavailable/fail (code 3/1) rather than ever uninstalling.

---

## 3. Exact Replacement Text — `AGENTS.md` §2

```markdown
## 2. Minimal upstream surgery
- Upstream: `recloudstream/cloudstream` (`master`). Prefer `git merge` over rebase for syncs so `merge-base` advances without rewriting history.
- **Fork-only allowlist (new files only; no upstream-budget line cap):**
  - `AGENTS.md` and `CLAUDE.md` (doc/committee-only; `CLAUDE.md` stays a 1-line `@AGENTS.md` pointer)
  - `.github/workflows/tvlink-*.yml`
  - `design/**`
  - `tools/**`
  - `lanlink/**`
  - `app/src/{main,test,androidTest}/java/com/lagradost/cloudstream3/tvlink/**`
  - Any new path outside this allowlist fails unless explicitly added to `design/lanlink/ARCHITECTURE.md` §2 by an architecture-committee decision.
- **Upstream-hook budget (`≤ 6` files / `≤ 40` lines):**
  - Computed against `merge-base(HEAD, upstream/master)` from canonical `recloudstream/cloudstream` `master`.
  - Only the H1–H6 files listed in `design/lanlink/ARCHITECTURE.md` §2 may be modified: one-line calls or a single fenced `// region TvLink` block per file.
- Prefer zero-touch integration (runtime registration, listeners, lifecycle callbacks) over edits. Never reformat, reorder imports or refactor upstream code.
```

---

## 4. Exact Replacement Text — `design/lanlink/ARCHITECTURE.md` §2 Budget Paragraph

```markdown
**Budget gate (CI & hooks):** Compute `base = git merge-base HEAD <upstream/master>` against canonical `recloudstream/cloudstream` `master` (fail closed if missing or ambiguous) and evaluate `git diff --no-renames --numstat <base> HEAD`. Every changed path must satisfy one of two ledgers:
1. **Upstream-hook ledger (`≤ 6` files / `≤ 40` additions+deletions):** paths existing in `<base>` outside the fork-only allowlist. Mode-only changes count as 1 file / 0 lines; binaries, symlinks and gitlinks fail closed. Edits are restricted to H1–H6 above (new paths in upstream trees such as `app/src/main/res/**`, `app/src/debug/**` or `gradle/**` fail unless approved by the architecture committee and counted against this ledger).
2. **Fork-only allowlist (path-gated, no upstream-budget line cap):** `AGENTS.md`, `CLAUDE.md`, `.github/workflows/tvlink-*.yml`, `design/**`, `tools/**`, `lanlink/**`, and `app/src/{main,test,androidTest}/java/com/lagradost/cloudstream3/tvlink/**` (regular files only; per-commit size limits still apply). CI warns/fails if `upstream/master` introduces any colliding path in this allowlist.

H4 is the only hot spot (`GeneratorPlayer` had +189 lines in the last upstream commit) — the port is a self-contained block at file end so conflicts are re-applied mechanically.
```
