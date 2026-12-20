# 020 · Artifact verifier and relocatable task inputs

The artifact verifier reruns on an unchanged input, and absolute output paths prevent reuse of an otherwise identical generated artifact in another build directory. The red cases `noise_verifier_is_up_to_date_and_detects_changed_artifact` and `noise_artifact_output_location_does_not_invalidate_build_cache` reproduce both behaviors. A verifier stamp must not mask tampering.

Both red cases, the full JVM suite and dependent app tests passed on green `43543a04`, with the registered trust-store reds excluded.

Status: closed.
