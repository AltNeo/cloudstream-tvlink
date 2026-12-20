# 025 · Crypto guard test used the wrong output type

The gatekeeper's staged-hook test compared bytes against text returned by its subprocess fixture, causing a test error instead of checking the guard finding. The assertion now uses text. Guarded by `test_staged_checker_rejects_new_unqualified_primitive`.

The complete host guardrail suite passed on `215f7495`.

Status: closed.
