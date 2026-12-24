# P2 CW phone-resolve (missing extension) — design

Director ruling: a TV Continue Watching card whose provider extension is missing on the TV asks one connected phone to resolve the exact episode, then reuses the existing handoff/consent/navigation path. No phone picker, no new phone UI, no second send path, no new actor framework, and no header cache write for this path.

## Hook
- H9 is one line in `SearchHelper.handleSearchClickCallback`, `SEARCH_ACTION_PLAY_FILE` + non-download `ResumeWatchingResult` else branch, immediately before `loadSearchResult`: `if(com.lagradost.cloudstream3.tvlink.TvLinkContinueWatching.tryResume(activity,card)) return`.
- Helper returns false for phone role, downloads, and when the TV already has the provider installed (existing TV passthrough unchanged). Eligible TV missing-provider clicks with no live phone are consumed with `Open CloudStream on your phone to keep watching`.

## Phone choice and request
- No picker: use the live authenticated play-granted phone that last had an accepted handoff for this title (`parentId`) if connected; otherwise the most recently connected live eligible phone, deterministic by connection order then peer id.
- Options are `ContinueWatchingRequest{requestId, apiName, url, name, type, parentId, episodeId, episode, season, positionMs, durationMs}`, optional `ContinueWatchingCancel{requestId}` and `ContinueWatchingResult{requestId, code}` using the existing authenticated encrypted session. Old builds ignore the new envelope types/fields. Messages are bounded and redacted in toString/logs; no URL/header values are logged or stored.
- One request at a time. A new click cancels/replaces the old request before choosing/showing no-phone. Cancel/Back/timeout 60 s/session close/profile change clear the pending request. TV dialog is a simple AlertDialog `Asking <phone> to open this…` with Cancel focused; Console/DPAD focus Cancel, Back cancels. Programmatic dismissal when existing profile approval appears never invokes Cancel.

## Correlation and fencing
- `Handoff` gains optional bounded opaque `correlationId` (redacted, old peers ignore). `SendToTvRequest` carries optional `correlationId` and transient `headerOverride`; the existing phone handoff actor copies correlation into the wire Handoff and uses `headerOverride` in preflight instead of reading/writing phone header cache.
- TV `ContinueWatchingCore` keeps one pending entry: `requestId`, parent/episode/season selectors, exact peer/session token/generation, profile snapshot, deadline.
- Handoff receipt validates correlation, exact peer/session/profile, `header.id == parentId`, and episode `parentId/id/episode/season`. Wrong/stale/late handoffs are rejected before the actor (best-effort existing unsupported status) and never launch.
- The same exact checks run at the resume-position writer's `beforeWrite` fence (no position write when cancelled/stale) and atomically at final navigation commit (`claimNavigation`), which consumes the correlation once and prevents replay even with a different handoff id. Cancel/new click before final commit prevents navigation; once navigation has committed/cancelled answers cannot undo it.
- Normal accepted handoffs (no correlation) still record their sender phone for future title selection.

## Phone resolution
- Captures phone active profile before resolving; checks installed extension by exact `apiName`; missing -> result `missing_extension` (TV exact copy `Your phone doesn't have the extension for this title`).
- Loads provider page on phone with `APIRepository` under the current profile (no account auto-switch), selects the exact episode using the same upstream numbering/dedupe/season-display rules as `ResultViewModel2` (normalized null episode numbers, never episode 1 fallback), resolves links/subtitles through the existing repo generator, and verifies target/profile still unchanged before calling existing `TvLinkPhoneHandoff.send(peerId, SendToTvRequest(..., correlationId, headerOverride))`.
- Missing exact episode -> `episode_not_found` (TV exact copy `Couldn't find this episode on your phone`); other resolution failure -> `resolve_failed`. No phone UI is added; existing consent/profile approval and grant checks stay.
- Resolver closes request ids on completion/cancel/replace; concurrent link/sub callbacks are synchronized. TV saved position is retained with the existing farther-wins rule; TV requested position is carried as fallback when phone has no saved position.
- 60 s timeout or old phone with no reply shows `Your phone didn't answer. Open CloudStream on your phone and try again.`
- All outbound TV sends (request/cancel) go through one small FIFO daemon lane off main/actor; stale queued requests are skipped immediately before send, while cancels for captured old request ids stay ordered.

## Tests
- Wire round-trip/validation/redaction + Handoff correlation.
- Core selection/replace/cancel/receipt/before-write/claim-once/wrong title/episode/profile/session/timeout/exact copy.
- Phone resolver missing extension/exact episode/raw-null numbering/profile change/cancel/replace/transient header.
- Outbound FIFO lane delayed-A/replacement-B ordering and stale request skip.
- Production-wired loopback: real phone handoff actor/transport -> TV receiver port/hook -> receipt/before-write/claim/navigation; success exact episode + farther saved position, cancel before write, cancel at final claim, timeout then late handoff rejected, failing phone cache proves no header-disk use.
