# 052 · A late callback could repopulate stopped discovery hints

The app cleared hints when discovery stopped or the last trusted peer was removed, but its resolution callback still accepted an endpoint after the clear. No endpoint is authenticated by discovery. The visible symptom would be a reconnect hint surviving past the lifetime of its browse.

`inactive_discovery_cannot_republish_a_late_resolution` checks that stopping clears existing hints, causes an in-flight result to be ignored, and allows a new result after browsing resumes.

The regression failed before the fix and passed, with the other two hint checks, at `6eb91a5a`.

Status: closed.
