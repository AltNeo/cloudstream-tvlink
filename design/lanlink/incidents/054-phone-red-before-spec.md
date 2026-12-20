# 054 · Phone trust red preceded its specification

The first phone trust red preceded its task spec in the review range. A later docs commit did not repair the ordering. The branch was replayed with the spec before the first red and explicit references on the reds.

The trusted history check reads each red's own tree. `test_ci_rejects_later_spec_for_an_earlier_red` verifies that adding the section afterward leaves the earlier red rejected.

Status: closed after verifying the chronology guard and the reordered history.
