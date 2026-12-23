# T02-UX · Send discoverability and connected play choice

Status: **UX SPEC APPROVED; CODING BLOCKED until Track B actor stage merges into the UX branch**. H7 is **explicitly approved** (not merely in principle): `ResultViewModel2.kt` `ACTION_CLICK_DEFAULT` else branch only, max 8 changed lines including import + fence; actual callback signature must compile within that budget, no other upstream file without new approval. This task is doc-only: no product/upstream edits, builds, devices, or commits now. Merge **after** Track B core, not in the running correction round. Do not touch the actor branch here.

## Scope

- **In:** phone `Send to TV` visibility/flow for paired TVs (connected or not), multi-TV policy, `Connecting` UX, Retry/Play here/cancel, connected normal Play-tap choice + H7 hook contract, actor API needs, tests/acceptance.
- **Out:** connection-drop root cause/runtime fix (separate QA +25 min; no guessing/fold-in), pairing protocol/UX, TV launch/consent protocol, default-player setting changes, actor-core implementation now, any upstream beyond approved H7.

## Phone flow and exact words

All phone text is display-only. `{TV}` is the saved TV name after existing target-name sanitization/bounds: `BindingConsentText.clean(raw, "TV")` (<=64 code points, control/format/separator chars stripped; never raw/“verbatim”). Example `Living Room TV`.

### 1. Send to TV visibility and offline send

- **0 paired TVs:** `Send to TV` hidden.
- **>=1 paired TV:** `Send to TV` always shown on movie and episode result actions, regardless of connection/grant state; never hidden. Paired visibility is separate from live readiness.
- **1 paired TV:** tap starts it directly. **>1 paired TVs:** always show `Send to TV` picker with one enabled row per paired TV: sanitized saved name plus readiness `Connected` (live pinned authenticated session with `play` grant), `Not connected` (no live session), or `No play permission` (live, no `play` grant).
- Selecting **Not connected** shows exact **`Connecting to {TV}...`**, asks core session owner to reconnect that saved peer with **one absolute 10 s deadline**, then on a fresh authenticated pinned session re-checks grants/profile gate and continues the same send/consent operation without a second Send tap. Connect failure/10 s expiry shows exact **`Can't reach {TV}. Open CloudStream on the TV and try again`** with **`Retry`** and explicit **`Play here`**; card remains until user action. `Retry` starts a new operation (new id + new 10 s deadline) with held request; `Play here` is explicit only, never automatic; Dismiss/Back cancels. Fresh-session gate failures keep existing P1 reasons.
- Selecting **No play permission** (live TV without `play` grant) fails immediately with existing `NOT_READY` reason copy (`Can't play on {TV}` / `Open CloudStream on TV`); **no 10 s reconnect loop** that could implicitly acquire a grant. Paired visibility remains. Explicit `Play here` only as user action.
- Selecting **Connected** follows existing binding/consent/send path with fresh session checks.

### 2. Connected normal Play-tap choice (H7)

When >=1 TV is live connected with `play` (sendable), a normal Play tap on a movie or episode offers typed outcomes: **TV(peer)** via **`Play on {TV}`** (one row per connected TV), **Phone** via **`Play on this phone`**, or **Cancelled** via Back/Dismiss. `Cancelled` does nothing and never falls back to phone. Phone runs existing `getPlayerAction(ctx)` path unchanged (respects default/internal/external player); TV never modifies global default-player setting. Existing Cast branch stays first: when Cast connected (or no connected TV, or device role is TV), H7 is a synchronous false/no-dialog/no-suspend fast path and the exact upstream path runs.

Drop between TV choice and send (during link load or before actor begin) is handled by Track B core `Connecting` from UX; selected `TV(peer)` is immutable per click/request/actor event, never a global selected peer or consumable one-shot that concurrent clicks can consume.

### 3. One owner, deadlines, cancellation

`Connecting` is a phone actor phase (Track B stage 3), not UI state. Core actor owns reconnect effects; UX has no second mutable coordinator/actor, timer, or reconnect loop. `begin` may start disconnected for a paired peer. Correlate by operation id + peer id + fresh session identity (token/generation); stale/old-session events and late completions drop. One absolute 10 s connect deadline per operation, never extended by events; Retry is a new operation/deadline. Cancel/Dismiss cancels the effect and drops held request; late results cannot resurrect it. Held request stays in memory only; no URLs/headers/secrets in logs/UI text.

## Scope findings and approved H7 hook contract

- **Visibility today:** `SendToTvAction.kt:305-306` -> `hasSendableTarget()` (`:179`) -> `TvTarget.sendable` (`:30`) = `ready && playGranted`. `TvLinkHandoffWiring.kt:91-100` maps only `runtime.targets` and sets `ready=true`; `TvLinkPhoneRuntime.kt:397-410` publishes only the live session. Paired trust peers (`ObservedTvLinkState.peers()`/`pairedPeerCount`) are not used for visibility.
- **Default tap today:** `ResultViewModel2.kt:1420-1433` `ACTION_CLICK_DEFAULT` calls `getPlayerAction(ctx)`; `EpisodeAdapter.kt:85-91` reads `player_default_key` and returns that holder action or `ACTION_PLAY_EPISODE_IN_PLAYER`. H1-H6 do not touch result Play click. **Director explicitly approves future H7**: `app/src/main/java/com/lagradost/cloudstream3/ui/result/ResultViewModel2.kt`, `ACTION_CLICK_DEFAULT` else branch **only**, max **8 changed lines incl. import + `// region TvLink` fence**.
- **Minimal realistic async hook (not implemented; +7 added / 0 deleted lines):** add 1 tvlink import; in `else` after Cast check insert fence + pre-hook before the untouched existing `getPlayerAction`/`handleEpisodeClickEvent` lines:
```kotlin
import com.lagradost.cloudstream3.tvlink.TvLinkPlayChoice // +1
// inside ACTION_CLICK_DEFAULT else, after Cast branch:
// region TvLink // +1
if (TvLinkPlayChoice.intercept(ctx, click.data, // +1
    dispatch = { viewModelScope.launchSafe { handleEpisodeClickEvent(click.copy(action = it)) } }, // +1
    resolve = { peer, done -> loadLinks(click.data, isVisible = true) { links -> done(peer, links) } }, // +1
)) return@let // +1
// endregion TvLink // +1
// existing getPlayerAction(ctx) + handleEpisodeClickEvent(...) unchanged
```
  - `intercept` returns true immediately only when connected-phone chooser is shown, so `return@let` skips upstream path; otherwise returns false synchronously and existing lines run (no dialog/delay/suspend hop). On connected phone: outcome `Phone` calls `dispatch(EpisodeAdapter.getPlayerAction(ctx))`; `Cancelled` calls nothing; `TV(peer)` calls `resolve(peer, done)` once on main, and `done` builds an immutable request paired to `peer` feeding the same actor `begin(peer, request)` path as `SendToTvAction` (no action-id peer state/global selection). Chooser exceptions log safe op+class only and fall back to upstream default path (`dispatch(getPlayerAction(ctx))` if already intercepted, else false).
  - **Exact estimate:** **+7 added, 0 deleted** = 1 import + 1 region + 5 branch lines (`if`, `dispatch`, `resolve`, `)) return@let`, endregion). No other upstream file allowed; any further upstream file needs new approval.
  - **Same future code commit** must add H7 row to `design/lanlink/ARCHITECTURE.md` §2 and change `AGENTS.md` H1-H6 wording to H1-H7. Not edited in this spec-only task.
- Chooser UI/logic/outcome/callback and actor wiring all live under `app/src/main/java/com/lagradost/cloudstream3/tvlink/`; no upstream formatting.

## Actor API needs (Track B stage 3; not current correction round)

- Paired target catalog: saved sanitized name, peer id, paired flag, live-ready, `play` grant; action visibility reads paired count >0, not sendable. Live-ready without grant maps to immediate `NOT_READY`.
- New `PhoneConnecting` stage/state `(operationId, peerId, tvName, request, startedAt, deadlineAt)`; `begin`/choice accepts paired offline peer, emits one reconnect effect owned by core session owner with absolute 10 s deadline; no UI loop. Fresh-session event validates peer/token/generation/pin/auth/grant/profile then continues existing binding/consent/Handoff flow. Failure/timeout -> `CantPlay(CONNECT_FAILED)` with Retry(new op/deadline) + explicit Play here; dismiss cancels effect/drops held request. Existing consent 60 s/play-start 10 s stay separate.
- UI (`SendToTvAction`, overlay, picker) becomes actor-state projection/event sender only; remove ad-hoc `SendToTvController` mutable send job/loop in later wiring.

## Tests and acceptance

- **Unit/contract tests required with future H7:** each chooser outcome — TV(peer) binds immutable peer+request and reaches actor send; Phone dispatches existing default action; Cancelled dispatches nothing/does not fall back; no-connected-TV fast path exact upstream/no dialog; TV-role fast path; Cast-connected preserved path; chooser exception safe op+class log and upstream fallback; concurrent clicks cannot consume another click's peer; no default-player pref write; sanitized bounded names.
- **Visible device checks (future; not run here):** phone visible taps only, TV remote DPAD for TV inner UI, emulator launcher command allowed. No paired TV -> hidden; >=1 paired -> always shown movie+episode; offline reconnect success continues send; timeout/failure exact `Can't reach {TV}. Open CloudStream on the TV and try again` + Retry(new op)+Play here; cancel/dismiss clears; live-no-grant immediate existing NOT_READY reason/no reconnect; connected normal tap choice TV/Phone/Cancelled; Cast precedence unchanged; external/default player phone path unchanged; multi-TV readiness clear; local privacy flow uses names/counts/reasons only, no URLs/headers/secrets/logs. No device/build evidence claimed for this spec.
