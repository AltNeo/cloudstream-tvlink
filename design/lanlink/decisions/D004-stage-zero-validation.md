# D004 · Stage 0 validation environments

Continue the existing T00a implementation on a separate feature branch and preserve its reviewed historical slices. Apply the bootstrap registry and readiness rules as delta slices. Run the final Gradle check from a disposable full clone at the same commit because the upstream Git hash task expects a Git directory.

Use local host suites and the canonical upstream snapshot for development checks. Private enrollment and the protected-branch bootstrap remain owner-operated prerequisites for T00a publication and protected-base enrollment of T00b.

The owner approved `codex/gpt-6-luna` in auto mode on the device-check host for device checks only because DeepSeek cannot start there. Before Phase 0, smoke-test a headless phone AVD and the enrolled TV with UI hierarchy dumps. Keep selectors and observations local. The host-only Stage 0 tests remain independent of the device check.
