# T00b · Red/green registry and replay

Status: proposed

Scope: `tools/guardrails/**`, `.github/workflows/tvlink-guardrails.yml`, `design/lanlink/**`

Requires T00a. Owner authorizes after Opus spec review. Each red or green commit has a 12-path/350-line cap. Stop for a spec revision if a slice exceeds either cap.

## Evidence rules

Reuse T00a’s protected-base trailer and scope gate for evidence classification. Evidence scopes are `:lanlink`, app TV Link plus its H hooks, guardrails and flow tooling. Use executable tests in each affected scope and affected dependents. For product device regressions use a deterministic host check for replay plus a scripted device regression for merge approval.

| Prefix | Rule |
|---|---|
| `feat:`, `fix:` | Green child of a registered behavioral red batch. Cover each affected production scope, including deletes. |
| `refactor:` | Production changes with no test changes, no new public API and passing affected suites. Opus verifies semantics and API. |
| `chore:` | Build, workflow and tooling paths only. Behavior changes require the same red/green evidence. |
| `test:` | Tests and registry. A red commit may add minimal signature stubs with a tagged TODO/throw body to make the test compile. Opus reviews each stub. |
| `docs:` | Documentation only. |

T00a handles the separately validated sync and PR merge envelopes. No prefix exempts privacy or budget. Opus confirms actual change classification and behavioral assertions. File moves, cosmetic edits and fixture-only changes provide no red evidence.

## Replay

Extend the [T00a bootstrap registry](T00a-hooks-privacy-budget.md#bootstrap-red-assertions) with batch-transition checks and replay. Begin activation with an empty registry. Extend the reader using the trusted mapping to validate supported suite, path and scope combinations. Preserve the original malformed, duplicate and unknown input checks and cover the widened combinations in a red test. Treat pending entries as one batch with fixed suite keys, test paths, executable test IDs and scopes. Red adds the tests and registers each exact `TVLINK-RED:<id>` exclusion in the registry. The trusted suite runner excludes those IDs from the normal red run. Do not add source-level skips. Normal affected suites must pass. The immediate green child clears the batch in the registry. Green must leave test and Sol-owned interface paths unchanged, including imports and setup. Reject orphan skips, missing tests and unclosed batches. Use compile-safe stubs or existing seams. Reject existence probes and linkage, reflection, discovery or compilation failures as red evidence.

`tools/guardrails/replay.py range <protected-boundary> <head>` uses T00a's fork range and separate isolated checkouts. Run affected module and dependent suites per commit. In a disposable red copy run the registered IDs without the normal-run exclusions and require the named tests to execute and fail at the tagged assertion or tagged stub reached by that behavior. The same IDs must execute and pass on green. Trusted protected-base suite mappings own path-to-scope classification, dependent suites, commands, selectors and structured reports. Keep the mapping under `tools/guardrails/` and read it as data. Map guardrails and flow host tests to their respective `tests/` directories, `:lanlink` JVM tests to its test source sets, and app TV Link tests to the allowlisted app test source sets. Reject unmapped changed production modules and test paths. Check the mapped dependents against the build graph before replay and fail closed on divergence. Treat registry inputs as data and reject unknown suites or mismatched paths. Retry a dependency or network failure once and return 2 if it persists. Wrong outcomes return 1, success 0.

Run full `./gradlew assemblePrereleaseDebug lint check` and tool self-tests on final head. Use JDK 17. Use T00a's single protected-base workflow. Keep replay in a separate job with empty token permissions, no secrets or private terms, and a fresh hosted runner. A trusted preparation job fetches immutable base policy and candidate objects as data. The replay job starts the base checker and suite mappings from a separate read-only directory. Run candidate builds and tests in disposable sandboxes without runner credentials, workflow command files, or write access to the checker or its verdict channel. Treat candidate registry and reports as untrusted data. T00a’s dedicated App reporter reads the replay job conclusion and posts to the tested head SHA from the protected Environment. Candidate workflow YAML and checker code cannot supply the required replay verdict, including in approved tooling PRs.

**Activation.** Before replay is enrolled, trusted policy records a neutral job summary and posts no replay commit status. For the first T00b PR the owner attaches manual red/green results and Opus reviews them at that head. The existing T00a gate remains required. After T00b merges, the owner keeps the protected branch closed to further merges and uses a follow-up PR to verify the App reports replay to its tested head. Enroll the replay context as required and pin its publisher to the dedicated App before reopening merges. Record activation in trusted protected-base policy. Once active, a missing replay entry point is a policy error. Replay uses the current protected tip as boundary, so the already-audited bootstrap commits are outside its range. Keep red/green commits in history.

## Ordered red/green pairs

| Slice and named tests | Green scope | Estimate per red or green (paths/changed lines) |
|---|---|---:|
| 1 · `tdd_prefix_path_matrix`, `tdd_scope_reads_approved_base_spec`, `tdd_production_delete_without_red`, `tdd_cosmetic_or_unrelated_test` | Evidence classification reusing T00a’s scope gate | 6/270 |
| 2 · `tdd_missing_red_parent`, `tdd_unregistered_skip`, `tdd_unclosed_batch`, `tdd_changed_assertion_rejected`, `tdd_registry_checks_trusted_suite_mapping` | Registry and batch transitions | 7/310 |
| 3a · `tdd_red_normal_suite_green`, `tdd_replay_removes_only_registered_skips` | Isolated checkouts and selective runner exclusions | 6/280 |
| 3b · `tdd_green_same_test_passes`, `tdd_red_existence_only_rejected`, `tdd_missing_or_wrong_failure`, `tdd_dependency_retry` | Structured reports, outcome validation and retry | 7/320 |
| 4a · `tdd_affected_dependents`, `tdd_full_checks_head_only` | Dependents graph and final-head checks | 6/280 |
| 4b · `tdd_replay_job_unprivileged`, `tdd_replay_absent_on_base_skips`, `replay_uses_base_checker`, `replay_candidate_workflow_cannot_report` | Replay job sandbox and T00a App reporter integration | 7/330 |

## Acceptance

A seeded pair demonstrates a passing normal red suite, the selected behavioral failure, then the same test passing on green. Missing discovery, compile failure, already-green red and still-red green are rejected. PR replay has no publication credentials and preserves evidence through merge. A candidate workflow or checker replacement cannot turn a failing required replay status green.
