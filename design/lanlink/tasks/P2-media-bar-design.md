# P2 media bar — message and ownership design

Director's simplified brief supersedes the lease/takeover sections of T03. Implement A, then B, then C; each slice must work end to end before the next. First milestone is phone Pause → TV paused → phone snapshot shows paused.

## Messages

Two optional v1 envelope types use the existing authenticated encrypted connection; old builds ignore them. `PlayerSnapshot` contains a random `playerGen`, increasing `seq`, active/playing/buffering, position/duration, display title/episode/TV name, and capability flags. No player means an inactive snapshot. Artwork is optional bounded inline thumbnail data (no URL); until available use a neutral poster placeholder. B adds bounded source/subtitle/audio/quality option lists with random per-generation IDs, labels, selected IDs and disabled reasons. C adds optional verified TV system-volume state. No stream URLs, headers, account data or provider objects enter these messages or their toString/logs. Apply explicit size bounds; trim optional artwork/options first.

`PlayerCommand = {id, playerGen, action, arg}`: random id, opaque generation, enum action, bounded primitive/option ID. A uses explicit Play/Pause and absolute Seek; ±10 seconds resolves against the latest TV position. Do not use toggle retries. B adds select-option commands; C adds explicit volume. No ack, lease, takeover, Busy or second-phone state. Keep a bounded duplicate-ID cache per live player generation; phones never automatically replay commands on reconnect. Drop duplicate/old-generation/invalid commands with enum-only logs.

## Ownership and delivery

TV player is authoritative. One small tvlink bridge owns the current GeneratorPlayer attachment and random generation. New player/episode/reload invalidates the generation and old option IDs. Existing lifecycle callbacks attach/detach; the small H4 remotePort delegates only private player operations. All player reads/actions run on main, commands in arrival order, checking live authenticated peer/control grant and current player generation immediately before execution. Every paired connected authorized phone may control. No new actor framework or handoff lease coupling.

TV sends snapshots on session attach, player attach/detach/change and about once per second while playing. The periodic read also observes TV-remote pause/seek. Freeze an immutable main-thread snapshot, then serialize/send off main; never hold session/runtime locks during player calls, callbacks or socket writes. Send latest state to all live paired sessions without waiting for one slow socket. Close cancels that session's send work.

Phone keeps the latest snapshot for its authenticated selected TV/session; ignore older seq in that session/generation, accept a new announced generation and clear pending. Bind callbacks to the exact current session so a late old session cannot restore the bar. A command shows pending until the next newer snapshot; after five seconds show only “TV didn't respond”. Do not optimistically change confirmed playing/position. On disconnect retain display with “Reconnecting to <TV>...” for ten seconds, then hide; reconnect accepts the TV's fresh state. No background command replay. Rotation uses the shared state flow; active Chromecast hides bar and sheet.

## UI, hooks and gates

H3 injects one lifecycle-owned ComposeView into cast_mini_controller_holder, using its layout space above bottom navigation. H4 adds only fenced remotePort delegates; report exact upstream added/deleted counts. Everything else stays in tvlink/ or lanlink/. Bar: poster, title/episode, Playing on TV, play/pause, progress. Tap opens sheet with play/pause, seek and ±10 seconds. Touch targets ≥48dp, clear focus, accessible labels, Back closes sheet. B adds checked options and disabled reasons; C hides unsupported system volume with “Use the TV remote for volume”. Notifications/lock screen and next/previous are deferred.

Gates: focused protocol/bridge tests, production wiring, then real-pair WhiteWolf emulator user flows and actual light/dark/small-phone screenshots reviewed by Sol. Refusal-fix Gradle/device work has priority. Only Director touches real devices.
