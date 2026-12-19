# 001 · Staged hook loses caller Git configuration

Opus rejected the D003 green diff because the prepared hook passed its isolated readiness-query environment into staged validation. A global Git identity can then disappear from the privacy checker or fail identity validation.

The guard is a Sol-authored regression test that uses a fixture global Git config and checks that staged validation sees the caller's configured name. The readiness query keeps its isolated configuration.

Status: closed. The regression failed at the named assertion on `a8b17f12` and passed after `c5e282da`. Opus reviewed the green diff. The independent host suite passed all 200 tests on `bb36aecd`.
