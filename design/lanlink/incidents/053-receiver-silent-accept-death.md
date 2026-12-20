# 053 · Receiver stopped accepting without closing

An accept failure could end the accept loop while leaving the listener bound. Related clock and backoff interruption paths also failed to shut down and report termination.

`ReceiverAcceptRecoveryTest` exercises accept retry and reset, terminal cleanup and reporting, clock failure, retry interruption, and close waking the backoff. The follow-up red reproduced five failures. All twelve listener tests and the full app and lanlink suites passed with `9527a803`.

Status: closed.
