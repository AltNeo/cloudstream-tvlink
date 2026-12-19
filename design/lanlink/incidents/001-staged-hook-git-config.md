# 001 · Staged hook loses caller Git configuration

Opus rejected the D003 green diff because the prepared hook passed its isolated readiness-query environment into staged validation. A global Git identity can then disappear from the privacy checker or fail identity validation.

The guard is a Sol-authored regression test that uses a fixture global Git config and checks that staged validation sees the caller's configured name. The readiness query keeps its isolated configuration.

Status: open pending the regression pass and final review.
