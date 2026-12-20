# TV Link — Architecture (v0.2, post adversarial review)

Phone does the heavy lifting (providers, captchas, logins, extractors); TV only plays.
Paired over LAN · phone is a remote with a media bar · two-way history/bookmark sync · extension sync.

Branch `lan-mobile-control` · original design baseline `4e4ab084` · reviews: `reviews/sol.md` (GPT-6.2-Sol), `reviews/hydrogen.md` (Gemini 4 Hydrogen). §15 maps every finding to its resolution.

---

## 0. Constraints

| # | Constraint | Consequence |
|---|---|---|
| C1 | Minimal upstream surgery | ≤ 6 upstream hook files and ≤ 40 additions plus deletions against the derived upstream base, plus a fixed fork-only inventory (§2) |
| C2 | Zero-touch first | Runtime action registration, fragment-lifecycle callbacks, prefs listener, existing view holders |
| C3 | Upstream direction (COMPOSE.md) | Pure-Kotlin protocol/merge core, Compose UI, MVI state |
| C4 | minSdk 23 / targetSdk 36 | No Keystore ECDH (API 31+); no FGS start from background; qualified Kotlin Noise engine (D005) |
| C5 | Same APK both sides | Role decided at runtime (TV layout ⇒ Receiver) |

---

## 1. Module layout

```
:lanlink   (NEW, pure Kotlin/JVM — no Android types, unit-testable on JVM)
 ├─ wire/        versioned DTOs (WireLink, WireSub, WireEpisode, PlayerState, PlayerCmd, Sync*, Ext*)
 ├─ noise/       qualified Noise engine (Noise IK / XXpsk3, X25519, ChaChaPoly, SHA256)
 ├─ transport/   length-prefixed frames over a raw TCP socket, limits, keepalive
 ├─ sync/        logical records, per-origin sequence log, HLC for conflict order, digests
 └─ ext/         plugin diff planner keyed by (repoUrl, internalName)

app/src/main/java/com/lagradost/cloudstream3/tvlink/   (NEW package, Android glue)
 ├─ TvLink.kt                  attach(activity), role, session registry, peer grants
 ├─ TvLinkService.kt           FGS (connectedDevice), started only from a foreground Activity
 ├─ discovery/                 NSD `_cstvlink._tcp` (serialised resolves, IPv4 pref, MulticastLock) + last-known ip cache
 ├─ handoff/SendToTvAction.kt  VideoClickAction
 ├─ handoff/WireMapper.kt      ExtractorLink/DrmExtractorLink/ExtractorLinkPlayList ⇄ WireLink
 ├─ handoff/RemoteLinkGenerator.kt, PhoneResolver.kt, TvLauncher.kt
 ├─ player/PlayerBridge.kt     attached via FragmentLifecycleCallbacks
 ├─ sync/PrefsSyncAdapter.kt   raw-prefs capture/apply, restore detection
 ├─ ext/ExtensionAdapter.kt    Context-based install via RepositoryManager.downloadPluginToFile + PluginManager.loadPlugin (internal, same module)
 └─ ui/                        MediaBar, RemoteSheet, TvLinkSettingsActivity (Compose), Pairing screens
```

**Dependencies:** The qualified Kotlin Noise engine uses a pinned private Bouncy Castle closure scoped to `:lanlink` ([D005](decisions/D005-stage-one-pairing.md)). Noise uses framed TCP. QR generation reuses the app's existing `qrcode-kotlin`. The phone accepts the pairing URI through the shared parser for the minimum flow. (`:lanlink` DTOs are our own — no dependency on app types; mapping lives in app.)

---

## 2. Upstream hook inventory

| # | File | Change | ~Lines |
|---|---|---|---|
| H1 | `settings.gradle.kts` | `include(":lanlink")` | 1 |
| H2 | `app/build.gradle.kts` | `implementation(project(":lanlink"))`. One `androidTestImplementation` line allowed if needed for the driver | 1–2 |
| H3 | `app/src/main/java/com/lagradost/cloudstream3/MainActivity.kt` `onCreate` | `TvLink.attach(this)` — registers action, lifecycle callbacks, injects media bar into existing `cast_mini_controller_holder`, starts FGS when foreground | 2 incl. import |
| H4 | `app/src/main/java/com/lagradost/cloudstream3/ui/player/GeneratorPlayer.kt` | one `internal val remotePort: PlayerRemotePort` object (fenced `// region TvLink`), delegating to existing private `loadLink`, `setSubtitles`, `sortLinks`, `shownTimestamp`, current selections | ~13 incl. import |
| H5 | `app/src/main/java/com/lagradost/cloudstream3/ui/settings/SettingsFragmentScreen.kt` | one category row launching `TvLinkSettingsActivity` (no nav-graph / `updateNavBar` change) | ~9 incl. import |
| H6 | `app/src/main/AndroidManifest.xml` | service (`foregroundServiceType="connectedDevice"`), activity, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `CHANGE_NETWORK_STATE`, `CHANGE_WIFI_MULTICAST_STATE` | ~8 |

Dropped vs v0.1: Application-level init, nav-graph destination, overlay ComposeView, wrappers in `onViewCreated` (doesn't exist in GeneratorPlayer).

**Zero-touch:**
- `VideoClickActionHolder.allVideoClickActions.add(SendToTvAction)` (same as plugins).
- `supportFragmentManager.registerFragmentLifecycleCallbacks(recursive=true)` ⇒ PlayerBridge attaches to any `GeneratorPlayer` without editing its lifecycle.
- Media bar = `ComposeView` added into `cast_mini_controller_holder` ⇒ inherits upstream layout push-up and hide-on-player/result logic.
- Prefs listener on `rebuild_preference` (strong reference held).
- `GeneratorPlayer.newInstance(gen, 0, syncData)` + our own `NavOptions`.

**Budget gate (hooks and CI, [D001](decisions/D001-budget-and-t00-split.md)).** Resolve canonical `https://github.com/recloudstream/cloudstream.git` branch `master` from trusted configuration to one immutable tip per run. Derive the unique `git merge-base --all` for each checked commit. For staged checks use HEAD for ancestry and the index tree for content. Fail closed on incomplete history, unverifiable upstream or missing/ambiguous bases.

- **Upstream hooks.** Diff the base and candidate trees directly with renames disabled. Count every changed base path, including deletions and mode changes. Only the exact H1–H6 paths qualify, with ≤ 6 files and ≤ 40 additions plus deletions. Mode-only changes count as one file and zero lines. Reject uncountable hook deltas, symlinks and gitlinks. Review hook contents against the table.
- **Fork-only inventory.** New regular files may occur only at root `CLAUDE.md`, root `AGENTS.md`, `.github/workflows/tvlink-guardrails.yml`, `tools/**`, `design/**`, `lanlink/**` and `app/src/{main,test,androidTest}/java/com/lagradost/cloudstream3/tvlink/**` (three source sets). This inventory has no aggregate line cap. Privacy, review and per-commit caps apply. Keep `CLAUDE.md` a one-line `@AGENTS.md` pointer. Fail on collisions with the fetched upstream tip. On sync also compare the first parent's fork-only inventory against the incoming tip before reclassification.
- **Sync.** Use the protected fork boundary to select replay candidates. Skip only commits reachable from the trusted upstream tip. Check each remaining commit, including sync merge messages and merge-introduced content, against its own upstream ancestry. The per-commit cap measures resolution changes against the automatic merge tree, as specified in [T00a](tasks/T00a-hooks-privacy-budget.md). The final tree still passes both ledgers. Hook, allowlist, canonical upstream and budget changes require committee approval.

Keep the Noise engine and its private runtime dependency internal to `:lanlink`. Keep v1 UI strings in the allowlisted TV Link code. Drive device UI via existing instrumentation or framework UiAutomation in the allowlisted Android test package.

---

## 3. Topology

```
 PHONE (Controller)                                         TV (Receiver)
 providers / WebView captcha / logins (unchanged)           TvLinkServer (FGS while app foreground; v1.1 bg)
 SendToTvAction ─► WireMapper ─► Session ══ Noise/TCP ══► Session ─► TvLauncher ─► GeneratorPlayer
 PhoneResolver ◄── ResolveRequest ═════════════════════════ RemoteLinkGenerator        ▲
 MediaBar/Remote ◄═ PlayerState ═══════════════════════════ PlayerBridge ──────────────┘
 PrefsSyncAdapter ◄══════════ Sync (records, frontiers) ═══► PrefsSyncAdapter
 ExtensionAdapter ════════════ Ext suggestions ════════════► ExtensionAdapter (TV-side approve)
```
- TV = server, phone = client.
- **Controller lease:** the TV owns one lease `{peerId, generation}`. Commands carry the generation; stale ones are dropped. A second phone gets `Busy{holder}` and can request takeover; on the TV that's auto-granted for peers with `grant.takeover`, otherwise it's a TV prompt. Observers get read-only `PlayerState`.
- **Per-peer grants** (checked on *every* message): `play`, `control`, `sync`, `extSuggest`, `takeover`. Revoking a grant closes live sessions.

---

## 4. Discovery, identity, pairing, sessions

### 4.1 Discovery (hints only, never trusted)
- NSD `_cstvlink._tcp`, TXT `v`, `name`, `kid` (= SHA-256(static pub)[0..16], full 128-bit).
- `resolveService` calls are serialised on API < 34. Prefer IPv4. Hold a `MulticastLock` while browsing.
- Phone caches `deviceId → last ip:port` and on app foreground tries a direct TCP probe first, then NSD.
- Phone browses whenever the app is foreground *and* ≥ 1 TV is paired (fixes the "media bar never appears" deadlock). Manual IP entry is also supported.

### 4.2 Identity & storage
- Static X25519 keypair through the qualified Noise engine's software implementation. Stored in `noBackupFilesDir/tvlink/identity`. On API 23+ it's wrapped with a Keystore AES-GCM key (AES is supported on 23) and falls back to `MODE_PRIVATE` if Keystore is flaky.
- Store trust, sync epochs and settings in app-private files under `noBackupFilesDir/tvlink/`. Keep them out of upstream BackupUtils export, Android Auto Backup and product sync. Test export exclusion and restore behavior.
- On restore/identity mismatch, fail closed: peers are forgotten and must re-pair.

### 4.3 Pairing — QR (v1, primary)
- TV shows QR: `cstvlink://pair?h=…&p=…&kid=<tv static key hash>&psk=<256-bit one-time>&exp=…&n=<name>`.
- Phone runs **`Noise_XXpsk3_25519_ChaChaPoly_SHA256`** with the QR psk:
  - mutual static-key exchange, authenticated by the psk;
  - phone checks TV static == `kid`;
  - the TV consumes the psk atomically (single use, 5 min expiry).
- Both store peer static + grants. **No TV approval dialog for QR** — the QR *is* physical-presence proof (Hydrogen M4), so the user isn't forced to the TV remote.

### 4.4 Pairing — PIN (v1.1, fallback for no-camera / no-GMS)
- Commitment-based numeric comparison (Bluetooth SSP style, defeats the ephemeral-grinding MITM Sol flagged):
  1. TV sends `commit = H(tvEph ‖ nonceT)`.
  2. Phone sends `phoneEph, nonceP`.
  3. TV reveals `tvEph, nonceT`.
  4. Both compute `SAS = H(transcript) mod 10^6`.
- The TV shows the SAS and the user types it on the phone; the TV also shows **Approve** (required on this path).
- One attempt per commitment, 3 commitments per window, then a 60 s lockout.
- UI consequence: the TV can't show a PIN up front — the SAS only exists after the phone connects. The pairing screen shows the QR alone; "Use PIN instead" on the phone triggers the SAS on the TV (mockup `pairing-flow.html` needs this change).

### 4.5 Sessions
- Every reconnect uses **`Noise_IK_25519_ChaChaPoly_SHA256`** (full `es, ss, ee, se` patterns), with the phone as initiator and both statics pinned.
- Prologue = `"cstvlink/1" ‖ role ‖ protoVersion`.
- No in-band rekey: sessions are re-established after 1 h or 2^20 messages.
- **Limits:**
  - frame ≤ 256 KB; inbound queue ≤ 64 frames;
  - ≤ 8 concurrent resolve requests;
  - handshake timeout 5 s, idle 45 s;
  - Ext transfers ≤ 32 MB total.
- Peers are accepted only after a successful IK with a known static (address checks are cosmetic).

---

## 5. Wire protocol

Frame = `u32 length ‖ Noise ciphertext(JSON Envelope)`.
`Envelope{ v, seq, re?, t, gen?, body }` — `gen` is the controller-lease generation for commands.

| Dir | Type | Notes |
|---|---|---|
| ↔ | `Hello{deviceId, name, appVersion, proto, caps[]}` | caps: `handoff.direct`, `handoff.drm`, `handoff.playlist`, `handoff.torrent`, `remote`, `sync`, `ext`, `relay` |
| P→T | `Handoff` | §6 |
| T→P | `HandoffStatus{id, state: RECEIVED│STARTED│REJECTED, reason?}` | reasons: `not_ready`, `profile_locked`, `profile_mismatch`, `unsupported`, `busy` |
| T→P | `ResolveRequest{reqId, episode: WireEpisode, refresh}` | |
| P→T | `LinkFound`/`SubFound`/`ResolveDone{reqId, ok, error?}` | correlated by `(lease gen, episodeId, reqId)`; timeout 45 s |
| T→P | `PlayerState` | §7 |
| P→T | `PlayerCmd` | §7 |
| ↔ | `SyncHello`/`SyncDigest`/`SyncRecords`/`SyncAck{frontiers}` | §8 |
| ↔ | `ExtInventory`/`ExtSuggest`/`ExtResult` | §9 |
| ↔ | `Bye{reason}` | |

Unknown `t` ⇒ ignored. Unknown JSON keys are ignored. Major `proto` mismatch ⇒ `Bye(version)` plus an "update the other device" UI.

---

## 6. Handoff

### 6.1 Wire DTOs (no upstream class on the wire)
```kotlin
@Serializable sealed interface WireLink {
  val name: String; val source: String; val quality: Int; val headers: Map<String,String>; val referer: String
  @Serializable data class Direct(val url: String, val type: WireType /*VIDEO,M3U8,DASH*/, val audio: List<WireAudio>, …) : WireLink
  @Serializable data class Drm(…, val kid: String?, val key: String?, val uuid: String, val kty: String?, val licenseUrl: String?, val keyRequestParameters: Map<String,String>) : WireLink   // cap handoff.drm (v1.2)
  @Serializable data class Playlist(…, val parts: List<WirePart>) : WireLink                                                                       // cap handoff.playlist (v1.2)
  @Serializable data class Torrent(…, val magnetOrUrl: String) : WireLink                                                                          // cap handoff.torrent (v1.2)
}
```
`WireMapper` maps each upstream subclass explicitly. Anything unmappable is dropped and counted ("2 sources need the phone" in the UI). Headers are always preserved, even with a blank referer — the lesson from `CloudStreamPackage`.

**v1 scope:** `Direct` + URL subtitles. DRM, playlist and torrent ship only when the TV advertises the cap *and* receiver tests pass (torrent also keeps the TV's local consent setting).

### 6.2 Portability check (phone side, per link)
A link is marked `requiresPhone` (hidden, or relay-only later) if any of these hold:
- `getApiFromNameNull(link.source)` overrides `MainAPI.getVideoInterceptor` (interceptors live on **MainAPI**, not the extractor);
- `extractorData != null` and the API overrides `extractorVerifierJob`;
- the URL is `content://`/`file://`/localhost.

Credential forwarding:
- cookies from `CookieManager.getCookie(url)`, **only for the link host**;
- `User-Agent` = `WebViewResolver.webViewUserAgent` when cookies exist, else the app UA;
- per-resource headers for subs and audio are kept separately;
- forwarded cookies are never applied to redirects or other origins on the TV.

### 6.3 Phone flow
`SendToTvAction : VideoClickAction`
- `isPlayer = true`, `oneSource = false`.
- `shouldShow` = an active session with grant `play`.
- `runAction` runs **after** upstream finishes loading all links, so the phone shows upstream's loading dialog (known v1 cost). v1.1 is progressive: send a link-less `Handoff` right away and let the TV pull through `ResolveRequest` (needs either a tiny pre-load dispatch hook or a "Send to TV" entry that bypasses upstream loading — decided after measuring).
- Before sending it re-checks the session (a disconnect during resolution shows "TV disconnected — play here?").

```kotlin
@Serializable data class Handoff(
  val id: String, val leaseGen: Long,
  val profile: ProfileBindingRef,          // §8.5
  val header: WireHeader,                  // = DownloadHeaderCached fields: apiName, url, type, name, poster, id
  val episode: WireEpisode,                // clicked episode (ResultEpisode fields we need)
  val siblings: List<WireEpisode>?,        // optional, see below
  val links: List<WireLink>, val subs: List<WireSub>,
  val preferredLink: Int?, val startPositionMs: Long?,
)
```

**Siblings for next/prev (zero-touch):**
- The action only receives the clicked episode.
- `PhoneResolver` rebuilds the list by loading `header.url` through `APIRepository.load` (cached) and mapping it the same way `ResultViewModel2` does. It caps the window at ±10 episodes.
- If that fails, `siblings = null` and the TV disables next/prev.

### 6.4 TV flow
- **`TvLauncher`** accepts only when:
  - `CommonActivity.activity is MainActivity` and it's RESUMED;
  - an account is selected (not sitting on `AccountSelectActivity2`);
  - the active profile matches the handoff binding.

  Otherwise it replies `REJECTED{not_ready│profile_locked│profile_mismatch}`, and the phone shows "Open CloudStream on TV" or "Switch TV profile to X".
- **Before playback** it writes `DOWNLOAD_HEADER_CACHE/<parentId>` from `header`. Without that entry, Continue Watching silently drops the item (`HomeViewModel.getResumeWatching`).
- **Generator:**
  - `RemoteLinkGenerator : VideoGenerator<ResultEpisode>(rebuiltEpisodes)` replays the handoff links for the current index.
  - For other indices, and for a `refresh` reload, it sends `ResolveRequest`.
  - Results are cached per episodeId with a 10 min TTL (signed URLs expire).
  - `hasCache=false` so upstream preload doesn't double-resolve.
- **Preferred link:** the generator emits `preferredLink` first, and the port's `forceInitialLink` overrides `sortLinks` priority once.
- `navigate(R.id.global_to_navigation_player, GeneratorPlayer.newInstance(gen, 0, syncData), ourNavOptions)`, then `STARTED`.
- Upstream exclusions are kept: livestreams and NSFW titles don't get resume entries. Tracking sync (MAL/AniList/Simkl) on the TV only runs if the TV itself has those accounts logged in. The phone's tracker progress is updated by the phone from synced `Progress` records — no double-scrobble, because only the device that played reports.
- Skip intro/outro: the remote generator has no `page`, so DB stamps are fetched only when the TV can resolve the API locally. Otherwise the Skip control is hidden.
- "TV may resolve itself": the fallback to `RepoLinkGenerator` is offered only if the provider is installed on the TV.

### 6.5 Relay (deferred, v2)
- Opaque, expiring, peer-bound handles to **pre-authorised** resources only — never "fetch this URL".
- Range support and HLS rewriting.
- Ships only after an SSRF/redirect test suite passes.

---

## 7. Remote control

### 7.1 Bridge
- `PlayerBridge` attaches through FragmentLifecycleCallbacks.
- It **adds** listeners and fans out from the existing `PlayerView` callbacks. It never calls `initCallbacks` (that would replace the upstream handler).
- It reads current selections through `remotePort` (H4).

```kotlin
@Serializable data class PlayerState(
  val gen: Long, val handoffId: String?, val episodeId: Int?, val title: String?, val episodeLabel: String?, val poster: String?,
  val status: Status, val positionMs: Long, val durationMs: Long, val bufferedMs: Long, val sampledAt: Long, val speed: Float,
  val sources: List<SourceInfo>, val currentSource: String?,      // stable ids = hash(url,name) scoped to gen
  val subs: List<SubInfo>, val currentSub: String?, val subOffsetMs: Long,
  val audio: List<TrackInfo>, val currentAudio: String?,
  val video: List<TrackInfo>, val currentVideo: String?,           // HLS/DASH quality (Hydrogen M4)
  val resizeMode: Int, val skip: SkipInfo?, val hasNext: Boolean, val hasPrev: Boolean,
  val volume: VolumeInfo?, val error: WireError?,                  // structured, no URLs
)
```

Commands:
- `Play`, `Pause`, `Toggle`, `SeekTo`, `SeekBy`, `Next`, `Prev`, `Restart`, `Stop`;
- `SelectSource(id)`, `SelectSub(id│null)`, `SubOffset`, `SelectAudio(id)`, `SelectVideo(id)`;
- `Speed`, `Resize`, `Skip`, `Volume(±│mute)`.

How they're executed:
- Transport commands go through `IPlayer.handleEvent(…, PlayerEventSource.Sync)`.
- Seeks use `seekTime`/`seekTo`.
- Selection commands go through `remotePort`, which reuses upstream's selection paths, including subtitle reload when a reload is needed.

### 7.2 Phone UI
- **Media bar** inside `cast_mini_controller_holder` — **chosen: Variant A** (`mockups/media-bar/variant-a.html`): 60 dp mini bar above bottom nav → full-screen bottom-sheet remote; Sources/Subtitles/Audio as stacked sheets. Chromecast takes precedence if both are active (upstream already prioritises Cast).
- **Notification:** media3 `MediaSession` with a `SimpleBasePlayer` facade, `DeviceInfo(PLAYBACK_TYPE_REMOTE)`. That makes the phone's hardware volume keys route to the TV.
- **TV volume:** `AudioManager.adjustStreamVolume`. If the TV reports fixed/CEC volume, `volume=null` and the slider is hidden.

---

## 8. Sync (two-way merge)

### 8.1 Scope v1

| Logical record | Raw keys (per account) | Notes |
|---|---|---|
| `Progress(episodeId)` | `video_pos_dur/<id>` | throttled |
| `Resume(parentId)` | `result_resume_watching_2/<parentId>` + `download_header_cache/<parentId>` | header travels **with** resume |
| `Watched(episodeId)` | `video_watch_state/<id>` | |
| `Bookmark(id)` | `result_watch_state/<id>` + `result_watch_state_data/<id>` | one record, applied atomically |
| `Favorite(id)` | `result_favorites_state_data/<id>` | |

**Out of v1:**
- subscriptions — they need a single notification owner and `SubscriptionWorkManager` reconciliation;
- season/dub/episode browsing selectors;
- settings, accounts, search history, downloads.

### 8.2 Capture
- The listener is held by a strong reference and registered on the main thread.
- When a change fires, it **re-reads the current value** and compares it with the expected value of any in-flight remote apply (expected-value suppression, not a time-based "applying" set).
- Changes are grouped into logical records.
- On app start and after `BackupUtils.restore` (detected by a bulk change plus activity recreate), it runs a **reconcile**: snapshot hash per record vs. the meta store. Restored values are stamped `hlc=0`, so they never beat live edits. Then it does a digest exchange with the peers.

### 8.3 Log, clocks, ACKs
- Each device keeps a durable per-origin **sequence log** of record versions, stored in its own SQLite/file under `noBackupFilesDir`.
- Exchange goes by **per-origin contiguous frontiers** (`SyncAck{origin→seq}`), not a single HLC watermark. Out-of-order or delayed entries can't be skipped.
- **HLC** is used **only for conflict ordering**: newest wins, with deviceId as the tiebreak. The clock is bounded — remote timestamps more than 24 h ahead are clamped, which handles bad TV clocks.
- **First contact / epoch mismatch:** a digest exchange per scope, then the differing records are sent. If both sides have data, the user picks Merge / Phone→TV / TV→Phone. Overwrite deletes records that exist only on the target.
- **Deletes:** a tombstone is kept until every paired peer has acked past it. If a peer stays offline longer than 90 days, it must do a fresh digest baseline (no resurrection).
- **Progress throttling:** at most one send every 10 s. Pause, episode change, exit and disconnect flush immediately, and progress and resume are flushed together.

### 8.4 Apply
- One raw `SharedPreferences.Editor` per batch: `putString(rawKey, storedJsonString)` / `remove(rawKey)`, then `commit()` off-main.
- **Never `DataStore.setKey`**, which would JSON-encode the stored string a second time.
- Each payload is validated against the allowlist and a schema-version tag before it's written.
- The ack is sent only after the commit succeeds.
- Then the relevant UI refreshes once per batch (home resume list, library) through existing reload events.

### 8.5 Profiles
- Account indices are device-local and get reused. So bindings are `ProfileBinding{peerId, localAccountKeyIndex, remoteAccountKeyIndex, bindingGen}`, explicitly approved on both devices. There's no implicit 0→0 default — the first-sync dialog asks.
- PIN-locked profiles are excluded unless the user enables them in the binding dialog, which requires entering the PIN on that device.
- Deleting, recreating or re-locking a profile bumps `bindingGen` and revokes the binding. Queued records for the old generation are dropped.
- On the TV, handoff playback is accepted only when the TV's active profile is the bound one (§6.4). So `setViewPosAndResume` (which uses `currentAccount`) always writes into the right profile.

---

## 9. Extensions (v1 = suggestions)
- **Inventory:** `(repoUrl, internalName, version, tvSafe)`.
  - `repoUrl` is inferred from the plugin's folder (the sanitized repo-URL hash in `getPluginPath`) and cross-checked against repositories added locally.
  - Bare `internalName` is never used as an id.
- The phone sends `ExtSuggest`. The TV shows a diff sheet, and **nothing installs without approval on the TV**, given by D-pad or by an *already-paired* phone holding the `extInstall` grant (off by default).
- **Install:**
  - The repo must already be trusted on the TV, or the user approves adding it on the TV.
  - The TV downloads from its own copy of the repo manifest (`RepositoryManager.downloadPluginToFile`) and loads with `PluginManager.loadPlugin`, both Context-based (no Activity needed).
  - Upgrades only, never downgrades.
  - Plugins flagged unsuitable for TV (WebView-only settings, etc.) are warned about.
- **Out of v1:** local `.cs3` push, remote uninstall, repo auto-add.

---

## 10. Settings (TvLinkSettingsActivity, file-backed settings under `noBackupFilesDir/tvlink/`)

| Section | Setting | Phone | TV | Default |
|---|---|---|---|---|
| Device | Role (Auto/Controller/Receiver), Device name | ✓ | ✓ | Auto, `Build.MODEL` |
| Receiver | Enabled · Discoverable · Keep running in background (v1.1) | – | ✓ | on · on · off |
| Pairing | Paired devices (rename/forget/grants), Pair (QR; PIN v1.1), Manual IP | ✓ | ✓ | |
| Grants (per peer) | Play · Remote control · Sync · Suggest extensions · Install extensions · Take over | – | ✓ | on · on · on · on · **off** · ask |
| Handoff | Send to TV as default when connected · Include subtitles · Resume position · Pre-resolve next (v1.1) | ✓ | – | on · on · on · off |
| | TV may resolve itself (installed providers only) | – | ✓ | off |
| Remote | Media bar · Notification · Volume keys → TV · Seek step · Haptics | ✓ | – | on · on · on · 10 s · on |
| Sync | History & resume · Bookmarks · Favorites · Mode (on connect / live) · Profile bindings · Sync now | ✓ | ✓ | on · on · on · live |
| Extensions | Suggest missing · Show diff | ✓ | ✓ | on |
| Advanced | Port · Connection log (redacted) · Reset identity | ✓ | ✓ | 46910 |

"Send to TV as default", without the v0.1 pref-swap dead end:
- The user's default-player pref is never modified.
- `SendToTvAction` is selectable as default like any player.
- When TV Link holds the default and is disconnected, the action falls back to `ACTION_PLAY_EPISODE_IN_PLAYER`. It does this by re-dispatching in `runAction` (no upstream edit), so a crash/force-stop can't leave a broken default.

---

## 11. Lifecycle & platform

| Topic | Decision |
|---|---|
| TV receiver FGS | Start from an eligible `MainActivity` or non-exported `TvLinkSettingsActivity` foreground start after upstream account authorization. Type `connectedDevice` with its Android 14 prerequisites (`CHANGE_NETWORK_STATE`/`CHANGE_WIFI_MULTICAST_STATE`). See D005. |
| TV receiving | v1: app must be open on the TV. v1.1: optional "keep receiving" with a user-visible notification. Launching playback from the background stays unsupported; the phone shows "Open CloudStream on TV" |
| Phone background | FGS keeps the session and notification alive while a TV session is active |
| Network change | Socket closes, then backoff reconnect (1→30 s) by authenticated `kid`, cached IP first |
| Low-RAM TV boxes | Raw TCP and the qualified Noise engine, no server framework. Benchmark the idle footprint at P0 (target < 3 MB heap) |
| Logging | Opaque ids and structured errors only. URLs, cookies and headers are never logged at any level by tvlink. Upstream's own logs are out of scope, which is documented |

---

## 12. Security summary
- QR pairing uses Noise XXpsk3. Reconnect uses Noise IK. D005 records engine provenance, interoperability fixtures and integrated qualification gates.
- Per-peer grants on every message, controller lease, resource limits, revocation closes sessions.
- Credentials (cookies/UA) are host-scoped and never follow redirects. The relay is deferred.
- Extensions: suggestions only; installs need TV-side approval and come from repos already trusted on the TV.
- Identity and trust are no-backup; restore fails closed.

---

## 13. Phases

| Phase | Scope | Exit criteria (a real Android TV box + phone/TV emulators incl. API 23) |
|---|---|---|
| P0 | `:lanlink` wire/noise/transport, QR pairing, discovery, settings activity | QR pairing persists after relaunch, reconnect to the same peer after a real TV reboot and LAN address change, and report receiver unavailable in the background and ready in the foreground. Measure API 23 emulator footprint separately. |
| P1 | Handoff (Direct links), TvLauncher, header-cache write, profile gate | movie + episode play on TV; appear in TV Continue Watching on a **clean** TV |
| P2 | PlayerBridge + remote port + media bar + notification | all §7 commands; lease takeover; stale-cmd drop |
| P3 | ResolveRequest, siblings rebuild, next/prev | auto-next resolved by phone; timeout/error paths |
| P4 | Sync (records, frontiers, bindings, first-sync dialog, restore reconcile) | property tests: no lost writes under reorder, delay, offline 2 devices; restore doesn't clobber |
| P5 | Extension suggestions | TV installs approved plugin from its own repo copy; no downgrade |
| P6 | Progressive handoff, PIN pairing, DRM/playlist/torrent caps, background receive | each behind caps + receiver tests |
| P7 | Relay | SSRF/redirect suite green |

The Phase 0 feature task owns its scripted cases and fixtures. Run them on a phone emulator and a real TV. Decode the TV QR in memory and inject the payload through existing instrumentation for the emulator flow. Verify the physical camera route separately.

`:lanlink` JVM unit tests: Noise vectors, frame limits, sync merge (randomised interleavings), mapper round-trips.

---

## 14. Open risks
1. H4 port drifts as upstream migrates the player to Compose. Mitigation: a single fenced block plus the CI budget gate.
2. Hosts binding stream tokens to the client (TLS fingerprint etc.) — these show as `requiresPhone` / "won't play on TV" until the relay ships.
3. Sibling rebuild via `APIRepository.load` duplicates one page load per handoff. It's cached, but slow providers still pay for it once.
4. v1 handoff waits for all upstream extractors (upstream loading dialog). Progressive handoff is P6.
5. The qualified Noise engine and private artifact require upkeep. Apply D005's platform and footprint checks to each integrated candidate.

---

## 15. Review resolution

| Finding | Src | Resolution |
|---|---|---|
| PIN SAS unauthenticated / grindable | Sol C | QR-only in v1; PIN v1.1 uses commitment-based NC + approve (§4.4) |
| Extension sync = remote code install | Sol C, Hyd H3 | Suggestions only; TV approval; TV's own repo copy; no push/uninstall (§9) |
| Hand-rolled handshake weaker than IK | Sol H | Qualified Noise IK/XXpsk3 engine (§4.5 and D005) |
| Grants, lease, resource limits | Sol H | §3, §4.5 |
| Cookie/relay boundary, SSRF | Sol H, Hyd H4 | Host-scoped creds, interceptor/verifier detection on MainAPI, relay deferred (§6.2, §6.5) |
| `setKey` double-encodes | Sol H | Raw editor apply (§8.4) |
| Listener echo/GC/restore | Sol H, Hyd M5 | Strong ref, expected-value suppression, restore reconcile (§8.2) |
| Single HLC watermark loses writes | Sol H | Per-origin frontiers; HLC conflict-only, clamped (§8.3) |
| Tombstones / bookmark atomicity / progress debounce | Sol H | Logical records, ack-based tombstones, throttle + flush (§8.1, §8.3) |
| Profile routing leaks | Sol H, Hyd H2 | Explicit bindings, PIN opt-in, TV profile gate (§8.5, §6.4) |
| Drm/Playlist subclasses not serialisable | Sol H, Hyd C1 | WireLink sealed DTOs (§6.1) |
| Continue Watching needs header cache | Sol H, Hyd C2 | Header travels with handoff + Resume record (§6.4, §8.1) |
| `newInstance` signature, private NavOptions, AccountSelect no-op | Sol H, Hyd C3 | TvLauncher gating + statuses (§6.4) |
| Bridge needs more than 3 wrappers; `initCallbacks` replaces handler; no `onViewCreated` | Sol H, Hyd H1 | FragmentLifecycleCallbacks + one port object (§2 H4, §7.1) |
| Preferred link overridden by sortLinks | Hyd H1 | `forceInitialLink` in port (§6.4) |
| Resolved URLs not portable | Sol H | Portability check + `requiresPhone` (§6.2) |
| Background start / FGS rules / Keystore ECDH | Sol H, Hyd C4 | Foreground-only v1, FGS from Activity, software X25519 (§11, §4.2) |
| Module source-set mix, Ktor on API 23 | Sol M, Hyd M3 | Pure JVM core, no Ktor (§1) |
| Default-player dead end | Sol M, Hyd H5 | No pref swap; fallback in runAction (§10) |
| Action gets only the clicked episode | Sol M | Siblings rebuilt via APIRepository (§6.3) |
| Stale cache / preload duplication / no `page` for stamps | Sol M | TTL cache, `hasCache=false`, Skip conditional (§6.4) |
| DRM/torrent/playlist exit criteria | Sol M, Hyd L1 | Caps + receiver tests, P6 (§6.1) |
| Raw keys carry behaviour; subscriptions | Sol M | Allowlist + schema tag; subscriptions out of v1 (§8.1) |
| PluginData has no repoUrl; downloadPlugin needs Activity; downgrade | Sol M, Hyd H3 | (repoUrl, internalName), Context path, upgrade-only (§9) |
| Backup leakage of tvlink state | Sol M, Hyd H6 | App-private no-backup files plus export and restore tests (§4.2, §10) |
| Hook count undercounted; nav/updateNavBar | Sol M, Hyd H6 | Settings as Activity, bar in cast holder, CI budget (§2) |
| Overlay ComposeView clash | Hyd M1 | `cast_mini_controller_holder` (§7.2) |
| QR deps (zxing redundant, GMS scanner) | Hyd M2 | qrcode-kotlin and shared pairing-URI entry (§1 and D005) |
| NSD reliability, discovery deadlock | Sol L, Hyd M3 | Serialised resolve, IPv4, MulticastLock, ip cache, browse while foreground (§4.1) |
| Missing quality/speed/resize; CEC volume; approval friction | Hyd M4 | Added to state/cmds; REMOTE playback type; no approval for QR (§7) |
| Volume/logging overpromise | Sol L | §7.2, §11 |
| Reuse FCast / media3 session | Hyd L2 | Partially adopted: FCast pattern for action/discovery, media3 session for the phone notification. FCast protocol rejected (no subs/tracks/state/auth) |
