# 045 · Storage wiring omitted trust and directory checks

Opus blocked the storage red because it checked the identity location and permissions without persisting a peer or checking the TV Link directory. A store could pass while putting trust in the wrong location or exposing it through broad file permissions.

The strengthened instrumentation test verifies the canonical no-backup path, directory permissions, and exact owner-only mode on trust and any atomic sidecars. Host policy tests reject TV Link paths in both platform backup descriptors and logging calls in the storage sources.

Status: open until the strengthened test runs on Android.
