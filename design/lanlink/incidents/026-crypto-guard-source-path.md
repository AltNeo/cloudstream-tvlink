# 026 · Crypto guard skipped ordinary production paths

QC found that the guard treated any path component ending in `test` as a test directory, unintentionally exempting ordinary production paths. The `test_only_exact_qualified_sources_are_exempt` regression covers this case.

The corrected regression and complete host guardrail suite passed on `215f7495`.

Status: closed.
