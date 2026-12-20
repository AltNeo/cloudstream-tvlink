# 056 · Receiver dispatch green shipped an unsynchronized security gate and left the wiring unused

Opus blocked `5ddc68cf..96a73322` at green strike one. The security gate had no synchronization, no live runtime caller, and retained every closed session indefinitely.

The revised reds exercise dispatch and registration against cross-thread fencing, bound retained session metadata, and use real pinned sessions to check dispatch, fencing and forget. A wiring guard also checks the app, service, runtime and store boundaries.

Status: open until verified on green.
