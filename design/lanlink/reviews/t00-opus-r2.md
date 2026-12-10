# T00a/b/c — Adversarial review, round 2 (Claude Opus)

Targets: `tasks/T00a-hooks-privacy-budget.md`, `tasks/T00b-redgreen-replay.md`, `tasks/T00c-device-flow-runner.md` (Sol). Checked against D001 (accepted, not relitigated), the round 1 review `reviews/t00-opus.md`, the working-tree diff of `AGENTS.md` and `ARCHITECTURE.md` §0/§2/§4.2/§10/§13/§15, fork history `4e4ab084..HEAD`, `app/build.gradle.kts`, `settings.gradle.kts` and `gradle/libs.versions.toml`.

## Round 1 closure

| R1 | Status | Evidence / residue |
|---|---|---|
| B1 frozen pin | **Fixed** | Derived `merge-base --all` against a pinned canonical tip, fail closed (ARCH §2, T00a contract). |
| B2 unsatisfiable budget | **Fixed** | Two ledgers. H2 shrunk to 1–2 lines. No backup XML (§4.2/§10). Fork-only allowlist covers test and androidTest. The catalog already has `kotlin-jvm` and `android-multiplatform-library`, so `:lanlink` needs no 7th hook. Import lines in H3–H5 still need to be counted (m-1). |
| B3 upstream/merge commits | **Fixed, with one ambiguity** | Upstream-reachable commits are excluded and the sync-merge shape is defined. The sync size rule is ambiguous (M3). |
| B4 pre-publication gate | **Fixed** | Pre-push covers all refs, history and destination, and only the owner pushes. There is still no override for leak remediation (M4). |
| B5 owner TV data | **Fixed** | Stable and pre-existing packages are hard-denied, with no uninstall fallback and a lab triple gate. How the disposable package is produced is unstated (m-6). |
| M1 prefix matrix | Fixed | T00b table. |
| M2 reflection/existence | Fixed in T00b | Not applied to T00a's own red commits (m-2). |
| M3 allowlisted literals | Fixed | — |
| M4 runtime terms/metadata | **Fixed, but new contradiction** | See M5. |
| M5 artifacts | Fixed | — |
| M6 recovery/identity/lease | Fixed | — |
| M7 trusted CI | **Partly** | The policy job is trusted. The replay job can be neutered by the PR itself (M2). The Opus approval has no representation on GitHub (M6). |
| M8 signer roles | Fixed | AGENTS §4 no longer overclaims. |
| M9 split | Fixed | Some rows are still clearly oversized (M7). |
| m3 task-spec link | **Open** | T00b's "reviewed task scope" has no machine source. |
| m5 local `--explain` | **Open** | "Never print values, paths" also applies locally, so leaks can't be located and the user is pushed toward `--no-verify`. |
| m11 TV wake / stay-awake | **Open** | Not covered in T00c. |
| m1, m2, m4, m6–m10 | Fixed or moot | — |

No private data found in AGENTS.md, ARCHITECTURE.md, D001, the tasks or the reviews: placeholders only. Fork commits use GitHub noreply author and committer emails.

---

## BLOCKER

### B1 Bootstrap sequence is undefined, so T00a can't publish itself or the existing history
- **Spec:** T00a contract ¶3 ("new branches use the owner-enrolled, previously audited fork boundary … otherwise inspect the entire reachable fork history") and ¶5 ("approve the exact bootstrap SHA"). D001 §5 ("same doc commit"). D001 open item (`origin` = upstream).
- **Scenario:**
  1. `lan-mobile-control` hasn't been published yet. Its first push walks the whole fork history:
     - `2cec40e7` and `f7f4f22a` have no conventional prefix.
     - `f7f4f22a` is 13 files / 1481 lines.
     - The pending D001 doc sync is about 520 lines (465 new and 54 changed).

     All of these fail commit-msg/size, so the push is refused.
  2. The only escape is "enrolled boundary". That skips those commits entirely, so the legacy history is **never privacy-scanned before its first public push**.
  3. Row 1 green (`setup`) installs a pre-push shim before `check.py` has a pre-push mode (row 7). Fail-closed then blocks every push of `tvlink/T00a` until row 7.
  4. The first PR into `lan-mobile-control` has no base workflow, because `pull_request_target` reads the base. If the required check is configured early it never reports, and the merge deadlocks.
  5. No step requires fixing `origin` before `setup`.
- **Fix:** Add a numbered §Bootstrap to T00a:
  - (0) The owner repoints `origin` to the fork and adds `upstream`.
  - (1) Commit the D001 doc sync as ≤350-line `docs:` commits, or record it as pre-boundary.
  - (2) Hooks: `setup` installs a hook only when its `check.py` mode exists, or the shim exits 0 with a warning when a subcommand is missing, but only while `tools/guardrails/BOOTSTRAP` exists.
  - (3) Add `check.py legacy <boundary>`: the full privacy scan (content, messages, metadata, local terms) over pre-boundary history, without shape, size or TDD rules. It must pass before the boundary is enrolled.
  - (4) The owner pushes the bootstrap SHA with protection off.
  - (5) Enable protection and required checks, delete `BOOTSTRAP`, and enroll the boundary.
  - Add tests `setup_partial_bootstrap_shims` and `legacy_scan_privacy_only`, plus acceptance "first publication of pre-boundary history is privacy-scanned".

---

## MAJOR

### M1 T00b replay judges its own bootstrap commits (circular)
- **Spec:** T00b Replay ¶2 (`replay.py range <protected-boundary> <head>`) and ¶3 ("Require its check … During bootstrap use recorded manual red/green").
- **Scenario:** The T00b PR adds the replay job to `tvlink-guardrails.yml`. `pull_request` runs the **PR's** workflow and the PR's `replay.py` over the PR range. Row 1/2 red commits predate `expected-failures.json` and the `TVLINK-RED` skips, so they are rejected as `tdd_missing_red_parent` / `tdd_unregistered_skip`. T00b can't pass its own required check. "Manual during bootstrap" has no switch.
- **Fix:** Run replay only when the **base** contains `tools/guardrails/replay.py`. Otherwise report `neutral` with a "bootstrap, manual evidence" summary, and the owner and Opus attach manual evidence. Add `tdd_replay_absent_on_base_skips`.

### M2 A candidate PR can neuter the required replay check
- **Spec:** T00b ¶3 ("separate unprivileged `pull_request` job"). ARCH §2 allows exactly one workflow file.
- **Scenario:** Both jobs must live in `.github/workflows/tvlink-guardrails.yml`. A `pull_request` job runs the PR's copy of that file. Luna edits the replay step to `true`, or edits `replay.py` / `expected-failures.json` handling. The replay check goes green and the TDD gate is reduced to reviewer attention alone. The trusted job "never runs candidate code" but also doesn't inspect these paths.
- **Fix:** The trusted `pull_request_target` job fails when the candidate changes `.github/workflows/tvlink-guardrails.yml` or `tools/guardrails/**`, unless the PR carries the T00-series task trailer (m-3). The replay job also checks out **base** `tools/guardrails/` into a separate directory and runs that checker against the candidate tree. Add `ci_policy_flags_workflow_or_checker_change` and `replay_uses_base_checker`.

### M3 Sync-merge size rule is ambiguous; the natural reading makes every sync fail
- **Spec:** T00a contract ¶2 ("Check size against the incoming upstream parent for fork changes").
- **Scenario:** Luna reads this as `diff(upstream_parent, merge)` limited to fork paths. That diff is the **entire** fork delta (`:lanlink`, tools, design: thousands of lines), so it exceeds 350 lines and every sync after month 1 fails.
- **Fix:** Define merge size as the evil-merge content only: lines in the merge that appear in neither parent (`git diff-tree --cc`, or `diff(first_parent, merge)` minus `diff(merge_base, upstream_parent)` per path). That evil content gets the 12/350 cap and full privacy. Add `merge_size_counts_resolution_only` and `merge_clean_sync_large_fork_passes`.

### M4 FF-only pre-push + merge-only policy + "up-to-date PR required" deadlock
- **Spec:** T00a ¶3 ("Refuse … non-fast-forward updates") and ¶5 ("up-to-date PR required … Other fork merges are rejected"). B4 incident path ("rewrite affected history").
- **Scenario:**
  - Task A merges and task B's PR is now behind. "Update branch" (merging base into head) is a fork merge, so it's rejected. Rebasing needs a force-push, which pre-push refuses. B can never merge.
  - The leak-remediation path ("rewrite history") is also impossible through the hooks.
- **Fix:** Allow non-FF pushes to `tvlink/*` only, with a full rescan of the new range, and keep the protected branch FF-only. Alternatively, allow a "base-update merge": first parent = the PR branch, second parent reachable from the protected tip, subject `chore: update from lan-mobile-control`, with a size check on evil content only (M3).
  - Add an owner-only `--remediate` mode with a typed confirmation that permits a forced update after a full scan of the replacement history.
  - Add tests `prepush_task_branch_rebase_rescanned`, `merge_base_update_allowed` and `prepush_protected_non_ff_refused`.

### M5 The local-terms "Git display name" matches every commit's author metadata
- **Spec:** T00a Privacy ("Include … author/committer metadata"). Local terms ("Augment … Git display name").
- **Scenario:** The owner's display name is a local term, and author/committer name is scanned, so every commit is rejected, including all bootstrap commits. Luna has to pick between "block everything" and a silent exemption.
- **Fix:** Match the display name only in content and message bodies. Ident **name** fields get a separate rule: equal to the owner-enrolled public display name, or a bot name. Emails stay noreply-only. Add `meta_display_name_in_ident_allowed` and `display_name_in_content_blocked`.

### M6 "Independent Opus approval of final head" can't be expressed on a single-account personal repo
- **Spec:** T00a contract ¶5 ("required policy checks, independent Opus approval of final head").
- **Scenario:** The owner is the only GitHub account and opens every PR. GitHub forbids self-approval, so "Require approvals ≥1" can never be satisfied without an admin bypass, and an admin bypass also bypasses required checks. With approvals at 0, nothing ties Opus's review to the head SHA.
- **Fix:** Set required approvals to 0. The trusted job requires a label `opus-approved` and strips it on every `synchronize`, so a new push invalidates the approval. The PR body carries `Opus-Review: design/lanlink/reviews/<task>-diff.md`, and the trusted job verifies that file exists on head. Add `ci_approval_label_reset_on_push`.

### M7 Several rows are clearly over 350 lines, and the guidance to split them is left to Luna
- **Spec:** T00a table rows 3, 6, 7 and 8. T00a/b/c headers ("Split oversized rows before committing").
- **Scenario (estimates, green only):**
  - Row 3, path and blob checks: about 30 path rules plus 6 signature families plus rename/copy endpoint inspection, ~400.
  - Row 6, range and sync merges: traversal, two-parent validation, conflict smuggle, presync collision, message/size, ~450.
  - Row 7, pre-push: ref-record parsing, destination allowlist, boundary, history walk, ref types, ~350.
  - Row 8, trusted workflow: YAML plus PR-envelope verification plus title/body scan, ~300+.
  - T00c row 1: dispatch, config parser, JSONL schema, precedence and fake driver, ~400.

  The splitting is unplanned. AGENTS §4 forbids Luna from changing the spec, so mid-task splits are spec changes made by the implementer.
- **Fix:** Sol pre-splits now and lists the test IDs per sub-row:
  - row 3 → paths | blob signatures | rename/copy
  - row 6 → traversal and message | sync merge
  - row 7 → ref parsing and destination | history walk
  - row 8 → workflow | envelope and title/body
  - T00c row 1 → CLI and config | result schema and fake driver

  Add a size estimate per row. If a green commit still overflows, Luna stops and asks, instead of splitting on her own.

### M8 The checker flags its own source and tests (self-scan circularity)
- **Spec:** T00a Privacy (signatures, IP blocks). Contract ¶3 ("Check historical content").
- **Scenario:** Pre-push and CI scan all fork history with the final checker. The checker's own signature tables contain literal key headers, keystore magic, `password=`-style labels and PSK URL shapes. Its IP logic may hardcode private CIDRs. Its tests need RFC 1918 and MAC samples, and the `tvlink-privacy-allow` pragma is restricted to `src/test`/`src/jvmTest`, not `tools/`. Rows 2–4 then fail at push.
- **Fix:**
  - Write signatures so that they cannot match their own source text: split literals, or use regexes whose source doesn't self-match.
  - Use stdlib `ipaddress` predicates instead of CIDR literals.
  - Tests generate samples at runtime (already required).
  - Add test `selfscan_tools_tree_clean`, which runs `range` over the whole T00a history in a fixture clone.

---

## MINOR

| # | Spec | Issue | Fix |
|---|---|---|---|
| m-1 | ARCH §2 H3–H5 | `TvLink.attach`, `PlayerRemotePort` and `TvLinkSettingsActivity` each need an import line, so +3 beyond the table (about 35 of 40). | Use FQNs at the call sites, or add the import lines to the table's line counts. |
| m-2 | T00a red rows | With no modules yet, Python reds fail with `ModuleNotFoundError`, which is the existence failure that T00b bans. | Apply T00b's stub rule: the red commit adds module stubs that `raise NotImplementedError("TVLINK-RED:<id>")`. |
| m-3 | T00b Evidence ¶1 | "Reviewed task scope" has no machine source (R1 m3 is still open). | Require a `TvLink-Task: T00a` trailer whose spec on base is `Status: approved`, with scope globs listed in the spec header. |
| m-4 | T00a Privacy IDs | A Linux home-path rule on `/home/<x>` hits upstream paths such as `…/cloudstream3/ui/home/HomeViewModel.kt`, which are already cited in `reviews/hydrogen.md`. | Anchor to the start, whitespace, a quote or `file://`. Add test `privacy_home_path_anchored`. |
| m-5 | T00a Local terms | Casefolded **substring** matching of short hostnames/logins hits common words (e.g. a 4-letter host inside an English word). That leads to bypass pressure. | Match on token boundaries with a minimum length of 5 for substring mode. Add test `local_terms_token_boundary`. |
| m-6 | T00c ¶3 | Where the disposable package comes from isn't stated. Existing variants `.debug` / `.prerelease.debug` work only if they're absent before the run. A manual Studio install makes the package "pre-existing" forever, so it's refused. | Name the variant in config docs. Add a `status` command that explains the refusal, plus an owner-side manual-uninstall instruction (no auto-adopt). |
| m-7 | T00a ¶2/ARCH §2 | Where the local upstream tip comes from is unstated. Pre-commit with network fetches is slow and flaky offline. | Locally, use `refs/remotes/upstream/master` only if `remote.upstream.url` is canonical, with no network in pre-commit/commit-msg. Pre-push fetches. |
| m-8 | T00a Privacy | A nested `.gitattributes` under `lanlink/**` or `tools/**` (allowlisted) can set `-diff`/`binary`/`filter`, which changes the text or numstat that git reports. | Use `--text --no-textconv --no-ext-diff` and a raw-blob line count. Reject new `.gitattributes` in fork paths. Add `gitattributes_cannot_hide_content`. |
| m-9 | ARCH §2 collisions | Upstream adding its own `AGENTS.md`/`CLAUDE.md` is plausible and now hard-fails every sync, with committee latency. | Pre-approve a fallback in D001's spirit: move the fork rules to `design/lanlink/AGENTS.md`, and make the root file the upstream version. |
| m-10 | T00a ¶5, T00b ¶3 | The allowlist has exactly one workflow file, but the trusted and unprivileged jobs aren't stated to share it. | State: one file, `on: [pull_request_target, pull_request, push]`, jobs gated on `github.event_name`. |
| m-11 | T00a Codes | R1 m5 is still open: "never print values, paths" locally leaves the owner unable to find a leak. | Add `--explain` (local TTY only, path:line, value masked). CI never uses it. |
| m-12 | T00c | R1 m11 is still open: screensaver/CEC standby flakes, and stay-awake/animation scales aren't journaled. | Preflight sends `KEYCODE_WAKEUP`. Record and restore those settings via the journal. Add `flow_wake_and_restore_settings`. |
| m-13 | AGENTS §5 vs T00a | AGENTS says red suites skip only registered assertions, but T00a has no registry, so its red commits leave failing suites. | Add to AGENTS §5: "T00a red commits may fail suites; manual evidence recorded in the PR." |
| m-14 | AGENTS §4 | "Agent tool permissions enforce write scopes": no deliverable or doc says where they live (they're untracked, owner-maintained). | Add: "configured locally by the owner, untracked; not verifiable by CI." |

---

## Verdict: **APPROVE-WITH-FIXES**

The D001 model is implemented faithfully, all five R1 blockers are fixed in substance, and there are no privacy leaks. Before Luna starts:
- Fix B1: write the bootstrap runbook and the legacy privacy scan.
- Fix M1–M8, at least as spec text plus named tests.
- Have Sol re-issue T00a/T00b with the pre-split rows.

MINORs can land during implementation. No re-review is needed beyond Opus spot-checking the B1/M1–M8 deltas.
