# TV Link invariants

Record one line per invariant with the executable guard that enforces it.

- Prepared pre-commit activates only after both staged capabilities are ready and refuses invalid readiness. Guarded by `test_bootstrap_readiness.py`.
- Staged validation sees the caller Git identity while bootstrap remains a checkout-local opt-in. Guarded by `test_staged_hook_preserves_caller_git_identity` and `test_bootstrap_opt_in_ignores_caller_git_config`.
- Bootstrap registry entries conform to the declared schema and use unique test IDs. Guarded by `test_bootstrap_registry.py`.
- The Android gate runs only with JDK 17, a resolvable SDK and a full clone. Guarded by `tools/guardrails/android_gate.py` and `test_android_gate.py`.
- Noise consumers receive only the verified private artifact. Guarded by `noise_runtime_wiring_ignores_stale_legacy_jar`.
- Independent Noise fixture records are hash-pinned and read with their own prologue keys. Guarded by `noise_xxpsk3_vector` and `noise_transport_matches_independent_vectors`.
- New feature and fix commit messages identify distinct gatekeeper and implementer IDs; test commits identify the gatekeeper. Guarded by `test_role_trailers.py` and the commit-message hook.
- Incomplete handshake hash and split operations report `NoiseException` for both handshake patterns. Guarded by `incomplete_handshake_hash_reports_noise_exception`, `incomplete_handshake_split_reports_noise_exception`, and `noise_clears_owned_secrets`.
- The artifact transformer uses JDK 17 or rejects the host before running. Guarded by `test_transformer_jdk.py`.
- Rejected handshake inputs leave no copied key material. Guarded by `handshake_constructor_does_not_leave_failed_key_copies`.
- Invalid reconnect pins leave owned copies cleared and preserve caller buffers. Guarded by `ik_requires_both_pinned_keys`.
- Artifact verification skips unchanged inputs, rejects tampering and allows output relocation. Guarded by `noise_verifier_is_up_to_date_and_detects_changed_artifact` and `noise_artifact_output_location_does_not_invalidate_build_cache`.
- Manual endpoint parsing rejects malformed IPv6 and misplaced embedded IPv4 tails. Guarded by `manual_endpoint_rejects_ambiguous_input`.
- Saved Unicode peer names survive reload. Guarded by `unicode_peer_name_survives_relaunch`.
- Failed trust replacement preserves prior state and a legacy backup is recovered. Guarded by `failed_replacement_preserves_previous_trust` and `legacy_backup_is_recovered_on_relaunch`.
- Trust writes reject entries beyond read limits and corrupted trust requires repair. Guarded by `oversized_peer_fields_are_rejected_without_losing_trust` and `modified_trust_bytes_require_repair`.
- Common unqualified crypto implementation patterns in product source are rejected at staging. Guarded by `test_crypto_policy.py`; review remains necessary for other patterns.
- Trust reads are bounded and I/O failures require repair. Guarded by `oversized_trust_file_is_rejected_before_bulk_read` and `unreadable_trust_path_requires_repair`.
- Failed forget preserves trust; its close callback runs outside the store lock. Guarded by `failed_forget_keeps_peer_and_returns_false` and `forget_callback_runs_outside_store_lock`.
- Identity replacement clears old owned key bytes; peer text limits use UTF-8 bytes. Guarded by `replacing_identity_clears_old_private_key` and `peer_text_limits_use_utf8_bytes`.
- Discovery resolves are serial before API 34 and capped at eight thereafter. Guarded by `nsd_serial_resolves_pre34` and `nsd_modern_resolves_are_bounded`.
- QR issuance alone never marks pairing ready. Guarded by `tv_pairing_qr_state`.
- Foreground discovery releases its multicast lock on stop and on start or stop failure. Guarded by `ForegroundDiscoveryTest`.
- Pairing URIs have bounded lengths and lifetimes, and production lanlink sources prohibit direct InetAddress references. Guarded by `pairing_uri_enforces_length_and_ttl_before_decoding`, `pairing_uri_accepts_exact_limits_and_rejects_multibyte_overflow`, and `test_pairing_dns_lint.py`; reflective access still requires review.
- Pairing URI test helpers mutate the first and later query fields. Guarded by `pairing_uri_fixture_mutates_first_and_later_fields`.
- Resolver lint inspects executable Kotlin string templates. Guarded by `test_forbids_resolver_calls_and_imports_in_codec_and_wrapper`.
- Successful pairing transfers working transports for authenticated acknowledgement. Guarded by `pairing_exchange_authenticates_both_peers`.
- Discovery resolve callbacks emit at most once per request and do not hold the discovery state lock. Guarded by `android_nsd_ignores_duplicate_resolve_callback` and `android_nsd_callback_does_not_hold_discovery_lock`.
- TV Link state stays under the canonical no-backup directory. File mode relies on the app umask 077 with no explicit chmod. Guarded by `state_uses_no_backup_directory_and_private_permissions`, `backup_rules_do_not_name_tv_link_paths`, and `storage_sources_do_not_log`.
- TCP binding reuses the lanlink codec and timed inbound transport. Invalid headers stop before body reads, and deadlines close pending socket reads. Frame writes are serialized and coalesced, a partial send closes the stream, and both deadline consumers share the lanlink timeout. Guarded by `TvLinkSocketSafetyTest` and `TvLinkSocketSendRecoveryTest`.
- A new red requires a staged task spec change or a valid explicit task-section trailer in both the message hook and trusted CI history audit. Guarded by `test_red_spec_policy.py`.
- Receiver callbacks assert main-thread use, keep the listener eligible only for authorized app hosts, and invalidate and stop synchronously on fence or final stop. Guarded by `ReceiverForegroundTest`.
- Receiver accept recovery backs off and reports terminal failure after shutdown. Clock and interruption failures also close and report, and normal close wakes retry. Guarded by `ReceiverAcceptRecoveryTest`.
- Each red must have its specification in its own commit tree. A later task spec cannot repair it. Guarded by `test_ci_rejects_later_spec_for_an_earlier_red`.
- Android framework NSD end callbacks belong to their browse session. Stale callbacks leave the replacement session alone, and a failed current start releases multicast once. Guarded by `FrameworkNsdLifecycleTest`.
- Android discovery ignores late endpoint resolutions while inactive and clears existing hints on stop. Guarded by `inactive_discovery_cannot_republish_a_late_resolution`.
