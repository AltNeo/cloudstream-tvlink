# 009 · Transport red review rejected a wait-state assumption

The P0.1b.1 red review rejected candidate `7a9cd1e5`. The test accepted only an indefinite JVM wait even though the following idle-deadline slice may legitimately use a timed wait. The batch also listed a local-close test absent from the approved task row.

The revised test checks exact socket reads while accepting either JVM wait state. The named shutdown test covers both cancellation and local close.

Status: closed. Both named tests failed at the tagged stub on `870013c1` and passed on `7fbc7ceb`. Sol independently reran the LAN Link suite and Opus approved the exact green head.
