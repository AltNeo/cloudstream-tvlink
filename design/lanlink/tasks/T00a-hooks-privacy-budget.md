# T00a · Hooks, privacy and budget

Status: approved

Scope: `tools/githooks/**`, `tools/guardrails/**`, `.github/workflows/tvlink-guardrails.yml`, `design/lanlink/**`, `AGENTS.md`

Land first under [D001](../decisions/D001-budget-and-t00-split.md). Owner authorizes work after Opus spec review. Luna records manual red/green results. Opus reviews each final diff.

## Bootstrap

1. Owner sets `origin` to the public fork, adds canonical `upstream`, fetches and verifies both URLs. Enroll the allowed fork URL, local private terms and public Git ident names in Git-private config. Configure public noreply identities. Keep `.claude/` and its hooks local via `.git/info/exclude`. Claude-provider reviewer agents inherit project hooks. Configure those agents for read-only operations and docs-only writes. Review inherited hooks locally for compatibility with those permissions.
2. Use D001 doc-sync commit `cbc7145bc9c99f11353058670aa4f474961c5bde` as the exact legacy boundary. Every later fork docs commit, including the R3 review and its fixes, is post-boundary and must meet the conventional prefix and 12-path/350-line cap. Record the boundary and bootstrap evidence privately. The owner records T00a spec approval before the first implementation commit. Apply normal rules to all later commits. Keep T00a development local until publication gates are ready.
3. In explicit owner-enabled local bootstrap mode, setup installs each executable shim only after its checker mode exists. Enable pre-commit after `staged`, then commit-msg after `message`, then pre-push after `pre-push`. Rerun setup as modes land. Missing modes for already-installed shims fail closed. Normal setup requires all modes. Keep red stubs reachable only through registered test entry points until the green commit wires them into production dispatch. Installed shims continue to check the index, message and push with the last green behavior present in the checkout. The red suite exercises the new path directly or through disposable fixtures. Registered red commits use normal hooks without bypass.
4. Before enrolling that boundary, run `check.py legacy <boundary>` with the final checker and local terms. Scan the full fork history reachable from it, excluding only canonical-upstream-reachable commits. For each reachable fork commit, scan all recorded paths, full raw blobs, the full commit message and author/committer idents, including material later removed or changed. This is a full historical scan. Legacy prefix, size, budget and TDD failures do not disqualify those commits from enrollment. Privacy failures block publication until fixed throughout the history and the replacement boundary passes. Record the passing SHA locally.
5. Before seeding the workflow, the owner sets the repository default workflow token to read-only and disables upstream PR and PR-comment workflows in GitHub Actions settings, including `instrumented-tests.yml`. Provision a dedicated GitHub App installed on this fork with commit-status write access and a GitHub Environment restricted to the protected `lan-mobile-control` deployment branch. Store the App private key in that Environment. Use explicit least-privilege workflow token permissions.
6. Run normal pre-push checks explicitly over the exact bootstrap head and all outgoing refs, including historical privacy and the final ledgers. Owner and Opus review that exact SHA, manual red/green evidence and workflow replacement tests. With protection temporarily absent, the owner creates `lan-mobile-control` at that SHA using the installed hook. Publish only that ref. This seeds the base workflow before any PR depends on it.
7. Disable local bootstrap mode, rerun full setup and enable protection on the seeded branch. Open a compliant verification PR and confirm the trusted workflow posts policy and Opus statuses on its head. Make both statuses required and pin each to the dedicated App before admitting regular PRs. During setup the owner keeps the branch closed to other writes and merges. Replay activation follows T00b.

## Contract

- `tools/githooks/setup` installs checkout hooks idempotently and refuses conflicting config. Support Linux/macOS with Git and Python 3.11+. Store local enrollment in Git's private info directory with mode 0600. Pre-commit checks the index. Commit-msg checks the whole message and commit shape. Use NUL-delimited Git plumbing, raw blobs and argv subprocesses. Reject an unmerged index. Read policy inputs from the index or trusted config.
- `tools/guardrails/check.py` provides `staged`, `message <file>`, `commit <sha>`, `range <boundary> <head>`, `legacy <boundary>`, `preflight <head>` and `pre-push`. Shared `budget.py` applies Architecture §2 to the index, each post-boundary fork commit and the final tree. Pin one full canonical upstream snapshot per run. Offline hooks use `refs/remotes/upstream/master` only with the canonical remote URL configured. Pre-push and CI fetch directly from canonical upstream. Fail closed on missing history or ambiguous ancestry.
- Permit a two-parent sync with fork first parent and canonical-upstream second parent, subject `chore: sync upstream <short-sha>` matching the second parent. Check the message, final ledgers and pre-sync collision inventory. For the 12-path/350-line cap, diff the deterministic automatic merge tree from the exact two parents against the recorded merge tree. Use Git's merge-tree result, including its conflict-marker blobs when present, with Git 2.38 or newer and isolated merge config. CI pins its Git version and is authoritative. A supported local version that differs from CI's pin warns and still runs the checks. Conflict resolution counts changes to those blobs. Unavailable or uncountable baselines fail closed. A clean automatic merge costs zero. For privacy, compare the automatic merge tree to the recorded merge tree by path and scan the full final blob at every changed path that survives, along with its path and type. Apply the removal rule below. Count all moves as delete/add. If a hook conflict would exceed the cap, remove the affected hook in a small reviewed commit, perform the clean sync, then reapply the allowed hook in a small reviewed commit. Verify both Architecture §2 ledgers at each step.
- Pre-push reads all Git ref records and permits enrolled destinations and branch refs only. Scan both ref names. For fast-forward updates inspect every newly reachable fork commit. For new branches and rewritten `tvlink/*` branches rescan the full post-boundary range from the audited boundary. If it is absent from the ancestry, check the whole reachable fork range under full rules. Refuse missing objects, deletions and non-fast-forward protected updates. Check historical content and the final fork delta with local terms. Use a fresh Opus approval after rebasing a task branch onto the protected tip.
- For exposure, rotate secrets and request cache removal. The owner may temporarily permit an exact protected-branch replacement under explicit local `--remediate` with typed confirmation. Bind authorization to destination, protected ref, expected remote old SHA and replacement SHA. Use a force-with-lease against that old SHA. Rescan the full replacement history for privacy and rerun normal post-boundary checks, reauditing any replacement legacy boundary and obtaining Opus review before the push. Keep other writes disabled and restore protection immediately after verifying the remote tip.
- Check conventional prefix, optional lowercase scope and nonblank summary. General cap is 12 paths and 350 added plus deleted lines. T00b adds evidence rules. Signing, per-worktree role isolation and size-override approval remain deferred.
- Use one workflow, `.github/workflows/tvlink-guardrails.yml`. Trusted policy runs on `pull_request_target` for open, reopen, synchronize and label/unlabel events. Read candidate objects and PR metadata as data with the protected base checker. Scan PR title/body. Refuse workflow or `tools/guardrails/**` changes unless the trusted base has an approved T00 task covering those paths and the head has current Opus approval. Implement the base-spec trailer and scope gate in T00a using T00b’s Evidence rules. Restrict protected-tool exceptions to the enumerated T00a, T00b and T00c task IDs. Run no candidate code in policy or status publication. On protected pushes, audit before/head with the previously trusted policy when available.
- Protect `lan-mobile-control` with required head statuses, up-to-date PRs from `tvlink/<task>`, no direct or force pushes, and history-preserving PR merges. Verify the platform merge envelope against trusted PR metadata and require its tree to equal the approved head. Check its message and final tree. Apply commit size limits to enclosed commits individually, since the envelope introduces no tree edits. Reject all other fork merges except upstream syncs.
- Set GitHub review count to zero. After receiving Opus's diff review for the exact head, the owner posts `Opus-Reviewed-Head: <full-sha>` in a PR comment and then applies `opus-approved`. To renew approval, post the new marker, remove any existing approval label and reapply it. Require the current label and verify that the latest event applying that label was performed by the configured owner account. Read the latest marker-bearing PR comment and require owner authorship and an exact match to the current head. Reject bot and other actors. Include PR edits among policy triggers. A new SHA invalidates approval immediately. The owner confirms the head, label and marker at merge time.
- Publish policy and Opus statuses, and replay after T00b activation, through a separate trusted reporter in the protected Environment. Only the reporter receives the key and mints a short-lived App installation token scoped to commit-status writes on this fork. Run the reporter from the protected base on `pull_request_target`. Task-branch pushes cannot access the Environment. Post trusted job conclusions only to the tested PR head. Pin every required context in branch protection to the dedicated App. Serialize reporting per head, reread trusted PR metadata before publication and allow only one eligible open PR per head and protected base.

## Privacy rules

Compare baseline and candidate entries by path with rename detection disabled. Apply these delta rules to `staged`, `commit`, each applicable commit visited by `range` or `pre-push`, and the final fork delta. Use these baselines:

| Check | Baseline | Candidate |
|---|---|---|
| Staged | `HEAD`, or the empty tree for an unborn branch | Index tree |
| Ordinary commit | First parent, or the empty tree for a root commit | Commit tree |
| Sync resolution | Deterministic automatic merge tree of the exact two parents | Recorded merge tree |
| Final fork delta | Unique merge base with the pinned canonical upstream tip, as specified in Architecture §2 | Final candidate tree |

For every changed path present in the candidate, apply path policy, reject candidate symlinks, gitlinks and opaque binaries, and scan the full raw candidate blob for secret signatures where applicable. This signature scan includes unchanged bytes in an edited H1–H6 file and in an executable-bit-only change. For ordinary deltas, scan the full candidate text at every new path and every path that becomes regular from a non-regular entry. This covers text carried over unchanged to a new rename or copy destination. For an existing regular file, including an overwrite, scan introduced text with bounded adjacent context. An executable-bit-only change is still a changed path and introduces no text. For sync resolutions, scan full candidate text at every changed surviving path because the automatic baseline can contain conflict markers.

Removed paths and unchanged paths contribute no path, content, signature or waiver findings to the delta. Consult baseline metadata at the same path to determine existence and type. Clean regular replacements of former symlinks or gitlinks may pass. Check a surviving source that changes under the same rules as any other changed path. Scan each candidate path once per delta and evaluate waiver eligibility at that path.

In `legacy` mode, scan every reachable fork blob in full and scan its recorded paths, plus full commit messages and author/committer idents, as specified in Bootstrap step 4. Canonical-upstream-reachable commits remain excluded from the history walk. A passing cleanup delta does not clear a violation in an earlier fork commit. Apply both Architecture §2 ledgers and retain the sync budget from the Contract.

Include full commit messages and author/committer metadata in commit privacy checks. Reject new fork-controlled `.gitattributes`. Use raw blobs and line counts with external diff, text conversion and binary suppression disabled.

- IPs: allow RFC 5737, RFC 3849, `0.0.0.0`, `127.0.0.1`, `::`, `::1` and `localhost`. Block other numeric addresses including padded IPv4, mapped IPv6, and forms with port, zone or CIDR. Check bounded whitespace-split IPv4. RFC 1918/link-local test fixtures under `src/test` or `src/jvmTest` require an inline `tvlink-privacy-allow: P_IP <reason>` and review of a redacted CI summary. Cross-line IPv6 reconstruction is deferred (M9).
- IDs: detect personal home paths (Linux, macOS, Windows, WSL and file URLs), MACs (compact only in labeled contexts), literal ADB selectors/serials and emails. Allow public noreply/attribution and reserved example-domain text. Enforce GitHub noreply or a trusted bot noreply for both author and committer in the index preflight, push and CI.
- Local terms: require populated private terms for local publication checks. Augment in memory with hostname/FQDN, login, home, Git display name, non-noreply email local part and ADB serials when available. Match short identifiers on token boundaries. Use substring matching only for configured terms of at least five characters. Match Git display names in content and messages. Validate ident names separately against owner-enrolled public names or trusted bot names. Source CI public ident names from an owner-managed GitHub repository variable (`TVLINK_PUBLIC_IDENT_NAMES`). The protected-base job reads the variable directly. Apply portable rules to metadata and keep noreply-only idents. CI uses portable rules only.
- Paths/signatures: block local configs, IDE state, credentials and captures, including `local.properties`, `gradle.properties`, `google-services.json`, `.env*`, `.claude/`, `.android/`, `.ssh/`, `adbkey*`, `id_*`, `known_hosts`, `shared_prefs/`, `databases/`, `no_backup/`, backups, logs, screenshots, pairing exports, lint baselines, keystores, archives and device dumps (`.ab`, `.db`, `.sqlite`, `.hprof`, `.apk`, `.aab`). Detect private key/keystore magic, labeled secrets, PSK-bearing pairing URLs, device logs and JUnit XML with a hostname even in disguised text files. Require a value-shaped token after a secret label, using signature-specific length and character rules so label-only examples pass.
- Codes: 0 pass, 1 policy violation, 2 usage/config/tool error. Emit rule IDs, ordinals and counts only. Local TTY-only `--explain` adds path and line with the value masked. CI and hooks default to redacted output. Isolate test Git config. Generate risky fixtures at runtime. Assemble signature literals so they cannot match their source, and use standard-library address predicates where they match policy. Scan the checker and tests under the same rules as other files.

## Ordered red/green pairs

Each red adds named cases and any minimal stubs that raise `NotImplementedError("TVLINK-RED:<id>")` on a test-reachable behavioral path. Keep those stubs out of live hook dispatch until green. Record actual failures and green passes, then run accumulated tests after each green. Estimates are caps per red or green commit (paths/changed lines). If a slice exceeds 12/350, stop for a spec revision.

| Slice and named tests | Green scope | Estimate |
|---|---|---:|
| 1 · `index_partial_stage`, `index_unmerged`, `selftest_isolated_from_user_config`, `setup_conflicting_hook`, `setup_partial_bootstrap_shims`, `setup_registered_red_commit_keeps_hooks_enabled` | Setup and index reader | 8/300 |
| 2 · `privacy_allowlisted_literals`, `privacy_test_pragma_audited`, `privacy_attribution_trailer_passes`, `privacy_split_address`, `privacy_home_path_anchored` | Addresses and attribution | 6/300 |
| 3a · `privacy_forbidden_paths`, `gitattributes_cannot_hide_content` | Path policy and raw counts | 5/220 |
| 3b · `privacy_disguised_signatures`, `privacy_legacy_r2_review_passes` | Blob signatures and R2 review history fixture | 5/290 |
| 3c · Staged tests listed below | By-path destination coverage and type transitions | 5/220 per commit |
| 4 · `privacy_runtime_terms_hostname_user`, `privacy_missing_terms`, `meta_author_email_not_noreply`, `meta_display_name_in_ident_allowed`, `display_name_in_content_blocked`, `local_terms_token_boundary` | Terms and Git idents | 6/310 |
| 5 · `budget_exact_limits`, `budget_missing_or_ambiguous_base`, `budget_unknown_path`, `budget_upstream_collision`, `budget_rename_delete_mode` | Two ledgers | 7/320 |
| 6a.1 · `range_excludes_upstream_commits`, `message_prefix_and_size`, `legacy_scan_privacy_only` | Traversal, message and legacy mode | 6/320 |
| 6a.2 · `history_cleanup_delta_passes_range_fails_introducer`, `history_scrubbed_upstream_rename_passes_privacy_fails_hook_budget` | Historical delta privacy and hook-budget interaction | 5/220 |
| 6b · `merge_non_upstream_parent_rejected`, `merge_conflict_smuggle_counted`, `merge_presync_collision`, `merge_size_counts_resolution_only`, `merge_clean_sync_large_fork_passes` | Sync shape and resolution | 6/320 |
| 7a · `prepush_wrong_remote`, `prepush_ref_name_leak`, `prepush_protected_non_ff_refused` | Ref parser and destination | 5/230 |
| 7b · `prepush_blocks_no_verify_commit`, `prepush_blocks_rebased_commit`, `prepush_checks_all_refs_and_history`, `prepush_task_branch_rebase_rescanned` | History walk and enrollment | 6/310 |
| 7c · `prepush_remediation_exact_lease`, `prepush_remediation_rescans_history`, `privacy_explain_local_only` | Remediation and local diagnostics | 6/280 |
| 8a.1 · `ci_checker_replacement`, `ci_missing_history` | Protected-base workflow and immutable checker inputs | 5/250 |
| 8a.2 · `ci_policy_flags_workflow_or_checker_change`, `ci_tooling_change_requires_approved_base_scope` | Approved base task trailer, scope and tooling gate | 6/280 |
| 8b · `ci_merge_envelope`, `ci_pr_text_privacy` | Merge envelope and PR text | 5/260 |
| 8c.1 · `ci_approval_stale_head_rejected`, `ci_label_by_non_owner_rejected`, `ci_marker_by_non_owner_rejected` | Head-bound approval and owner actor checks | 6/280 |
| 8c.2 · `ci_status_targets_tested_head`, `ci_status_from_actions_token_ignored` | Trusted App reporter and protected Environment | 6/300 |
| 8d · `selfscan_tools_tree_clean` | Scan complete T00a fixture history with the final checker | 4/180 |

### Slice 3c staged tests

Replace `privacy_rename_and_copy`'s both-endpoints expectation. Use isolated disposable Git fixtures, generate sensitive-looking values at runtime and assert status codes and redacted rule counts. Use enough shared content to exceed 50% similarity for the old rename/copy detector. Treat the following as expected behavioral reds against `66a19592` and verify their actual results before green:

| Registered red | Green assertion |
|---|---|
| `privacy_scrubbed_rename` | Rename from a forbidden source path with leaking text to a permitted path and scrub the leak. Pass. |
| `privacy_clean_copy_similar_source` | Add a clean destination strongly similar to an unchanged, leaking synthetic upstream file. Pass. |
| `privacy_transfer_retained_destination_leak` | Exercise rename and copy with one unchanged leak in the new destination, distant from other edits. Fail with exactly `P_IP count=1` in each case. |
| `privacy_changed_surviving_source` | Add a clean copy and introduce one leak in the surviving source. Fail with exactly `P_IP count=1`. |
| `privacy_gitlink_to_regular_leak` | Replace a gitlink with a regular file containing one ordinary IP leak. Fail with exactly `P_IP count=1`. The old checker skips text when the baseline entry is a gitlink. |

Verify these controls in the affected suite:

- Plain removal of a forbidden leaking path and in-place scrubbing of the only ordinary text leak both pass. An overwrite with a distant, unchanged ordinary text leak already at that path also passes.
- Symlink-to-regular with a leak fails with `P_IP`. Clean regular replacements of symlinks and gitlinks pass.
- A move into a forbidden directory fails with `P_PATH`. A destination filename containing a private IP fails with `P_IP`. Moving a waiver-bearing fixture from `src/test` to `src/main` fails with `P_IP`.
- A clean executable-bit-only change passes. With an unchanged labeled, value-shaped secret signature in the blob it fails with `P_SECRET`. An H-style text edit far from such a signature also fails with `P_SECRET`.
- A renamed symlink or opaque binary fails with `P_PATH`, as does an introduced candidate gitlink.

Split the red tests across commits if needed to stay within 5 paths and 220 changed lines per commit. Replay all registered failures on red and passes on green. Remove staged rename/copy detection and source rescans in green. Use path entries and baseline modes to select full destination scans.

### History coverage

- In 6a.1, include a `legacy_scan_privacy_only` control where a fork snapshot retains a leak that ordinary delta text scanning would omit. The full legacy audit detects it even after later removal.
- In 6a.2, after the 6a.1 green, `history_cleanup_delta_passes_range_fails_introducer` uses a synthetic trusted upstream fixture and a fork transfer that retains a leak in a new destination. Follow it with a scrub or removal. The cleanup commit passes its own delta, and the range fails on the introducing fork commit.
- In 6a.2, `history_scrubbed_upstream_rename_passes_privacy_fails_hook_budget` renames a forbidden upstream path outside H1–H6 to a permitted fork-only path and scrubs its leaking text. Assert that historical delta privacy reports zero findings and that the Architecture §2 upstream hook ledger rejects deletion of the upstream path. Assert that the full commit and range checks fail on that budget violation.
- In 6b, verify that a sync resolution touching an existing path fails on an ordinary text leak retained in the final blob distant from the resolution edit. Verify a clean automatic merge and a resolution that removes the leaking path pass privacy checks.

## Acceptance

Fresh setup installs executable hooks. First publication privacy-scans legacy history even when it has nonconforming commits. A real Git push to a disposable fixture remote rejects a bypassed leak removed at tip. The fixture clone covers all T00a commits for self-scan. Staged and committed budget results agree and pass a clean upstream sync. The enrolled PR gate rejects an unauthorized checker replacement and stale or non-owner approval. On the verification PR, confirm that a status from the GitHub Actions publisher cannot satisfy a required App context.

## Deferred review minors

- m-9 collision fallback requires a committee decision on the allowlist. Keep the existing collision failure.
