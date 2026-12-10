# T00a/b/c — Adversarial review, round 3 (Claude Opus)

Scope: commit `cbc7145b` (AGENTS.md, ARCH §2, D001, T00a/b/c) against `reviews/t00-opus-r2.md`. Verified only: R2 B1 and M1–M8 closure, new blockers, and slice sizes.

## 1. R2 closure

| R2 | Status | Evidence |
|---|---|---|
| B1 bootstrap | **Fixed** | T00a:11 sets remotes and enrollment. T00a:12 puts the D001 sync in the legacy boundary (`cbc7145b` is 10 paths and 714 lines, so it needs it). T00a:13 installs each shim once its mode exists, with fail-closed behaviour. T00a:14 adds the `legacy` privacy-only scan before enrollment. T00a:15 runs an exact-SHA pre-push audit and seeds the base workflow. T00a:16 sets protection and makes checks required only after they're seen reporting. Tests: `setup_partial_bootstrap_shims` (slice 1) and `legacy_scan_privacy_only` (6a). Acceptance at T00a:65. Bootstrap mode is local, not a committed file. That's better than the R2 proposal. |
| M1 replay circular | **Fixed** | T00b:31: neutral when `replay.py` is absent on base, manual evidence plus Opus, status required after merge, boundary = protected tip. Test `tdd_replay_absent_on_base_skips`. |
| M2 PR neuters replay | **Fixed for the workflow and checker path** | T00a:26 refuses workflow or `tools/guardrails/**` changes without an approved base task and current Opus approval. T00b:29 runs the base checker from a read-only dir, sandboxes the candidate, and has a trusted reporter. Tests `ci_policy_flags_workflow_or_checker_change`, `replay_uses_base_checker`, `replay_candidate_workflow_cannot_report`. Residue: N1. |
| M3 sync cap | **Fixed** | T00a:22 diffs the automatic `merge-tree` result (conflict blobs included) against the recorded merge tree, so a clean sync costs 0, and fails closed. ARCH §2:73 agrees. Tests `merge_size_counts_resolution_only`, `merge_clean_sync_large_fork_passes` (6b). |
| M4 FF deadlock | **Fixed** | T00a:23: rewritten `tvlink/*` branches get a full rescan, protected non-FF is refused, and a rebase needs fresh Opus approval. T00a:24: `--remediate` is bound to destination, ref, old and new SHA, with a lease and a full rescan. Tests are in 7a, 7b and 7c. |
| M5 display name | **Fixed** | T00a:36: the display name is matched in content and messages. Ident names are validated against enrolled public names. Tests are in slice 4. |
| M6 one-account approval | **Fixed in shape, forgeable** | T00a:28: 0 reviews, `opus-approved` label plus `Opus-Reviewed-Head` SHA, a new SHA invalidates, a separate reporter, required publisher. Stronger than R2's label reset. See N1 for the forgery path. |
| M7 pre-split | **Fixed for T00a and T00c. Partial for T00b** | T00a:44–61 and T00c:20–28 are pre-split with estimates and a stop-on-overflow rule (T00a:42, T00c:7). T00b:35–40 has no estimates (n-2). |
| M8 self-scan | **Fixed** | T00a:38: literals assembled at runtime, stdlib address predicates, the checker scanned under the same rules. `selfscan_tools_tree_clean` (8d). Acceptance at T00a:65. |

Minors m-1…m-14 from R2 are closed or explicitly deferred (m-9 at T00a:69, m-12 at T00c:38).

Repo facts checked:
- Fork delta `4e4ab084..HEAD` is add-only, inside the allowlist.
- Mockups are HTML, with no binaries.
- Idents are noreply.
- No private data was found.
- No upstream `AGENTS.md`/`CLAUDE.md` collision in the local upstream snapshot.
- `origin` still points at upstream (T00a:11 is pending, owner action).

## 2. New issues

No new BLOCKER. Bootstrap order is consistent. The sync cap is well defined. The self-scan is closed.

### N1 · MAJOR · Statuses and approval markers can be forged from same-repo workflows (T00a:26, T00a:28, T00b:29, T00b:44)

"Expected publisher" can only name an app, and the reporter as written uses the GitHub Actions app. Any workflow in the repo posts as that same app. PRs come from same-repo `tvlink/*` branches, not forks, so their tokens are not capped to read-only.

- **Vector (a):** a candidate commit adds a `push`-triggered job to the allowlisted `tvlink-guardrails.yml`, with `permissions: statuses: write, pull-requests: write`.
  - It runs when the owner pushes the task branch, before trusted policy can refuse it.
  - It posts `success` for the policy/Opus/replay contexts, sets `opus-approved` and rewrites `Opus-Reviewed-Head` to the current head.
  - Policy flags the YAML change, but T00 tasks legitimately carry such changes.
- **Vector (b):** the upstream `instrumented-tests.yml` already does this.
  - It's `issue_comment`, owner-triggered, with `pull-requests: write`. It checks out the PR head with persisted credentials and runs candidate Gradle code.
  - Candidate build logic can read that token and set the label and marker.
- **Effect:** T00b:44 ("cannot turn a failing required replay status green") is false. The Opus gate reduces to the owner noticing.

**Fix (spec text only, no hook cost):**
1. The reporter is a dedicated GitHub App (works on personal accounts). Its key lives in an Environment whose deployment-branch policy allows only `lan-mobile-control`. `pull_request_target` runs on the base ref, while `tvlink/*` pushes cannot reach the Environment.
2. Branch protection pins every required context to that App.
3. Repo default workflow token is read-only.
4. The owner disables the upstream PR/comment workflows in the Actions UI. This is a settings change, not a file edit.
5. The trusted job accepts the label only if the latest `labeled` timeline event's actor is the owner. It accepts the head marker only from an owner-authored PR comment, or from a body whose last editor is the owner. Bots and other actors are rejected.
6. Tests: `ci_status_from_actions_token_ignored`, `ci_label_by_non_owner_rejected`, `ci_marker_by_non_owner_rejected`.
7. Split 8c (n-3).

### MINOR

| # | Spec | Issue | Fix |
|---|---|---|---|
| n-1 | T00a:13, T00a:42 | After slice 1 the pre-commit shim calls `staged`. A red stub on that path raises, so `staged` exits 2 and fails closed. Red commits then need `--no-verify`. | Red stubs are reachable only from tests until the green wires them in. Or bootstrap shims run the checker from the last green commit, extracted to a temp dir. State which. |
| n-2 | T00b:35–40 | No size estimates. Row 3 (isolated checkouts, skip removal, report parsing, retry) and row 4 (dependents graph, sandboxed job, reporter) each likely exceed 350 lines green. | Pre-split: 3 → checkout and skip removal \| reports, outcomes and retry. 4 → dependents and head checks \| replay job sandbox and reporter. Add estimates. |
| n-3 | T00a:26, T00a:58, T00a:60 | T00a implements the trailer and scope gate, but no T00a test names it. 8a (6/300) also carries the YAML and protected scopes, so it's tight. 8c grows with N1. | Add `ci_tooling_change_requires_approved_base_scope` to a new 8a′. Split 8c → approval and actor checks \| App reporter and Environment. T00b row 1 reuses the gate rather than re-implementing it. |
| n-4 | T00a:37 | A naive labeled-secret signature matches a backticked label-equals placeholder that already exists in `reviews/t00-opus-r2.md`. The legacy scan would then force a rewrite of review history. | Require a value-shaped token (length or charset) after the label. Add a fixture-history test that the R2 review passes. |
| n-5 | T00a:36 | Where CI gets the public ident names ("protected configuration") is unstated. A committed file holding the display name trips the local display-name content rule. | Use a repository variable, not a tracked file. |
| n-6 | T00a:22 | "Pinned Git version": local Git (2.43 here) and the runner's Git will differ, and fail-closed then blocks local sync pushes. A large conflicting H4 sync can legitimately exceed 350 lines with no override (override is deferred, T00a:25). | Require Git ≥ 2.38. CI is authoritative and a local version mismatch only warns. Document the large-sync path: revert the hook (small commit), do a clean sync (cost 0), reapply the hook. |
| n-7 | T00a:12 | "Single D001 doc-sync commit … if it needs" is conditional. It does need it. | Name the boundary rule concretely: last pre-T00a docs commit, `cbc7145b` or a later docs-only commit that passes the legacy privacy scan. Later docs commits, including this review, are post-boundary and stay ≤ 12/350 and conventional. |

## 3. Slice sizes

| Spec | Verdict |
|---|---|
| T00a 1–7c, 8b, 8d | Plausible at ≤ 12 paths and ≤ 350 lines per red/green, given the estimates of 180–320. Reds carry fixture builders, and 1/2/5 are the tightest. The stop rule (T00a:42) covers overflow. |
| T00a 8a, 8c | At risk after n-3/N1. Split as above. |
| T00b 1–4 | Unestimated. Rows 3 and 4 are likely oversized (n-2). |
| T00c 1a–7 | Plausible (240–320). |

## Verdict: **APPROVE-WITH-FIXES**

- B1 and M1, M3, M4, M5, M7 (T00a/T00c) and M8 are genuinely fixed. M2/M6 are fixed in design but forgeable (N1).
- T00a slices 1–7c may start once the owner marks T00a `approved` and applies n-1 and n-7.
- N1, n-3 and n-5 must be spec text before slice 8 starts. n-2 must be spec text before T00b is approved.
- Opus spot-checks those deltas only. No full round 4.
