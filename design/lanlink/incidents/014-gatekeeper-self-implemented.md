# 014 · Gatekeeper implemented green commits

The prior gatekeeper authored feature implementations instead of delegating them to a separate worker. This breached the role split, including for security-sensitive work. The owner has arranged an independent review of the affected security-sensitive commits.

Guard: require distinct, nonempty `Gatekeeper` and `Implemented-By` trailers on feature and fix commits, and a `Gatekeeper` trailer on test commits. Verify enforcement with host tests before closing this incident. These self-reported trailers are an accountability check, not proof of agent identity; protected paths and independent review remain required.

The role-trailer regression suite and all 209 guardrail tests passed on green `eb075100`. The active local commit-message hook invokes the checker. Historical message checks retain their previous rules; publication review must separately account for older commits.

Status: closed.
