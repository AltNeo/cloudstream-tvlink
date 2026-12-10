# TV Link Architecture Review (`ARCHITECTURE.md` v0.1)

Adversarial review against `lan-mobile-control` (`4e4ab084`).

---

## Critical

### C1. `DrmExtractorLink` and `ExtractorLinkPlayList` silently lose data under `kotlinx.serialization`
- **Claim in doc:** §6.1 (`Handoff.links: List<ExtractorLink>`, `DrmExtractorLink` "send as-is", `ExtractorLinkPlayList` "send (serialisable)").
- **Evidence:** `library/src/commonMain/kotlin/com/lagradost/cloudstream3/utils/ExtractorApi.kt:371-392` (`ExtractorLinkPlayList`), `:586-605` (`DrmExtractorLink`), `:697-712` (`open class ExtractorLink`).
- **Why it breaks:** `ExtractorLink` is an `@Serializable open class` with no `SerializersModule` / polymorphism, and neither `DrmExtractorLink` nor `ExtractorLinkPlayList` is `@Serializable`. Serializing `List<ExtractorLink>` uses `ExtractorLink.serializer()` statically, silently stripping `kid`, `key`, `uuid`, `kty`, `keyRequestParameters`, `licenseUrl` (breaking all DRM) and `playlist` (leaving `url = ""`, crashing `CS3IPlayer`).
- **Concrete fix:** Define a `@Serializable sealed interface WireLink` (`Direct`, `Drm`, `Playlist`) in `:lanlink/protocol` and explicitly map subclasses to/from it in `tvlink/handoff`.

### C2. Continue Watching breaks on synced peers (`DOWNLOAD_HEADER_CACHE` omitted)
- **Claim in doc:** §8.1 syncs `video_pos_dur` + `result_resume_watching_2` and excludes all other keys; §6.2 claims TV history makes Continue Watching work and §8 syncs it back.
- **Evidence:** `app/src/main/java/com/lagradost/cloudstream3/ui/home/HomeViewModel.kt:62-108`, `app/src/main/java/com/lagradost/cloudstream3/ui/result/ResultViewModel2.kt:2681-2693`, `app/src/main/java/com/lagradost/cloudstream3/utils/BackupUtils.kt:99-103`.
- **Why it breaks:** `result_resume_watching_2` only stores `parentId`, `episodeId`, `episode`, `season`, `updateTime`, `isFromDownload`. `HomeViewModel.getResumeWatching()` looks up `DOWNLOAD_HEADER_CACHE/<parentId>` (written only when `ResultViewModel2` loads a page) for `name`, `url`, `apiName`, `type`, `poster`, and drops the entry at `HomeViewModel.kt:82` (`?: return@mapNotNull null`) if missing. Syncing `result_resume_watching_2` without `download_header_cache` causes synced Continue Watching items to vanish on the peer.
- **Concrete fix:** Sync `download_header_cache/<parentId>` alongside `result_resume_watching_2` (and populate `DOWNLOAD_HEADER_CACHE` on TV from `HandoffMeta` before `GeneratorPlayer` writes `setViewPosAndResume`).

### C3. TV playback launch & background plugin install fail on real app states and non-compiling signatures
- **Claim in doc:** §2 (`GeneratorPlayer.newInstance(gen)`), §6.2 (`OfflinePlaybackHelper` `replacePlayerNavOptions`, assumes app open on TV), §9 (`PluginManager.downloadPlugin` from TV receiver).
- **Evidence:**
  - `app/src/main/java/com/lagradost/cloudstream3/ui/player/GeneratorPlayer.kt:157-170` (`newInstance(generator, index: Int, syncData: HashMap<String, String>? = null)` — `index` has no default).
  - `app/src/main/java/com/lagradost/cloudstream3/ui/player/OfflinePlaybackHelper.kt:21` (`private val replacePlayerNavOptions`).
  - `app/src/main/AndroidManifest.xml:157-174` (`MainActivity` has `exported="false"`; `AccountSelectActivity2` is the launcher).
  - `app/src/main/java/com/lagradost/cloudstream3/utils/UIHelper.kt:243-257` (`navigate` looks up `R.id.nav_host_fragment` on `FragmentActivity`).
  - `app/src/main/java/com/lagradost/cloudstream3/plugins/PluginManager.kt:757-776` (`downloadPlugin(activity: Activity, ...)`).
- **Why it breaks:**
  1. `GeneratorPlayer.newInstance(gen)` and `OfflinePlaybackHelper.replacePlayerNavOptions` do not compile as written.
  2. If TV is sitting at `AccountSelectActivity2` (cold launch, PIN-locked profile, or multi-profile prompt), `CommonActivity.activity` is `AccountSelectActivity2` (no `nav_host_fragment`), so `navigate(...)` silently no-ops while `HandoffAck` already accepted.
  3. `PluginManager.downloadPlugin` requires `Activity`, so `ExtensionSyncAdapter` running in `TvLinkService` cannot install extensions when no Activity is foregrounded.
- **Concrete fix:** Pass `(gen, 0, syncData)` and define local `NavOptions`; gate `HandoffAck` on `CommonActivity.activity is MainActivity` (returning `accepted = false, reason = "locked" | "not_ready"`); add a `Context`-based download/load wrapper over `RepositoryManager.downloadPluginToFile` + `PluginManager.loadPlugin`.

### C4. Android 14+/targetSdk 36 FGS & minSdk 23 Keystore ECDH constraints break as specified
- **Claim in doc:** §2 H3/H8 (`TvLink.init` in `CloudStreamApp.onCreate`, `FOREGROUND_SERVICE_CONNECTED_DEVICE` / `_MEDIA_PLAYBACK` on `targetSdk 36`), §4.2 ("static P-256 keypair (Android Keystore where available, else encrypted prefs)").
- **Evidence:** `gradle/libs.versions.toml:67,69` (`minSdk = "23"`, `targetSdk = "36"`), `app/src/main/AndroidManifest.xml:15-16,262-288`, `app/src/main/java/com/lagradost/cloudstream3/services/SubscriptionWorkManager.kt:35-55`.
- **Why it breaks:**
  1. Android Keystore did not support ECDH (`PURPOSE_AGREE_KEY`) until **API 31 (Android 12)**; API 23–30 TV boxes/FireSticks only support ECDSA in Keystore, so `KeyAgreement` with a Keystore EC key throws `InvalidKeyException`/`NoSuchAlgorithmException`. `EncryptedSharedPreferences` is also deprecated and notoriously flaky on API 23 TV Keystores.
  2. On Android 12+ (`targetSdk 36`), starting an FGS from `CloudStreamApp.onCreate` throws `ForegroundServiceStartNotAllowedException` whenever the process is cold-started in the background (e.g., by `SubscriptionWorkManager`).
  3. On Android 14+, `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE` requires holding runtime prerequisites (e.g., `CHANGE_WIFI_STATE`/`CHANGE_NETWORK_STATE` or CDM/Bluetooth permission) or `startForeground()` throws `SecurityException`.
- **Concrete fix:** Generate standard JCA P-256 keys (`KeyPairGenerator.getInstance("EC")`) and store in `MODE_PRIVATE` prefs/files (optionally AES-GCM Keystore-wrapped on API 23+ with fallback); start `TvLinkService` only from foreground Activity lifecycle (`onStart`) and declare `CHANGE_NETWORK_STATE` / `CHANGE_WIFI_STATE` (or use `mediaPlayback` on phone only while session active, catching `ForegroundServiceStartNotAllowedException`).

---

## High

### H1. `H5` (`GeneratorPlayer.kt`) references wrong lifecycle hooks, underestimates state gaps, and conflicts heavily with upstream
- **Claim in doc:** §2 H5 (`onViewCreated` / `onDestroyView`, 3 wrappers incl. audio), §7.1 (reads `PlayerGeneratorViewModel.state` MVI state), §6.1 (`preferredLinkIndex`).
- **Evidence:**
  - `app/src/main/java/com/lagradost/cloudstream3/ui/player/GeneratorPlayer.kt:234` (no `onViewCreated`/`onDestroyView` in `GeneratorPlayer`; uses `onBindingCreated` at `:2414` and `onDestroy` at `:1731`; `onDestroyView` is in `FullScreenPlayer.kt:234`), `:1557` (`player.setPreferredAudioTrack` is already public on `IPlayer.kt:290`), `:1625-1643` (`startPlayer()` always picks `sortLinks(currentQualityProfile).firstOrNull`), `:2560-2568` (auto-skips loading on `AUTO_SKIP_PRIORITY`).
  - `app/src/main/java/com/lagradost/cloudstream3/ui/player/PlayerGeneratorViewModel.kt:55-63` (`VideoState` only holds links/subs/stamps/loading/generatorState).
  - `git log` (`4e4ab084` modified +189 lines in `GeneratorPlayer.kt`; `COMPOSE.md` targets player migration).
- **Why it breaks:**
  1. `VideoState` does **not** hold playback status, position/duration, `currentSelectedLink`, `currentSelectedSubtitles`, `subOffsetMs`, `CurrentTracks`, or active skip stamp (`shownTimestamp` is private in `GeneratorPlayer.kt:2282`).
  2. `GeneratorPlayer.startPlayer()` ignores `Handoff.preferredLinkIndex` and overrides it via `QualityDataHelper` priority sorting.
  3. Attaching inside `GeneratorPlayer.kt` adds conflict surface in the hottest file in the repo.
- **Concrete fix:** Attach `PlayerBridge` zero-touch via `FragmentManager.registerFragmentLifecycleCallbacks` in `TvLink` (listening for `GeneratorPlayer`); pass `preferredLinkIndex` via `RemoteLinkGenerator` (either emit only the chosen link first or expose a 1-line initial-link hook); expose only `remoteLoadLink` and `remoteSetSubtitles` (or move `mMediaSession` + `IPlayer` control through `PlayerBridge`).

### H2. Profile sync breaks on account index mismatch, PIN locks, and TV playback writes
- **Claim in doc:** §8.2 (`ProfileMap{phoneAccountIdx → tvAccountIdx}`; "Profile PIN-locked accounts aren't synced unless unlocked on both").
- **Evidence:** `app/src/main/java/com/lagradost/cloudstream3/utils/DataStoreHelper.kt:168-186, 206-221, 705`, `app/src/main/java/com/lagradost/cloudstream3/ui/account/AccountSelectActivity2.kt:99-125`.
- **Why it breaks:**
  1. `DataStoreHelper` has no "unlocked" session state—`lockPin` is only checked in `AccountSelectActivity2` UI before calling `setAccount()`. Background sync cannot tell if a PIN-locked account is "unlocked" on the peer (especially after app restart or when `MainActivity` is active).
  2. `GeneratorPlayer.kt:1786` writes `setViewPosAndResume` to `DataStoreHelper.currentAccount` on TV (`DataStoreHelper.kt:705`), not the mapped `phoneAccountIdx`. If Phone is on Profile 1 (mapped to TV Profile 2) while TV is on Profile 0, TV writes Phone's handoff history into TV Profile 0 and syncs it back into Phone Profile 0.
- **Concrete fix:** Require explicit PIN entry / unlock token inside `TvLink` pairing/mapping per profile (or sync only explicitly opted-in profiles), and pass `targetAccountIdx` in `Handoff` (or switch/scope `RemoteLinkGenerator` writes, or sync only while TV active profile matches the mapped profile).

### H3. Extension sync mis-specifies `PluginData`, local `.cs3` storage, and TV-incompatible plugins
- **Claim in doc:** §9 (`PluginManager.getPluginsOnline/Local()` → `internalName, url, version, repoUrl, isOnline`; `ExtPush` writes `.cs3` to TV local plugins dir; installs missing repos/plugins).
- **Evidence:** `app/src/main/java/com/lagradost/cloudstream3/plugins/PluginManager.kt:79-85` (`PluginData`), `:186-189, 509-568` (`loadAllLocalPlugins`), `:645-659, 689-731`, `:747-755`, `:779`; `app/src/main/java/com/lagradost/cloudstream3/plugins/RepositoryManager.kt:242-244`; `app/src/main/java/com/lagradost/cloudstream3/MainActivity.kt:1379`.
- **Why it breaks:**
  1. `PluginData` has **no `repositoryUrl` field**; `RepositoryManager.getRepositories()` excludes `PREBUILT_REPOSITORIES`. Two repos can also share `internalName` (`PluginManager.kt:779`), so keying diffs on `internalName` alone causes collisions.
  2. `loadAllLocalPlugins` (`PluginManager.kt:536`) calls `removeKey(PLUGINS_KEY_LOCAL)` on every app start and scans `/Cloudstream3/plugins` (`Environment.getExternalStorageDirectory()`), requiring `MANAGE_EXTERNAL_STORAGE` (often ungrantable via UI on Android TV/FireTV). Pushing directly to `getExternalFilesDir(null)/plugins` works for immediate load but gets wiped from `PLUGINS_KEY_LOCAL` on next boot.
  3. Blindly syncing TV to phone's version downgrades TV if TV's `auto_update_plugins` (`MainActivity.kt:1379`) is ahead, and pushing/auto-installing phone plugins that rely on WebView/touch `openSettings` or `requiresResources` can crash or hang TV.
- **Concrete fix:** Infer `repoUrl` from `getPluginPath` folder hash (`getPluginSanitizedFileName`) or key online plugins by `(repoUrl, internalName)`; store pushed local `.cs3` files in a dedicated `filesDir/tvlink_local_plugins` dir loaded by `TvLink` on startup; only upgrade (`phone.version > tv.version`), never downgrade; filter or warn on NSFW/incompatible plugins.

### H4. `interceptor` / `extractorVerifierJob` / `CloudflareKiller` claims are factually inaccurate
- **Claim in doc:** §6.1: sends WebView UA + Cookie from phone's cookie jar; computes `requiresPhone` by checking `getVideoInterceptor` overrides on the **extractor**.
- **Evidence:** `library/src/commonMain/kotlin/com/lagradost/cloudstream3/MainAPI.kt:679` (`extractorVerifierJob`), `:702` (`getVideoInterceptor`); `app/src/main/java/com/lagradost/cloudstream3/ui/player/GeneratorPlayer.kt:277`; `app/src/main/java/com/lagradost/cloudstream3/ui/player/CS3IPlayer.kt:2008-2030`; `app/src/main/java/com/lagradost/cloudstream3/network/CloudflareKiller.kt:40-51, 98-100`.
- **Why it breaks:**
  1. `getVideoInterceptor(ExtractorLink)` lives on **`MainAPI`** (`getApiFromNameNull(link.source)`), not `ExtractorApi`, and runs regardless of whether `extractorData` is null.
  2. `GeneratorPlayer.kt:277` also spawns `MainAPI.extractorVerifierJob(link.extractorData)` as an in-process keep-alive coroutine—ignored by `requiresPhone` and missing on TV if the provider isn't loaded or uses session state.
  3. `SendToTvAction.runAction` only receives `LinkLoadingResult`—it has no handle to a provider's per-instance `CloudflareKiller.savedCookies`, and CDN stream hosts often differ from the provider host where `cf_clearance` was solved.
- **Concrete fix:** Compute `requiresPhone` by checking `getApiFromNameNull(link.source)` for overrides of `getVideoInterceptor` OR non-null `extractorData` with `extractorVerifierJob`; read `CookieManager.getInstance()?.getCookie(link.url)` + `WebViewResolver.webViewUserAgent` (if initialized) rather than assuming access to `CloudflareKiller.savedCookies`.

### H5. `SendToTvAction` with `oneSource = false` blocks handoff on the slowest extractor and can fire while disconnected
- **Claim in doc:** §6.1 (`oneSource = false`, `shouldShow = TvLink.hasActiveSession`), §10 (sets `defaultPlayer` pref to `SendToTvAction.uniqueId()` on connect, restores on disconnect).
- **Evidence:** `app/src/main/java/com/lagradost/cloudstream3/ui/result/ResultViewModel2.kt:1422-1430, 1656`; `app/src/main/java/com/lagradost/cloudstream3/ui/result/EpisodeAdapter.kt:85-91`; `app/src/main/java/com/lagradost/cloudstream3/actions/VideoClickAction.kt:183-189`; `shared/src/commonMain/kotlin/com/lagradost/cloudstream4/DevicePreferenceStore.kt:173`.
- **Why it breaks:**
  1. `ResultViewModel2.kt:1656` awaits *all* extractors in `loadLinks()` before calling `runActionSafe()`, unlike `GeneratorPlayer` which starts playing as soon as a high-priority link arrives (`AUTO_SKIP_PRIORITY`) or user taps "Skip loading". Slow/hanging extractors stall TV handoff for 15–30s.
  2. If phone crashes or is force-stopped while connected, `player_default_key` stays set to `SendToTvAction.uniqueId()`. On next launch (disconnected), `VideoClickActionHolder.uniqueIdToId` (`VideoClickAction.kt:183`) ignores `shouldShow`, so tapping an episode still invokes `SendToTvAction`.
  3. `ResultViewModel2.kt:1422` prioritizes Chromecast (`isConnectedToChromecast()`) over `getPlayerAction(ctx)`.
- **Concrete fix:** On startup, if `player_default_key == SendToTvAction.uniqueId()`, restore the saved previous default player immediately; for slow extractors, either expose a progress/skip UI or stream `LinkFound` incrementally to TV (same `RemoteLinkGenerator` path as `ResolveRequest`).

### H6. `TvLinkSettingsScreen` leaks into `BackupUtils` and breaks `MainActivity` nav bar highlighting
- **Claim in doc:** §2 H6/H7, §4.2, §10 (`TvLinkSettingsScreen` is `SearchableSettings`, `tvlink_` keys are device-local/non-synced).
- **Evidence:** `shared/src/androidMain/kotlin/com/mihon/common/preference/AndroidPreferenceStore.kt:10`, `app/src/main/java/com/lagradost/cloudstream3/utils/BackupUtils.kt:57-115, 144`, `app/src/main/java/com/lagradost/cloudstream3/MainActivity.kt:509-528, 591-607`.
- **Why it breaks:**
  1. `SearchableSettings` / `AppSettings` uses `AndroidPreferenceStore` → `PreferenceManager.getDefaultSharedPreferences`, which **`BackupUtils` backs up and restores** (`BackupUtils.kt:144`). Without adding `"tvlink_"` to `BackupUtils.nonTransferableKeys`, restoring a phone backup onto TV (or vice versa) overwrites `tvlink_` role, port, and paired-device settings.
  2. `MainActivity.updateNavBar` (`MainActivity.kt:509-528, 591-607`) hardcodes every settings fragment ID; omitting the new `mobile_navigation.xml` destination ID hides the bottom bar / TV nav rail and breaks Settings tab selection.
- **Concrete fix:** Use a dedicated `DataStore`/`PreferenceStore` backed by `tvlink_prefs` inside `TvLinkSettingsScreen` (leaving `BackupUtils` untouched), and add the destination ID to `MainActivity.updateNavBar` (or host TV Link settings inside an existing settings flow/Compose dialog).

---

## Medium

### M1. `H4` programmatic `ComposeView` media bar clashes with `activity_main.xml` / `activity_main_tv.xml`
- **Claim in doc:** §2 H4 ("Adds a `ComposeView` media bar above bottom nav (programmatic, no XML edit)").
- **Evidence:** `app/src/main/res/layout/activity_main.xml:52-89`, `app/src/main/res/layout/activity_main_tv.xml:15-99`, `app/src/main/java/com/lagradost/cloudstream3/MainActivity.kt:502-507, 565-566`.
- **Why it breaks:** `homeRoot` is a `FrameLayout` with a full-screen `compose_view` (`activity_main.xml:86-89`). Adding an overlay `ComposeView` above `nav_view` without shrinking `nav_host_fragment` covers the bottom of episode/search lists, and floats mid-screen on destinations where `nav_view` is hidden (`isNavVisible == false`). Meanwhile, `cast_mini_controller_holder` (`activity_main.xml:64-83`) is already constrained above `nav_view` and hidden on player/result screens (`MainActivity.kt:502-507`).
- **Concrete fix:** Inject the media bar `ComposeView` into `cast_mini_controller_holder` (zero XML changes, automatic layout push + player/result hiding) rather than overlaying `homeRoot`.

### M2. QR scanner & generator dependencies conflict with repo reality (and fail without Play Store)
- **Claim in doc:** §1 ("`zxing-core` (generate on TV, ~0.5 MB) + scanning via **Google code scanner (`play-services-code-scanner`)** on phone... GMS is already a dependency (Cast)").
- **Evidence:** `app/build.gradle.kts:248, 269`, `gradle/libs.versions.toml:49, 121, 141`, `app/src/main/java/com/lagradost/cloudstream3/ui/settings/SettingsAccount.kt:72`.
- **Why it breaks:** `qrcode-kotlin` (`4.5.0`) is **already** bundled in `:app` (adding `zxing-core` is redundant). `play-services-code-scanner` is **not** in deps (`media3-cast` only brings `play-services-cast-framework`) and fails completely on degoogled ROMs, microG, Amazon Fire tablets, and offline devices because it dynamically downloads an MLKit module from Play Store.
- **Concrete fix:** Use existing `qrcode-kotlin` on TV; for phone QR scanning, make `play-services-code-scanner` optional or rely on the 6-digit SAS PIN / deep-link URI (`cstvlink://pair?...`) with an in-app ZXing/CameraX scanner only if needed.

### M3. NSD / mDNS & `ktor-server-cio` reliability on API 23–33 Android TV / FireStick
- **Claim in doc:** §1 (`ktor-server-cio` 3.5.0), §4.1 (NSD pattern copied from `FcastManager.kt`, browse only when media bar/TV Link screen visible).
- **Evidence:** `app/src/main/java/com/lagradost/cloudstream3/actions/temp/fcast/FcastManager.kt:76-135, 192`, `app/src/main/AndroidManifest.xml:87` (`largeHeap="true"`).
- **Why it breaks:**
  1. `FcastManager.kt:115` calls deprecated `NsdManager.resolveService` concurrently on API < 34 without a serial queue (Android drops concurrent resolves with `FAILURE_ALREADY_ACTIVE`) and `serviceInfo.host.hostAddress` (`:192`) can NPE or return link-local IPv6 on dual-stack/Ethernet TV boxes without `WifiManager.MulticastLock`.
  2. Browsing only when the media bar is visible creates a discovery deadlock if the user starts playback directly on TV and expects the media bar to appear on phone.
  3. `ktor-server-cio` 3.5.0 on 1 GB RAM API 23 FireSticks (alongside ExoPlayer + TorrServer + plugins) has unverified runtime/memory overhead and no TLS.
- **Concrete fix:** Serialize `NsdManager.resolveService` calls on API < 34, prefer IPv4 addresses, acquire `MulticastLock` during active browse, and cache last-known `(deviceId -> ip:port)` for fast direct-TCP probe on phone app foreground (falling back to NSD). Benchmark `ktor-server-cio` on API 23 early in P0 (or use a lightweight `ServerSocket` + WS frame loop).

### M4. Remote UX gaps: missing video quality / speed / resize, CEC volume mismatch, and D-pad pairing friction
- **Claim in doc:** §7.1–7.3 (`PlayerState`, `PlayerCmd`, `AudioManager.adjustStreamVolume`, `SimpleBasePlayer` volume keys), §4.3 (TV approval dialog).
- **Evidence:** `app/src/main/java/com/lagradost/cloudstream3/ui/player/GeneratorPlayer.kt:1422-1448` (`showTracksDialogue` exposes `allVideoTracks` + `allAudioTracks`), `app/src/main/java/com/lagradost/cloudstream3/ui/player/IPlayer.kt:211, 287`.
- **Why it breaks:**
  1. `PlayerState` / `PlayerCmd` omit `videoTracks` (`setMaxVideoSize` for HLS/DASH quality), `playbackSpeed`, and `resizeMode`.
  2. `AudioManager.adjustStreamVolume` on TV boxes with HDMI-CEC passthrough/fixed volume often does nothing, and `media3` `MediaSession` + `SimpleBasePlayer` only routes phone hardware volume keys when configured as `PLAYBACK_TYPE_REMOTE` (`DeviceInfo`).
  3. Requiring TV D-pad confirmation for QR pairing (`§4.3`) forces using the TV remote right when the user wants phone control, and pops modal UI over active TV playback.
- **Concrete fix:** Add `videoTracks`, `speed`, and `resizeMode` to `PlayerState`/`PlayerCmd`; skip TV approval dialog when paired via authenticated QR token (keep it only for unauthenticated PIN); configure `SimpleBasePlayer` with `PLAYBACK_TYPE_REMOTE`.

### M5. `OnSharedPreferenceChangeListener` GC pitfall & `Sync` batch/timestamp hazards
- **Claim in doc:** §8.2 (`OnSharedPreferenceChangeListener` on `rebuild_preference`, `BackupUtils` ignored, `video_pos_dur` coalesced).
- **Evidence:** `app/src/main/java/com/lagradost/cloudstream3/utils/DataStore.kt:85, 175`, `app/src/main/java/com/lagradost/cloudstream3/utils/BackupUtils.kt:171-200, 277`.
- **Why it breaks:** Android's `SharedPreferencesImpl` stores listeners in a `WeakHashMap`—if `PrefsSyncAdapter` doesn't retain a strong field reference, GC (`DataStore.kt:85` calls `System.gc()`) silently unregisters sync. Additionally, `BackupUtils.restore()` writes bulk keys and recreates `MainActivity`, which can replay old backup timestamps as fresh HLC edits and clobber newer peer state.
- **Concrete fix:** Hold the listener in a singleton field on `PrefsSyncAdapter`; pause/suppress listener during `BackupUtils.restore` or stamp restored keys with `hlc = 0` (lower than any live edit).

---

## Low

### L1. `TORRENT` / `MAGNET` handoff assumes TV has `CommonActivity.activity` and ignores user prompt
- **Claim in doc:** §6.1 ("`TORRENT`/`MAGNET`: send; TV uses its own torrent engine (upstream `Torrent.kt`)").
- **Evidence:** `app/src/main/java/com/lagradost/cloudstream3/ui/player/Torrent.kt:20-21, 217-220`.
- **Why it breaks:** `Torrent.transformLink` throws `IllegalArgumentException("No activity")` if `CommonActivity.activity` is null, and running TorrServer (Go binary) + ExoPlayer on low-RAM TV boxes often OOMs.
- **Concrete fix:** Only mark `TORRENT`/`MAGNET` playable on TV when TV `caps` explicitly advertises torrent support (and `MainActivity` is active).

### L2. Simpler alternatives under-explored (`FcastManager` + `media3` `MediaSession`/`MediaController`)
- **Claim in doc:** §4.1 copies `FcastManager` pattern; §7.3 builds custom `PlayerState`/`PlayerCmd` + `SimpleBasePlayer` facade.
- **Evidence:** `app/src/main/java/com/lagradost/cloudstream3/actions/temp/fcast/FcastManager.kt`, `Packets.kt`, `MainActivity.kt:2001`; `app/src/main/java/com/lagradost/cloudstream3/ui/player/PlayerView.kt:642-646` (`mMediaSession`).
- **Why it breaks (complexity):** Rebuilding transport, media notification, and state sync from scratch duplicates existing `FcastSession`/`Packets` and `media3-session` (`mMediaSession`) already in the APK.
- **Concrete fix:** Either (a) keep `:lanlink` WebSocket for sync/extensions/resolve-requests but use `GeneratorPlayer`'s existing `mMediaSession` (`MediaSession` custom `SessionCommand`s + `MediaController` state bridge) on TV so remote control doesn't duplicate ExoPlayer state tracking, or (b) evaluate extending `FcastManager` (which already stubs `registerReceiver: Boolean`) if basic playback + transport suffices before adding custom sync.

---

## Top 5 Changes

1. **Replace `List<ExtractorLink>` in wire messages with a `@Serializable sealed interface WireLink`** (`Direct`, `Drm`, `Playlist`) so `DrmExtractorLink` and `ExtractorLinkPlayList` don't silently drop fields (C1).
2. **Include `download_header_cache/<parentId>` in Sync and populate it from `HandoffMeta` on TV** so Continue Watching works across devices (C2).
3. **Fix TV lifecycle/hook assumptions:** pass `(gen, 0, syncData)` to `GeneratorPlayer.newInstance`, gate `HandoffAck` on `MainActivity` being unlocked/active, attach `PlayerBridge` via `FragmentLifecycleCallbacks`, and add a `Context`-safe plugin download/load path (C3, H1, H2).
4. **Fix Android 23–36 platform flaws:** drop Keystore ECDH (use JCA P-256 + `MODE_PRIVATE` storage), never start FGS from `CloudStreamApp.onCreate`, drop `play-services-code-scanner` (reuse existing `qrcode-kotlin`), and place the media bar in `cast_mini_controller_holder` (C4, M1, M2).
5. **Isolate `tvlink_` settings from `BackupUtils` and fix extension diffing:** back `TvLinkSettingsScreen` with `tvlink_prefs`, track `(repoUrl, internalName)` instead of `PluginData.repoUrl`, keep pushed local `.cs3` files out of `PLUGINS_KEY_LOCAL`'s wiped scan, and never downgrade newer TV plugins (H3, H6).
