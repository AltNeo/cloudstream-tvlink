# T00 Guardrails — Adversarial review (Claude Opus)

Target: `design/lanlink/tasks/T00-guardrails.md` (Sol, status *proposed*). Checked against `AGENTS.md`, `ARCHITECTURE.md` §2/§4.2/§13, the fork delta from `4e4ab084`, `app/build.gradle.kts`, `gradle/libs.versions.toml`, `.github/workflows/`.

Legend: **[a]** privacy leak · **[b]** TDD bypass · **[c]** budget · **[d]** device runner · **[e]** ambiguity · **[f]** over-engineering.

---

## BLOCKER

### B1 [c] Budget can't be met after the first upstream sync (pin is frozen)
- **Spec:** §3 Upstream budget ("Pin … `4e4ab084` … same tree diff … equals §2's three-dot comparison … Moving the pin … requires an approved architecture decision").
- **Attack:** AGENTS §2 says we merge or rebase upstream regularly. After one `git merge upstream/master`, `diff(4e4ab084, HEAD)` counts every upstream change since the pin (`pin...HEAD` = `pin..HEAD` when the pin is an ancestor, so the "three-dot" claim doesn't help). The first sync fails the budget. Every later sync then needs an architecture-committee decision just to move the pin. That pushes people toward rubber-stamping or bypassing it. A rebase also rewrites the fork, so the pin stops being an ancestor and the check errors.
- **Fix:** Derive the base. Don't hardcode it. `base = git merge-base HEAD upstream/master`, where CI fetches `upstream/master` from the canonical `recloudstream/cloudstream` URL, which is fixed in the trusted workflow. The budget is `diff(base_tree, HEAD_tree)`, so conflict-resolution smuggling into upstream files still counts. Only the upstream URL/branch and the exemption list need committee approval. Prefer **merge** over rebase for syncs (see B3). Fix ARCHITECTURE §2 first (doc-first rule).

### B2 [c] Budget is unsatisfiable on day 1 (a workflow already exceeds 40 lines; tests and resources have no permitted home)
- **Spec:** §3 ("Count the new workflow and … CLAUDE.md … Other counted edits must match the exact H1–H6 paths … Additions outside the permitted paths fail even under budget"). §3 Red/green ("Android test paths count toward upstream budget").
- **Attack:**
  1. The smallest useful `tvlink-guardrails.yml` is roughly 50–90 lines (the existing `pull_request.yml` is 41). The workflow alone blows the 40-line cap.
  2. `app/src/{test,androidTest}/java/…/tvlink/**` is required by the TDD gate but isn't on the permitted list. The first app-side test therefore fails "outside permitted paths". TDD and the budget contradict each other.
  3. The H1–H6 inventory is undercounted:
     - H2 adds noise-java, and upstream's convention is `gradle/libs.versions.toml`, which is a 7th file.
     - ARCH §4.2 excludes `tvlink_prefs` via `backup_descriptor.xml` and `data_extraction_rules.xml`, which are upstream files 8 and 9.
     - The flow driver's debug instrumentation needs a manifest entry or a new `app/src/debug/` path.
     - UI strings have nowhere to live.
- **Fix:** See the budget recommendation below. In short:
  - Count only **modifications to paths that exist in the upstream base tree**, plus new files inside upstream-owned trees (`app/src/main/res/**`, `app/src/main/AndroidManifest.xml`, `gradle/**`).
  - Treat brand-new fork-only paths as "fork-infra" with their own inventory and no line cap: `tools/**`, `design/**`, `AGENTS.md`, `CLAUDE.md`, `.github/workflows/tvlink-*.yml`, `lanlink/**`, `app/src/{main,test,androidTest}/java/com/lagradost/cloudstream3/tvlink/**`.
  - Remove the hidden hooks at the source:
    - Declare the noise-java dep in `lanlink/build.gradle.kts` as `api(...)` with an inline coordinate, so H2 shrinks to 1 line and the catalog isn't touched.
    - Store `tvlink_prefs` as a file under `noBackupFilesDir`, so no backup-XML edits are needed.
    - Drive the app with UiAutomator from `androidTest/.../tvlink/`, so no debug manifest is needed.

### B3 [b][c] Upstream commits and merge commits go through per-commit rules
- **Spec:** §1 `check.py range`, §3 replay ("each new commit"), §2 P_PATH ("Reject any newly added or changed opaque binary").
- **Attack:** A sync merge brings upstream commits into `range <base> <head>`. Upstream subjects ("Added auto skip intro/outro (#2618)") fail the prefix regex. They're unsigned, so they fail the signer map. They have no red/green pairs. They change upstream PNGs (53 binaries in the tree), so they fail P_PATH. The merge commit itself has no rule at all. The result: either every sync is blocked, or someone adds an ad-hoc "skip merges" that also skips a fork merge hiding code.
- **Fix:**
  - Select commits with `git rev-list --no-merges <base>..HEAD --not upstream/master`.
  - A merge commit is allowed only if its non-first parent is reachable from the fetched `upstream/master`, and only with the subject `chore: sync upstream <short-sha>`.
  - Its fork delta is checked by tree diff: budget plus privacy preflight over `diff(merge-base, merge)` limited to fork-changed paths.
  - Add tests: `range_excludes_upstream_commits`, `merge_non_upstream_parent_rejected`, `merge_conflict_smuggle_counted`.

### B4 [a] Privacy has no pre-publication gate; CI catches leaks only after they're public
- **Spec:** §1, §2, §7 (`ci_no_verify_backstop`).
- **Attack:** Many paths create commits without running the pre-commit/commit-msg hooks: `git commit --no-verify`, `git -c core.hooksPath=/dev/null commit`, `rebase`/`cherry-pick`/`am`, `commit-tree`, or `git merge` (which runs pre-merge-commit, not pre-commit). The next `git push` publishes the commit. On a public fork, CI failing afterwards is useless: the blob is fetchable, forkable and cached. Note that `origin` currently points at upstream `recloudstream/cloudstream`, so a mistaken push target is also plausible.
- **Fix:**
  - Add `tools/githooks/pre-push`, which runs `check.py range <remote-sha|merge-base> <local-sha>` plus `preflight` with local terms. It also checks the **ref name** being pushed and the target remote URL against an allowlist in `.git/info/`.
  - **Agents hold no push credentials.** Only the owner pushes, after `check.py range` passes.
  - Document the incident path: once pushed, treat it as leaked (rotate the thing, rewrite history, contact GitHub support to purge caches).
  - Add tests: `prepush_blocks_no_verify_commit`, `prepush_blocks_rebased_commit`, `prepush_wrong_remote`, `prepush_ref_name_leak`.

### B5 [d] `--allow-lab-actions` can wipe the owner's real CloudStream data on the daily-use TV
- **Spec:** §4 ("Install, reset test state, reboot or request network reconfiguration only on lab devices with `--allow-lab-actions`").
- **Attack:** "Lab device" is just a CLI flag. The real TV is a personal device that runs the owner's CloudStream install (history, extensions, accounts).
  - Installing a differently signed APK fails, and the obvious "fix" is uninstall + install, which deletes that data.
  - "Reset test state" with `pm clear` on the wrong package does the same.
  - `prereleaseDebug` = `com.lagradost.cloudstream3.prerelease.debug`, which the owner may also use day to day.
  - A reboot mid-viewing, or a DHCP change on the home router, has real side effects.
- **Fix:**
  - Add a required config key `TVLINK_TEST_PACKAGE`. The runner refuses any `pm clear`, `uninstall` or `install` targeting any other package.
  - **Never uninstall** a package that existed before the run. Record pre-existing state in a journal (see M6) and only remove what the runner installed.
  - Only allow `install -r` with no `-d` and no uninstall fallback.
  - Destructive actions (reboot, network change) need `--allow-lab-actions` **and** a per-device `TVLINK_TV_LAB=1` in the untracked config **and** an interactive confirmation unless `CI_LAB=1`.
  - Add tests: `flow_refuses_foreign_package`, `flow_never_uninstalls_preexisting`, `flow_reboot_requires_device_lab_flag`.

---

## MAJOR

### M1 [b][e] TDD gate has no rule for `refactor:`, `chore:`, `docs:` or `test:`-only commits, and "unrelated test" is undefined
- **Spec:** §3 Red/green ("Formatting, fixture-only changes, file moves and unrelated scopes cannot satisfy the test gate").
- **Attack:**
  - A `refactor:` by definition has no failing test, so it's either always rejected (unsatisfiable) or Luna labels feature code `refactor:` and the gate's behaviour is undefined.
  - "Unrelated scope" has no algorithm. Luna adds a one-line trivial assertion in `lanlink/src/test` next to 300 lines of `lanlink/src/main` and claims evidence.
- **Fix:** Define a prefix × path matrix:
  - `feat`/`fix` touching production: must be the green child of a red batch whose registered tests are in the same scope.
  - `refactor`: zero test-file changes, no new public symbols (`checkKotlinAbi`-style diff or reviewer), replay passes.
  - `chore`: limited to `tools/**`, `.github/**` and build files, and still needs red/green when it touches `tools/guardrails` or `tools/flows` logic.
  - `test`: tests plus the registry only.
  - `docs`: `design/**` and `*.md`.
  - Drop "unrelated" heuristics: test evidence = red parent only.

### M2 [b] Reflection probes plus byte-for-byte preservation lock in bad tests
- **Spec:** §3 ("Use an existing public seam or a reflected/command-level probe … preserves each red test body byte-for-byte").
- **Attack:**
  - For a new API (most of `:lanlink`), the red test must use reflection, and green can't rewrite it. Reflective tests stay forever.
  - `assertTrue("TVLINK-RED:x", classExists("Foo"))` goes red, then an empty class `Foo` goes green. That tests existence, not behaviour.
- **Fix:** Let the red commit add **production stubs**: signatures only, with bodies `throw NotImplementedError("TVLINK-RED")`, classified as `stub`. The checker verifies bodies are only `TODO()`/throw. Tests then compile against the real API and fail by assertion or `NotImplementedError`. Add an explicit Opus checklist item: "red failure is behavioural, not existence/reflection". Add test: `tdd_red_existence_only_rejected` (heuristic: red failure from `ClassNotFoundException`/`NoSuchMethod` is rejected).

### M3 [a] P_IP/P_ID block things the product and attribution need, which leads to obfuscation
- **Spec:** §2 P_IP ("Block … loopback …"), P_ID (email tokens), message scanning.
- **Attack:**
  - ARCH §6.2 must detect `localhost`/`127.0.0.1`/`::1` URLs.
  - The TCP server binds `0.0.0.0`.
  - The P7 SSRF suite needs RFC 1918 literals.
  - The mandatory `Co-Authored-By: … <noreply@anthropic.com>` trailer and GitHub noreply author emails are email-shaped.

  Everything gets blocked, so authors write `"127."+"0.0.1"`. That trains the exact obfuscation that also defeats the scanner.
- **Fix:**
  - Always allow the non-identifying literals `0.0.0.0`, `127.0.0.1`, `::`, `::1`, `localhost`, and emails at `noreply@anthropic.com`, `*@users.noreply.github.com`, `example.{com,org,net}`.
  - Allow RFC 1918/link-local literals only in `**/src/test/**` and `**/jvmTest/**`, with an inline `tvlink-privacy-allow: P_IP <reason>` that CI lists in the job summary for reviewer sign-off.
  - Add tests: `privacy_allowlisted_literals`, `privacy_test_pragma_audited`, `privacy_attribution_trailer_passes`.

### M4 [a] The denylist is hand-maintained and trivially satisfied, and identity metadata isn't checked
- **Spec:** §2 P_LOCAL ("fail closed when missing or has zero entries"). §1 ("Git author and committer metadata are separate. Workers use public no-reply author metadata").
- **Attack:**
  - A blocked worker adds one junk line to `private-terms` and is through.
  - The machine's hostname or username never got enrolled on the second host.
  - The no-reply author rule is stated but **not enforced**, so a misconfigured `user.email` on another machine publishes a real email in metadata.
- **Fix:**
  - Augment terms at runtime, never stored or echoed: `socket.gethostname()` and its FQDN, `getpass.getuser()`, `$HOME`, `git config user.name`, the local part of `user.email` when it isn't a noreply address, and serials from `adb devices -l` when adb is present.
  - Enforce author and committer email ∈ {`*@users.noreply.github.com`, the allowlisted bot noreply} in pre-commit (`git var GIT_AUTHOR_IDENT`), pre-push and CI.
  - Add tests: `privacy_runtime_terms_hostname_user`, `meta_author_email_not_noreply`.

### M5 [a] P_PATH misses the highest-risk Android/ADB artifacts
- **Spec:** §2 P_PATH list.
- **Attack:** None of these are blocked:
  - `adbkey` / `adbkey.pub`, `.android/`, `.ssh/`, `id_*`, `known_hosts`
  - `*.ab` (adb backup), `*.db`/`*.sqlite`
  - device-pulled `shared_prefs/*.xml`, which is text XML with peer keys
  - `databases/`, `no_backup/`, `*.hprof`, `*.apk`/`*.aab`
  - `gradle.properties` edits (signing passwords)
  - Gradle JUnit XML (`TEST-*.xml` contains `hostname`)
  - `lint-baseline.xml` (absolute paths)
- **Fix:** Add these components and extensions, plus a signature check for JUnit XML `hostname=`. Extend P_ID home paths to `/Users/<x>`, `C:\Users\<x>`, `/mnt/c/Users/<x>`, `/root/`, `file:///home/`. Table-drive them in `privacy_forbidden_paths`.

### M6 [d] Runner state recovery, device identity and concurrency are missing
- **Spec:** §4 ("run cleanup on failure or timeout", serial selectors, `TVLINK_TV_SERIAL_AFTER_RESTART`).
- **Attack:**
  1. **Crash:** SIGKILL, host reboot or an SSH drop skips cleanup. The TV is left with a test APK, a stay-awake setting or a changed network.
  2. **Identity:** after a DHCP change, the old `IP:5555` serial, or `…_AFTER_RESTART`, can point at a **different** device on the LAN. `get-state` says online, so the runner drives a stranger's device.
  3. **Concurrency:** two hosts or two agents run flows against the same TV at once.
  4. **Global adb side effects:** `kill-server`, `disconnect`, `tcpip` and `usb` affect other users of the shared adb server.
  5. **Multi-host:** the phone emulator runs on a second host and the TV is on the LAN. The spec has no remote-adb-server option.
- **Fix:**
  1. Keep a write-ahead journal at `$(git rev-parse --git-path info/tvlink-flow-journal)` and add `run.py recover`, which is idempotent and runs automatically at start.
  2. Pin each device by fingerprint: put `TVLINK_*_FINGERPRINT=sha256(ro.serialno|android_id)` in config and compare in memory on every (re)connect, failing with code 3 on mismatch.
  3. Take an exclusive lease: a host `flock` plus an on-device `/data/local/tmp/tvlink.lock` with owner nonce and TTL.
  4. Use an allowlist of adb subcommands, rejecting global or state-changing ones.
  5. Add optional `TVLINK_ADB_SERVER` (host:port, via SSH tunnel) used as `adb -H/-P`.

  Add tests: `flow_recover_after_kill`, `flow_fingerprint_mismatch`, `flow_device_lease_contended`, `flow_adb_subcommand_allowlist`.

### M7 [b][e] The CI trust model needs features a personal public fork doesn't have
- **Spec:** §1 CI paragraph ("required checker … from a protected ref or organization ruleset … separate unprivileged job").
- **Attack:**
  - Required workflows from a protected ref are an org/enterprise ruleset feature. On a personal fork, a `pull_request` run executes the PR's own `tvlink-guardrails.yml`, so the PR can weaken its own checker.
  - The branch model is undefined: which branch is protected, and whether the owner pushes directly to `lan-mobile-control`. A direct push skips PR-only gates entirely.
- **Fix:**
  - State it concretely: the policy job runs on `pull_request_target`, uses the checker from the **base** ref, treats the PR as data only, and never builds or executes PR code.
  - Replay (which builds PR code) runs in a separate `pull_request` job with `permissions: {}` and no secrets.
  - `lan-mobile-control` is protected: PR required, both checks required, no force-push, squash disabled in repo settings.
  - Work happens on `tvlink/<task>` branches.
  - Also run the policy job on `push` to the protected branch, to catch a squash or direct-push bypass.

### M8 [b][f] SSH signer→role mapping is theatre on a single workstation and breaks on rebase/merge
- **Spec:** §1 CI ("map verified SSH commit-signing fingerprints to roles"). Tests `role_forged_author`, `role_unenrolled_signer`.
- **Attack:**
  - All agents run as the same Unix user on one workstation, so Luna can sign with the orchestrator's key, and `git config tvlink.role` is user-writable.
  - Rebasing re-signs every commit with the rebaser's key.
  - GitHub's "rebase and merge" re-commits with GitHub's key.
  - Every role check then fails, or gets waived.
- **Fix:**
  - Drop signer-role mapping from T00 (or defer it to an optional T00x).
  - Enforce roles where they actually bind: agent-harness permission rules (the orchestrator's tools can't write outside `design/`), plus no push credentials for agents, plus Opus review of every diff.
  - Keep `tvlink.role` as an **advisory** local check.
  - Correct AGENTS §4: "Local hooks make this impossible" overclaims.

### M9 [f] T00 is too large to land as atomic commits under its own 12-path/350-line cap
- **Spec:** §5 (~110 named tests), §6 (16 commits).
- **Attack:** These green commits are each well over 350 lines of Python:
  - privacy (IPv4/IPv6/whitespace-split parsing, MAC, secrets, denylist, preflight)
  - replay (Gradle/XML/unittest orchestration, isolated checkouts)
  - the flow runner

  The table-driven red commits are also over the cap. Overrides become routine, so the cap is meaningless from the first task. The P0 flow cases can only be tested against their own fakes until T01 exists.
- **Fix:** Split the work:
  - **T00a** (must ship first): `setup`, pre-commit, commit-msg, **pre-push**, privacy, the budget with the derived base, a minimal CI workflow.
  - **T00b**: red/green registry + replay. Per commit, run only the affected module's tests (`:lanlink:test --tests …`). The full `assemblePrereleaseDebug lint check` runs on HEAD only, since three full builds per pair on free runners means hours and flakes.
  - **T00c**: the flow runner, fake ADB, safety rules (B5/M6).
  - **Move the P0 cases to the P0 feature task.**
  - **Defer** signer roles (M8), cross-line IPv6 split detection, worktree role isolation and the CI override-approval workflow.

---

## MINOR

| # | Spec | Issue | Fix |
|---|---|---|---|
| m1 [e] | §3 budget exemptions | T00 adds `tools/**` and `AGENTS.md` exemptions that ARCH §2 and AGENTS §2 don't list (they say `:lanlink`, `tvlink`, `design/`). That's a behaviour change before the doc change. | Update ARCH §2 and AGENTS §2 first, through the committee. |
| m2 [e] | §1 role scope | "Implementer owns approved tooling, tests and implementation paths" isn't a list. | Use explicit globs in a reviewed `tools/guardrails/roles.json`. |
| m3 [e] | §1 CI | "Require an independently reviewed spec on the protected base" has no machine link. | Require a `TvLink-Task: T00a` trailer, and require the spec header `Status: approved` on base. |
| m4 [e] | §4 qr-pairing | An emulator phone can't camera-scan a TV screen, so the flow is undefined. | State that the driver decodes the TV screenshot on the host and injects the payload into the phone through androidTest UiAutomator/intent. The camera path stays a manual checklist item. |
| m5 [a] | §1 exit/report | Findings show only detector + ordinal, so locally the user can't find the leak and is pushed toward `--no-verify`. | Add a local-TTY-only `--explain` (path:line, value masked). Never in CI. |
| m6 [e] | §1 setup | Per-worktree role config needs `extensions.worktreeConfig=true`, which has side effects. | Setup sets it explicitly, and a test asserts `core.bare`/`core.worktree` are untouched. |
| m7 [d] | §5 tests | Self-tests that use real git can inherit global config (signing, hooksPath) and read the real `private-terms`. | Run them with `GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1 HOME=<tmp>`. Add test `selftest_isolated_from_user_config`. |
| m8 [e] | §1 setup | `python3` may not exist on Windows hosts. | Resolve `python3`→`py -3`→`python` (≥3.11) in the hook shim, or document Linux/macOS only. |
| m9 [a] | §2 | PR title/body, branch names and tags are public and unscanned. | Scan them with portable rules: ref names in pre-push, PR title/body in CI from the event payload. |
| m10 [b] | §3 replay | Classifying dependency/network failures as "replay fail" makes it flaky. | Return exit 2 and retry once. |
| m11 [d] | §4 preflight | TV asleep, CEC standby or a screensaver makes assertions flake. | Preflight sends `KEYCODE_WAKEUP`, verifies the display is on, and records and restores stay-awake and animation scales through the journal. |

---

## Budget conflict — recommendation

The budget exists to **minimise merge conflicts with upstream**. Brand-new fork-only paths can't conflict on content. The only risk is an add/add collision, which is detectable.

1. **Two ledgers.**
   - **Upstream-hook ledger**, ≤ 6 files / ≤ 40 lines. It counts only paths that exist in `merge-base(HEAD, upstream/master)`, plus new files inside upstream-owned trees (`app/src/main/res/**`, `app/src/main/AndroidManifest.xml`, `gradle/**`, `app/src/debug/**`).
   - **Fork-infra ledger**, a path inventory only, with no line cap: `CLAUDE.md`, `AGENTS.md`, `.github/workflows/tvlink-*.yml`, `tools/**`, `design/**`, `lanlink/**`, `app/src/{main,test,androidTest}/java/com/lagradost/cloudstream3/tvlink/**`. Any new path outside it fails.
   - CI warns when upstream adds a path that collides with fork-infra (e.g. upstream adds its own `AGENTS.md`).
2. **Shrink the real hooks to 6 files, ≈ 25 lines:**

   | Hook | File | Lines |
   |---|---|---|
   | H1 | `settings.gradle.kts` | 1 |
   | H2 | `app/build.gradle.kts`, `implementation(project(":lanlink"))` only (noise-java declared as `api` in `lanlink/build.gradle.kts`, so the catalog isn't touched) | 1 |
   | H3 | `MainActivity.kt` | 1 |
   | H4 | `GeneratorPlayer.kt` | ~12 |
   | H5 | `SettingsFragmentScreen.kt` | ~8 |
   | H6 | `AndroidManifest.xml` | ~8 |

   Put `tvlink_prefs` under `noBackupFilesDir`, so there are no backup-XML edits. Strings are hardcoded English in v1, or go in the `tvlink` package through Compose resources. If a later decision needs a res file, it takes a committee decision and the slot comes from this ledger.
3. Amend ARCHITECTURE §2 and AGENTS §2/§5 with the two-ledger rule **before** T00 implementation (doc-first). This is an architecture-committee item.

Rejected alternatives:
- Raising the cap to 8 files: it hides the conflict-risk signal.
- Moving `CLAUDE.md` into `.claude/` or `.git/info/exclude`: blocked by P_PATH and loses shared agent rules.
- Folding the workflow into `pull_request.yml`: that's an upstream edit, which is worse.

---

## Verdict: **REJECT** (resubmit as T00a/b/c)

Five blockers:
- The budget is unsatisfiable now (B2) and after any sync (B1).
- Upstream commits break the range checks (B3).
- Leaks are only caught after publication (B4).
- The runner can destroy the owner's real TV data (B5).

The overall design (index-only scanning, immutable replay, exit-code contract, fake-ADB tests) is sound. Resubmit with B1–B5 and M1–M9 resolved and the scope split per M9. The budget fix needs a committee decision on ARCHITECTURE §2 first.
