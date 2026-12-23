# T02 actor coverage mapping (stage 3)

Evidence is actor-level or production-loopback unless a reducer rule is named. The source-of-truth coverage checklist remains the 39-row deleted-test mapping; this file records where each ported behavior is exercised.

| Rows | Ported coverage |
| --- | --- |
| 1 | `ActorReceiverReviewCoverageTest.receiver_actor_emits_received_then_started_and_never_navigates_twice` (RECEIVED then STARTED order), `ProductionHandoffLoopbackTest` (real QR/session/launch/Playing) |
| 2 | `receiver_actor_session_closed_during_cache_blocks_navigation_and_post_close_status` |
| 3 | `receiver_actor_revoked_grant_and_profile_mismatch_locked_unsupported_reject_without_nav` |
| 4 | `receiver_actor_rejects_busy_second_peer_and_preserves_first_active_operation` |
| 5 | `ProductionHandoffLoopbackTest.production_wired_e2e_send_quote_approve_launch_and_playing` |
| 6 | `actor_preflight_cache_drops_drm_and_budget_reject_before_consent`, `actor_ineligible_contexts_never_offer_or_persist` |
| 7 | `ProductionHandoffLoopbackTest` strict operation-id status waits + reducer rule 17 |
| 8 | `actor_consent_deadline_60s_and_launch_deadline_10s_after_send` |
| 9 | `actor_stale_session_and_late_callbacks_cannot_touch_new_operation`, `actor_effect_completion_after_profile_end_cannot_resurrect_or_launch` |
| 10 | `actor_preflight_cache_drops_drm_and_budget_reject_before_consent` |
| 11 | `actor_preflight_cache_drops_drm_and_budget_reject_before_consent` (>60k budget) |
| 12 | `ProductionHandoffLoopbackTest` second send after SUCCESS, FAILURE, and RECONNECT + active-consent busy |
| 13 | `ProductionHandoffLoopbackTest` active-consent second send preserves prompt/deadline |
| 14 | `actor_stale_session_and_late_callbacks_cannot_touch_new_operation`, `ProductionHandoffLoopbackTest` same-id send |
| 15 | Reducer rules 04/05 + `actor_second_send_preserves_active_deadline_and_dead_handle_is_inert` |
| 16 | `actor_send_failure_and_disconnect_end_once_and_ignore_late_status` (local end once, no retry) |
| 17 | `actor_second_send_preserves_active_deadline_and_dead_handle_is_inert` dead handle callbacks inert |
| 18 | `actor_second_send_preserves_active_deadline_and_dead_handle_is_inert` |
| 19 | `ProductionHandoffLoopbackTest` reconnect during consent + `actor_send_failure_and_disconnect_end_once_and_ignore_late_status` |
| 20 | `actor_second_send_preserves_active_deadline_and_dead_handle_is_inert` late decision after terminal; double tap Play here in `HandoffActorStage3Test` |
| 21 | `ProductionHandoffLoopbackTest` reconnect during prompt clears owner/terminal |
| 22 | `actor_effect_completion_after_profile_end_cannot_resurrect_or_launch`; `HandoffActorCoreTest.mailbox_stays_responsive_while_irreversible_io_is_blocked_and_drops_invalidated_completion` |
| 23 | `HandoffActorCoreTest.bounded_effect_queue_rejection_is_reported_and_never_hangs` |
| 24, 32 | `actor_ineligible_contexts_never_offer_or_persist` (pinned/auth/grant/eligible/authorized/locked) |
| 25, 33 | `receiver_actor_persist_write_failure_declines_and_next_consent_uses_fresh_binding_id` explicit visible/resumed gate; both approval orders in production loopback |
| 26 | `ProductionHandoffLoopbackTest` + `ProfileBindingStoreTest` |
| 27 | `actor_ineligible_contexts_never_offer_or_persist` locked context; declined consent paths in production loopback |
| 28 | Real QR/current `peer-*` store in `ProductionHandoffLoopbackTest`; `ProfileGateTest`/`ProfileBindingStoreTest` |
| 29 | `actor_profile_change_revokes_binding_and_ends_without_late_reuse` |
| 30 | `receiver_actor_persist_write_failure_declines_and_next_consent_uses_fresh_binding_id` fresh ID; `receiver_actor_replayed_decision_and_cross_session_callbacks_are_fenced`; `receiver_actor_consent_timeout_60s_declines_without_persist_or_launch` |
| 31 | `receiver_actor_persist_write_failure_declines_and_next_consent_uses_fresh_binding_id` decline/no store then fresh one-shot approval |
| 34 | `receiver_actor_replayed_decision_and_cross_session_callbacks_are_fenced` fresh quote ID + unquoted/replayed decision |
| 35 | `receiver_actor_rejects_busy_second_peer_and_preserves_first_active_operation` two peers with colliding session ids |
| 36 | `receiver_actor_replayed_decision_and_cross_session_callbacks_are_fenced`, `receiver_actor_consent_timeout_60s_declines_without_persist_or_launch` |
| 37 | `receiver_actor_emits_received_then_started_and_never_navigates_twice`, `receiver_actor_revoked_grant_...` |
| 38 | `receiver_actor_rejects_busy_second_peer_...`, `receiver_actor_session_closed_during_cache_...` |
| 39 | `receiver_actor_revoked_grant_and_profile_mismatch_locked_unsupported_reject_without_nav` (locked/mismatch/unsupported statuses, zero navigation) |
| 5 local clear | `TvLinkHandoffHostTest.terminal_cant_play_card_stays_until_dismiss_retry_or_next_send` (retained NOT_READY/TIMEOUT, clear on Dismiss/next send) |

Additional invariant tests: `receiver_actor_acceptance_wins_when_navigation_port_throws_after_accept` (confirmed acceptance after port exception emits STARTED only), `HandoffActorCoreTest.close_session_prevents_queued_irreversible_action_from_running`.
