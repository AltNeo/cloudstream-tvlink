# T02 · Phase 1 phone-to-TV handoff

Status: **SPEC ONLY** on `tvlink/t02-spec` (from `e42fac07e`). No implementation, build, device check or screenshot has been run for this spec. Production work goes on `tvlink/t02-handoff` from `e42fac07e` in its own worktree. No push.

Scope source: `design/lanlink/ARCHITECTURE.md` §2, §5, §6, §12, §13 (P1). In scope: Direct links, URL subtitles, headers, portability check, `TvLauncher`, header-cache write, profile gate, clear phone states for sending / playing on TV / can't play and why. Out of scope: remote control (P2), ResolveRequest/siblings/next-prev (P3), sync records/frontiers/profile-binding UI (P4), relay, extensions, DRM/playlist/torrent caps, pairing UX changes.

## User flow and exact visible words

### Phone (all P1 handoff copy is phone-only)

1. Phone is paired and connected to the TV; both active profiles are unlocked and were bound at pairing.
2. On a movie or episode result, tap **`Send to TV`**. If more than one TV is ready with `play`, show the sheet title **`Send to TV`** and one row per TV using the saved TV name verbatim (e.g. `Living Room TV`); unavailable rows show **`Open CloudStream on TV`**. With one ready TV, send to it directly.
3. While the status is Sending: **`Sending to {TV}...`** (e.g. `Sending to Living Room TV...`).
4. Accepted and started by TV: **`Playing on {TV}`** (e.g. `Playing on Living Room TV`).
5. Rejected or aborted: headline **`Can't play on {TV}`**, followed by exactly one reason line:

| Phone reason | Exact reason line |
|---|---|
| `not_ready` | `Open CloudStream on TV` |
| `profile_locked` | `Unlock the TV profile` |
| `profile_mismatch` (with detail) | `Switch TV profile to {profile}` |
| `profile_mismatch` (no detail) | `Switch the TV profile` |
| `unsupported` | `This link can't play on TV` |
| `busy` | `TV is busy` |
| phone-side `requires_phone` | `This link needs the phone` |
| phone-side `disconnected` | `TV disconnected — play here?` |
| phone-side `timeout` | `TV didn't answer` |
| phone-side `phone_profile_locked` | `Unlock this phone profile to send` |
| phone-side `no_links` | `No playable links found` |

The status surface is a non-blocking phone overlay/banner on the current screen; it must not open the phone player during a successful handoff. `Playing on {TV}` stays visible until the next phone action/back or session end. Credentials, URLs, headers and cookies never appear in this UI, its state `toString()`, or logs.

### TV (no new P1 copy, no confirmation, no remote press)

TV must not show a Sending/Playing/Can't-play dialog. On an accepted handoff while MainActivity is foregrounded and RESUMED, it silently opens the upstream player. Exact TV-visible words come from upstream and the handoff metadata:

- Player movie title: `{WireHeader.name}`; episode label: `{WireEpisode.headerName}` and show title `{WireHeader.name}` as upstream renders them.
- Home section heading: `Continue Watching` (existing string resource); card title `{WireHeader.name}`; episode metadata from `{WireEpisode.season}`, `{WireEpisode.episode}`, `{WireEpisode.name}`/header as upstream renders them.
- A rejected handoff leaves TV on its current screen with no new TV text; only the phone shows the reason.
- TV Link Settings pairing copy stays owned by the T01 pairing UX merge; P1 adds no TV string there.

## Real code constraints found in the tree

- `:lanlink` `WireCodec` currently knows only `Hello` and `Bye`; unknown `t` returns `WireMessage.Ignore`. `TvLinkReceiverRuntime.runLiveSession` currently consumes only `Hello`/`Bye`; its `dispatchGate` is per-session/authorization, not per-peer grant. The phone `LiveSession` monitor only tests for terminal `Bye`/`VersionMismatch` and exposes no send API. All three must be extended for `Handoff`/`HandoffStatus`.
- Receiver dispatch is serialized by `ReceiverDispatchAuthorization` and must stay inside `dispatchGate.dispatch(session)` with current authorization, pinned peer and a fresh `play` grant check; a denied action must not call the launcher.
- `NoiseTransport` is single-thread owned per direction; phone reads run on the session monitor thread. All phone handoff writes/status reads must share the existing transport lock/one writer and never run on the main thread.
- `MainActivity` already calls `TvLink.attach(this)` (H3); H1, H2, H3, H5 and H6 are present. Only **H4** in `GeneratorPlayer.kt` is still needed and must be a tiny fenced `// region TvLink` block plus the minimum call to it; no other upstream edit is allowed. Settings activity is a different activity, so a handoff while it is foregrounded is `not_ready`.
- `TvLink.kt` tracks eligible activities but does not expose “MainActivity is RESUMED” or the active account snapshot to the receiver. Add that inside the tvlink package through the existing lifecycle observers, not in upstream.
- Continue Watching requires `DOWNLOAD_HEADER_CACHE/<parentId>` to contain `DownloadObjects.DownloadHeaderCached` (`HomeViewModel.getResumeWatching` drops items without it). Existing writers use `CloudStreamApp.setKey(DOWNLOAD_HEADER_CACHE, id, header)`; the cache is global, while resume rows are under the current account. Write the cache off-main and verify it is readable before navigating; profile-gate first so the wrong profile is never written.
- Profiles have no stable UUID: `DataStoreHelper.selectedKeyIndex`, `DataStoreHelper.getCurrentAccount()` and `Account(keyIndex, name, lockPin, ...)`. P1 binds the snapshot at pairing and fails closed on lock/mismatch; P4 replaces the lifecycle with full bindings/generations.
- `GeneratorPlayer.newInstance(generator, 0, syncData)` keeps the generator in an in-process map keyed by a Bundle uuid; P1 launches on the main thread via `Activity.navigate(R.id.global_to_navigation_player, ...)` with a fixed `NavOptions`. `RemoteLinkGenerator` must set `hasCache=false`; upstream sorts by `VideoState.sortLinks`, so the H4 port supplies a one-shot forced initial link.
- `CS3IPlayer.createVideoSource` applies `ExtractorLink.headers` as default request properties to every request, including redirects, and there is no H1–H6 hook to make cookies/Authorization origin-scoped in the player. **P1 fails closed on credential headers**: phone portability marks a link/subtitle with `Cookie`, `Set-Cookie`, `Authorization` or `Proxy-Authorization` as `requiresPhone` (or drops that subtitle), and TV rejects such headers as `unsupported`. Non-credential headers, `Referer` and URL subtitles are still preserved per source/subtitle. This is a deliberate P1 security deviation from §6.2 credential forwarding until a host-scoped transport/player hook is approved.
- Upstream hooks used for portability: `APIHolder.getApiFromNameNull(source)`, `MainAPI.getVideoInterceptor(link)`, `MainAPI.extractorVerifierJob(extractorData)`, `WebViewResolver.webViewUserAgent`, `USER_AGENT`, `ExtractorLink`/`DrmExtractorLink`/`ExtractorLinkPlayList`, `SubtitleData.origin == URL`, `ResultEpisode`, `DownloadHeaderCached`.

## Wire DTO contract (v1 P1)

New pure Kotlin DTOs in `lanlink`; no upstream classes on the wire. `WireCodec` validates on both encode and decode. Limits and name rules live in `HandoffLimits`/`HandoffValidation` (no crypto changes; reuse the qualified Noise IK/XXpsk3 sessions as-is).

- `WireLink` sealed interface: default fields `name`, `source`, `quality`, `headers: Map<String,String>`, `referer`; only `@Serializable data class Direct(..., url, type: WireLinkType /* VIDEO, M3U8, DASH */, audio: List<WireAudio>)` in P1. DRM/Playlist/Torrent stay unmapped/dropped.
- `WireAudio(url, headers)`; `WireSub(url, originalName, nameSuffix, mimeType, languageCode?, headers)` (URL subtitles only).
- `WireHeader(apiName, url, type: WireMediaType, name, poster?, id)`; `WireMediaType` covers the `TvType` names used by mapper and round-trips `Movie`/`TvSeries` plus other scalar values by name.
- `WireEpisode(headerName, name?, poster?, episode, seasonIndex?, season?, data, apiName, id, index, position, duration, isFiller?, tvType, parentId, videoWatchState, totalEpisodeIndex?, airDate?, runTime?)`; score/description may be null on TV.
- `ProfileBindingRef(peerId, phoneAccountKeyIndex, tvAccountKeyIndex, bindingGen)`: phone sends its stored binding snapshot; TV compares to its stored local binding. All indices/gens non-negative.
- `Handoff(id, leaseGen, profile, header, episode, siblings: List<WireEpisode>? = null, links, subs, preferredLink: Int?, startPositionMs: Long?)`. P1 sets `leaseGen = 0`, `siblings = null`; receiver ignores `siblings`/does not resolve (P3). `preferredLink` must index a link when non-null.
- `HandoffStatus(id, state: HandoffState /* RECEIVED, STARTED, REJECTED */, reason: HandoffReason? = null, reasonDetail: String? = null)` with snake_case reason values `not_ready`, `profile_locked`, `profile_mismatch`, `unsupported`, `busy`. `reason` required iff `REJECTED`; detail is optional profile name only, max 64 UTF-8 bytes, no controls/URLs.

Bounds in `HandoffValidation`: max 64 links, 64 subs, 16 audio, 64 header entries, 32 header name bytes, 4096 header value bytes, 8192 URL bytes, 256 title/name bytes, 256 `reasonDetail` bytes, 1 MiB total body; reject blank ids/URLs, control characters/CR/LF in names/headers, non-http(s) URLs, loopback hosts (`localhost`, `*.localhost`, `127.0.0.0/8`, `::1`), `content://`, `file://`, and credential header names case-insensitively. Reject malformed required fields. Unknown message types remain `Ignore`; unknown JSON keys remain ignored.

## Testable non-UI contracts

- `PortabilityCheck`: pure decision per `ExtractorLink` given provider capability lookup (`overridesVideoInterceptor`, `overridesExtractorVerifier`) and header map: `requiresPhone` for interceptor override, `extractorData != null && verifier override`, local/non-http URLs, credential headers; `unsupported` for `DrmExtractorLink`, `ExtractorLinkPlayList`, torrent/magnet types; otherwise sendable `Direct`. Counts are returned without URLs/headers; dropped links never enter a Handoff.
- `WireMapper`: maps sendable `ExtractorLink`s (VIDEO/M3U8/DASH), URL `SubtitleData`s and clicked `ResultEpisode`/`DownloadHeaderCached` metadata; preserves `referer` and non-credential headers per link/sub/audio; never logs or stringifies URLs/headers; returns preferred index pointing at first sendable link.
- `PhoneRequestHeaders`: keeps non-credential headers and referer; uses `WebViewResolver.webViewUserAgent` only where allowed by policy, otherwise app UA; drops credential headers; no cookie/header/URL logging. Tests use only `.example` placeholder URLs and placeholder tokens.
- `ProfileBindingStore`: atomic private file under `noBackupFilesDir/tvlink/` (`handoff-bindings.bin`), bounded + digest-validated, keyed by peerId; stores phone/TV `keyIndex`, profile name/image snapshot and `bindingGen=1`; corrupt/oversize/wrong-digest fails closed to no binding. Pairing success captures both sides’ current unlocked profiles; locked/missing profile stores no binding (pairing itself unchanged). Phone and TV both store their local binding; handoff carries `ProfileBindingRef`.
- `ProfileGate`: pure `(ref, storedBinding, activeProfile) -> APPROVED | profile_locked | profile_mismatch`; requires active profile `lockPin == null`, matching bound key/name/image snapshot, matching generation, and nonblank peer binding. Mismatch detail is the stored bound TV profile name only.
- `TvLauncher`: requires `MainActivity` RESUMED, unlocked active profile matching binding, no launch in flight (else `busy`); writes header cache with `DownloadHeaderCached(apiName,url,type,name,poster,id,cacheTime=now)` before playback; builds `RemoteLinkGenerator(listOf(clickedEpisode))`; navigates with fixed `NavOptions`; returns `STARTED` only after navigation to `navigation_player` is accepted; failures return `REJECTED` with one of the five wire reasons. Runs header write off-main and navigation on main; cleans forced-link state once.
- `ReceiverHandoffHandler`: rejects missing `play` grant/pinned peer/unauthorized session without calling launcher; emits status frames on the session; ignores duplicate/stale ids; ensures only one launch at a time.
- `HandoffCoordinator`: phone state machine `Idle -> Sending -> Playing | Can'tPlay`; correlates status by handoff id, ignores unknown/stale ids, maps disconnect to `disconnected`, 10 s timeout to `timeout`, phone profile mismatch/lock to `phone_profile_locked`, zero sendable links to `no_links`; exposes exact phone words above as pure functions; no URL/header storage/logging. `HandoffSessionRuntimeTest` exercises real loopback session send/status with bounded waits.

## Small sequenced tasks

Pairing fix keeps priority on devices/Sonnet/tester; all Gradle builds and device use are serialized. Non-UI tasks may start after the spec gate now. UI starts only after `tvlink/t01-pairing-ux` merges and is merged/rebased first.

| Task | Exact files (edit only these) | Exact test names | Routed model |
|---|---|---|---|
| **P1.1** Wire DTOs/codec | `lanlink/src/main/kotlin/com/lagradost/cloudstream3/lanlink/wire/HandoffWire.kt` (new); `lanlink/src/main/kotlin/com/lagradost/cloudstream3/lanlink/wire/WireProtocol.kt`; `lanlink/src/test/kotlin/com/lagradost/cloudstream3/lanlink/wire/HandoffWireTest.kt` (new) | `handoff_round_trip_direct_subs_headers`, `handoff_status_round_trip_and_reasons`, `handoff_rejects_missing_or_bad_fields` | Author Ember `pi/opencode-go/muse-ember-1.1`; Flash review `pi/opencode-go/deepseek-v4.1-flash` high |
| **P1.2** Validation, URL rules, header policy | `lanlink/src/main/kotlin/com/lagradost/cloudstream3/lanlink/wire/HandoffValidation.kt` (new); `WireProtocol.kt`; `lanlink/src/test/kotlin/com/lagradost/cloudstream3/lanlink/wire/HandoffValidationTest.kt` (new) | `handoff_rejects_unplayable_urls_and_credentials`, `handoff_enforces_size_and_count_limits`, `header_policy_is_case_insensitive` | Author `pi/deepseek-scheduled/deepseek-smart` high; security review Sonnet later |
| **P1.3a** Portability check | `app/src/main/java/com/lagradost/cloudstream3/tvlink/handoff/PortabilityCheck.kt` (new); `app/src/test/java/com/lagradost/cloudstream3/tvlink/handoff/PortabilityCheckTest.kt` (new) | `portability_requires_phone_for_interceptor_verifier_and_local_urls`, `portability_drops_drm_playlist_torrent_and_credentials`, `portability_counts_without_urls_or_logs` | Author `pi/deepseek-scheduled/deepseek-smart` high |
| **P1.3b** Wire mapper | `app/src/main/java/com/lagradost/cloudstream3/tvlink/handoff/WireMapper.kt` (new); `app/src/test/java/com/lagradost/cloudstream3/tvlink/handoff/WireMapperTest.kt` (new) | `mapper_maps_direct_m3u8_dash_and_url_subs_with_headers`, `mapper_drops_unmappable_and_sets_preferred_index`, `mapper_round_trips_movie_and_episode_metadata` | Author Ember `pi/opencode-go/muse-ember-1.1`; Flash review high |
| **P1.3c** Phone headers | `app/src/main/java/com/lagradost/cloudstream3/tvlink/handoff/PhoneRequestHeaders.kt` (new); `app/src/test/java/com/lagradost/cloudstream3/tvlink/handoff/PhoneRequestHeadersTest.kt` (new) | `phone_headers_keep_referer_and_noncredential_headers`, `phone_headers_drop_credentials_and_never_expose_values` | Author `pi/deepseek-scheduled/deepseek-smart` high |
| **P1.4** Profile binding/store/gate | `app/src/main/java/com/lagradost/cloudstream3/tvlink/handoff/ProfileBindingStore.kt` (new); `ProfileGate.kt` (new); `app/src/test/java/com/lagradost/cloudstream3/tvlink/handoff/ProfileBindingStoreTest.kt` (new); `ProfileGateTest.kt` (new) | `profile_binding_round_trip_and_bounds`, `profile_binding_corrupt_or_oversize_fails_closed`, `profile_gate_accepts_bound_unlocked_profile`, `profile_gate_rejects_mismatch_locked_and_stale_generation` | Author `pi/deepseek-scheduled/deepseek-smart` high; security review Sonnet later |
| **P1.5** Remote generator + H4 port | `app/src/main/java/com/lagradost/cloudstream3/tvlink/handoff/RemoteLinkGenerator.kt` (new); `app/src/main/java/com/lagradost/cloudstream3/tvlink/PlayerRemotePort.kt` (new); `app/src/main/java/com/lagradost/cloudstream3/ui/player/GeneratorPlayer.kt` (H4 tiny fenced region + one initial-link call only); `app/src/test/java/com/lagradost/cloudstream3/tvlink/handoff/RemoteLinkGeneratorTest.kt` (new) | `remote_generator_emits_preferred_and_forced_initial_link_once`, `remote_generator_has_cache_false_and_url_subs_only`, `remote_generator_ignores_siblings_and_resolve_in_p1` | Author Ember `pi/opencode-go/muse-ember-1.1`; Flash review high (upstream scope first) |
| **P1.6** Header cache + TvLauncher | `app/src/main/java/com/lagradost/cloudstream3/tvlink/handoff/HeaderCacheWriter.kt` (new); `TvLauncher.kt` (new); `app/src/main/java/com/lagradost/cloudstream3/tvlink/TvLinkLaunchHost.kt` (new); `app/src/test/java/com/lagradost/cloudstream3/tvlink/handoff/HeaderCacheWriterTest.kt` (new); `TvLauncherTest.kt` (new) | `header_cache_round_trips_download_header_cached_fields`, `tv_launcher_writes_header_cache_before_playback_navigate`, `tv_launcher_rejects_not_resumed_locked_or_profile_mismatch`, `tv_launcher_rejects_busy_and_cleans_forced_link` | Author `pi/deepseek-scheduled/deepseek-smart` high |
| **P1.7** Session wiring, receiver handler, phone coordinator | `app/src/main/java/com/lagradost/cloudstream3/tvlink/handoff/ReceiverHandoffHandler.kt` (new); `HandoffCoordinator.kt` (new); `TvLinkPhoneHandoff.kt` (new); edits `TvLinkReceiverRuntime.kt`, `TvLinkPhoneRuntime.kt`, `TvLink.kt`, `TvLinkReceiverBridge.kt` only as needed for dispatch/binding hooks; tests `app/src/test/java/com/lagradost/cloudstream3/tvlink/handoff/ReceiverHandoffHandlerTest.kt`, `HandoffCoordinatorTest.kt`, `HandoffSessionRuntimeTest.kt` (all new) | `receiver_handoff_requires_live_authorized_pinned_play_grant`, `receiver_handoff_rejects_profile_mismatch_locked_busy_unsupported`, `receiver_handoff_sends_started_only_after_launch`, `phone_coordinator_exact_ui_words_and_timeouts`, `phone_handoff_round_trip_over_live_session_correlates_status`, `phone_handoff_ignores_stale_status_and_disconnect` | Author `pi/deepseek-scheduled/deepseek-smart` high; security review Sonnet later |
| **P1.8** Phone action/status UI | `app/src/main/java/com/lagradost/cloudstream3/tvlink/handoff/SendToTvAction.kt` (new); `app/src/main/java/com/lagradost/cloudstream3/tvlink/TvLinkHandoffOverlay.kt` (new); edit `TvLink.kt` only to register action/overlay; tests `app/src/test/java/com/lagradost/cloudstream3/tvlink/handoff/SendToTvActionTest.kt`, `HandoffUiTextTest.kt` (new) | `send_to_tv_action_visibility_grants_and_player_flags`, `handoff_ui_text_matches_phone_copy_exactly` | Author Sonnet `claude/claude-sonnet-5-5` medium **after pairing UX merge**; Flash review `pi/opencode-go/deepseek-v4.1-flash` high |

No new dependency is planned; use existing Compose, lifecycle, AtomicFile, serialization and test libs. Any dependency request must state the reason and wait for Director approval.

## Build and review gates

1. Sol spec gate on this doc before implementation.
2. Each non-UI task: focused unit test red/green, then relevant Gradle unit suites (`:lanlink:test` for P1.1/1.2; app tvlink tests for P1.3–P1.7). After UI: `./gradlew assemblePrereleaseDebug` plus `:lanlink:test` and app unit tests. Serialize Gradle runs. Use JDK 17/Android SDK from the environment; never commit `local.properties` or local paths.
3. Independent **Sonnet medium** security review of P1.1/P1.2/P1.3c/P1.4/P1.6/P1.7 diffs before Sol’s merge gate: wire validation/bounds, header/credential fail-closed, URL rules, profile gate/binding, session grant/authorization, absence of URL/header/cookie/token logs. No crypto/protocol changes.
4. Flash review of every Ember diff first: check `git diff --stat` against the allowlist and revert stray files before reviewing. H4 must be only the fenced tiny block + one call; no upstream formatting.
5. Privacy scan before every commit: only placeholder hosts (`192.0.2.x`, `tv.example`, `media.example`), names (`Living Room TV`, `Pixel 9`), no real URLs, tokens, cookies, logs, serials, usernames or home paths. Use `.git/info/exclude` for local ignores; never edit upstream `.gitignore`.

## Acceptance (user-visible; all device checks NOT RUN until executed)

All tests use placeholder fixtures and real visible UI. Phone taps only; TV remote keys only (DPAD/CENTER/BACK/HOME), no `input tap`/`swipe`, no `am start` shortcuts, no injected input. Device use and Gradle builds are serialized; pairing work has priority.

1. **TV emulator on the emulator host first** (TV-ish AVD + phone AVD): fresh/clean receiver data (no history), pair via the merged pairing UX, open TV app to Home. On phone choose a test movie not in history, tap `Send to TV`, pick the paired TV when shown. Assert phone visibly shows `Sending to Living Room TV...` then `Playing on Living Room TV`; TV auto-opens the player with the movie title without any TV input; movie plays. Exit playback; TV Home `Continue Watching` contains only that test movie. Repeat with one test episode of a test series; `Continue Watching` shows both entries and episode metadata. Reopen/relaunch TV app and confirm both entries persist. Verify URL subtitle appears/selects and a non-credential header test stream loads. Unit-level `WireMapper`/portability cover M3U8/DASH and headers; device check at least one direct movie and one episode. Screenshots into `/tmp/tvlink-qa/` only.
2. **Real TV** after emulator PASS: use exactly one movie and one episode that are **not already** in TV history. Record existing Continue Watching entries before, pair/test as above, confirm only those two new entries appear, then remove only those two owned test entries using visible UI/app actions. Never clear or edit any other history entry. If a real-TV step cannot be done safely, mark **NOT RUN** and report; do not improvise cleanup.
3. **Rejection reasons visibly on phone**: TV in background/Settings → `Open CloudStream on TV`; TV on different profile → `Switch TV profile to {profile}`; locked TV profile → `Unlock the TV profile`; DRM/torrent/playlist or local/content URL source → `This link can't play on TV` (or `This link needs the phone` for requiresPhone); second handoff while first launching → `TV is busy`; disconnect during send → `TV disconnected — play here?`; timeout → `TV didn't answer`. TV stays silent and on current screen for rejections.
4. **Security/portability evidence**: unit tests prove credential headers (`Cookie`/`Authorization`) are never forwarded or logged, loopback/content/file URLs require phone, provider interceptor/verifier overrides require phone, malformed/oversize handoff rejected before effects, no handler runs without live authorized pinned `play` grant, profile mismatch/locked writes no cache and launches nothing, header cache exists before navigation, URL/header/cookie values absent from state strings/logs/errors.
5. **Visual review**: fresh independent Sonnet reviewer (not the UI author) looks at phone screenshots (action/sheet, Sending, Playing, each Can't-play reason) and TV screenshots (player movie/episode, Home Continue Watching after movie+episode) before merge; anything invisible, clipped, misaligned, focus-trapped or confusing is FAIL. Screenshots stay local and are deleted after review.
6. **Offline evidence rule**: at spec time all builds/unit/device/visual checks are **NOT RUN**. Report PASS/FAIL per step with exact command/device/step and screenshot path; FAIL steps name repro and timebox (2 attempts / 45 min then park in `BACKLOG.md`). Never run an emulator on the build host; never claim results not executed.

## Current status

- Spec commit only; no production branch, implementation, Gradle run, device run, subagent or screenshot.
- P1.1–P1.7 may start after spec gate; P1.8 waits for `tvlink/t01-pairing-ux` merge and the non-UI contracts.
- Known deviations to review at spec gate: P1 credential headers fail closed (`requiresPhone`/`unsupported`) because upstream player headers follow redirects with no H1–H6 host-scope hook; P1 profile binding is pairing-time snapshot with fail-closed generation, with full binding lifecycle deferred to P4; P1 `siblings` null and no ResolveRequest (P3).
