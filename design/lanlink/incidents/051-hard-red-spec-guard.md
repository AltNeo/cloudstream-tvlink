# 051 · Red spec linkage was advisory

Phone pairing trust and receiver lifecycle reds were sent for review without their required slice specs. The local hook and trusted CI did not enforce a spec link, which let the same omission recur.

The T00b linkage spec and `test_red_spec_policy.py` require both entry points to reject a new red with no staged task spec or valid section trailer, including one created after bypassing local hooks. The suite also exercises the T01 host registry scope.

Status: open until both enforcement paths pass independently.
