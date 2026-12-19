# 010 · Inbound receiver failure can strand waiters

Final review of `7fbc7ceb` found that an unexpected error outside the receiver's exception catch can leave consumers waiting indefinitely. The same review found that multiple receiver invocations can race past the capacity check and that socket errors share the frame-error result.

P0.1b.3 adds executable coverage for terminal results, unexpected receiver failure, and single receiver ownership. Keep the incident open until the regression tests and exact green review pass.
