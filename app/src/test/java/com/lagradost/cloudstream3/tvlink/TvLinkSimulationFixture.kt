package com.lagradost.cloudstream3.tvlink

import android.content.Context
import android.graphics.Bitmap
import android.util.Rational
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.lanlink.noise.NoiseHandshake
import com.lagradost.cloudstream3.lanlink.noise.NoiseRole
import com.lagradost.cloudstream3.lanlink.pairing.PairingInvite
import com.lagradost.cloudstream3.lanlink.pairing.PairingWindow
import com.lagradost.cloudstream3.lanlink.transport.TransportAlarm
import com.lagradost.cloudstream3.lanlink.transport.TransportDeadlineScheduler
import com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingResult
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.lanlink.wire.PlayerCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionGroup
import com.lagradost.cloudstream3.lanlink.wire.PlayerVolumeCommand
import com.lagradost.cloudstream3.lanlink.wire.WireHeader
import com.lagradost.cloudstream3.lanlink.wire.WireMediaType
import com.lagradost.cloudstream3.lanlink.remote.PlayerRemoteView
import com.lagradost.cloudstream3.tvlink.cw.ContinueWatchingTvHook
import com.lagradost.cloudstream3.tvlink.cw.CwResolvedPlayback
import com.lagradost.cloudstream3.tvlink.handoff.HeaderCachePort
import com.lagradost.cloudstream3.tvlink.handoff.HeaderCacheWriter
import com.lagradost.cloudstream3.tvlink.handoff.PhoneResumePositionStore
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingSessionContext
import com.lagradost.cloudstream3.tvlink.handoff.ProfileBindingStore
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import com.lagradost.cloudstream3.tvlink.handoff.ProviderCapabilities
import com.lagradost.cloudstream3.tvlink.handoff.RemoteLinkGenerator
import com.lagradost.cloudstream3.tvlink.handoff.SendToTvRequest
import com.lagradost.cloudstream3.tvlink.handoff.TvLinkPhoneHandoff
import com.lagradost.cloudstream3.tvlink.handoff.TvResumePositionStore
import com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus
import com.lagradost.cloudstream3.tvlink.handoff.HandoffFailure
import com.lagradost.cloudstream3.tvlink.handoff.TvResumePositionWriter
import com.lagradost.cloudstream3.tvlink.TvLaunchCaller
import com.lagradost.cloudstream3.tvlink.TvLaunchHostKind
import com.lagradost.cloudstream3.tvlink.TvLaunchHostPort
import com.lagradost.cloudstream3.tvlink.TvLaunchHostSnapshot
import com.lagradost.cloudstream3.tvlink.TvLaunchSession
import com.lagradost.cloudstream3.tvlink.player.EpisodeNavUi
import com.lagradost.cloudstream3.tvlink.player.EpisodeOutboundLane
import com.lagradost.cloudstream3.tvlink.player.PlayerBridgeController
import com.lagradost.cloudstream3.tvlink.player.PlayerEpisodeTracker
import com.lagradost.cloudstream3.tvlink.player.PlayerSnapshotBroadcaster
import com.lagradost.cloudstream3.tvlink.player.TvEpisodeNavGate
import com.lagradost.cloudstream3.tvlink.player.TvEpisodeNavTvHook
import com.lagradost.cloudstream3.tvlink.player.TvLinkPlayerController
import com.lagradost.cloudstream3.ui.player.CSPlayerEvent
import com.lagradost.cloudstream3.ui.player.CurrentTracks
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.GeneratorState
import com.lagradost.cloudstream3.ui.player.IPlayer
import com.lagradost.cloudstream3.ui.player.PlayerEvent
import com.lagradost.cloudstream3.ui.player.PlayerEventSource
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.SubtitleCue
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.VideoGenerator
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.ui.player.VideoState
import com.lagradost.cloudstream3.ui.player.VideoTrack
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.DataStoreHelper.PosDur
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import java.util.PriorityQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import com.lagradost.cloudstream3.tvlink.remote.TvEditField
import com.lagradost.cloudstream3.tvlink.remote.TvRemoteCore
import com.lagradost.cloudstream3.tvlink.remote.TvRemoteEnv
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Deterministic virtual nanosecond clock shared by keepalives, keepalive deadlines and player ticks. */
internal class SimulationClock : AutoCloseable {
    internal data class Task(
        val id: Long,
        val deadlineNanos: Long,
        val action: () -> Unit,
    ) {
        @Volatile var cancelled: Boolean = false
        fun cancel() { cancelled = true }
    }

    private val lock = Any()
    private var nowNanos = 0L
    private var nextId = 0L
    private val tasks = PriorityQueue<Task>(compareBy<Task> { it.deadlineNanos }.thenBy { it.id })

    fun nowNanos(): Long = synchronized(lock) { nowNanos }
    val nowMs: Long get() = nowNanos() / 1_000_000L

    fun newScheduler(offloadActions: Boolean = false): SimulationScheduler =
        SimulationScheduler(this, offloadActions)

    internal fun schedule(deadlineNanos: Long, action: () -> Unit): Task {
        val task = synchronized(lock) {
            Task(++nextId, deadlineNanos.coerceAtLeast(nowNanos), action).also { tasks += it }
        }
        return task
    }

    fun advanceByMillis(millis: Long) {
        require(millis >= 0L) { "virtual time cannot move backwards" }
        advanceTo(nowNanos() + millis * 1_000_000L)
    }

    fun advanceTo(targetNanos: Long) {
        while (true) {
            val task: Task
            synchronized(lock) {
                while (tasks.isNotEmpty() && tasks.peek()?.cancelled == true) tasks.poll()
                val next = tasks.peek()
                if (next == null || next.deadlineNanos > targetNanos) {
                    if (nowNanos < targetNanos) nowNanos = targetNanos
                    return
                }
                tasks.poll()
                if (next.deadlineNanos > nowNanos) nowNanos = next.deadlineNanos
                task = next
            }
            if (!task.cancelled) task.action()
        }
    }

    override fun close() {
        synchronized(lock) {
            tasks.forEach { it.cancel() }
            tasks.clear()
        }
    }
}

/** Per-owner virtual scheduler view; close cancels only this owner's alarms. */
internal class SimulationScheduler(
    private val clock: SimulationClock,
    private val offloadActions: Boolean = false,
) : PhoneDeadlineScheduler {
    private val closed = AtomicBoolean(false)
    private val owned = CopyOnWriteArraySet<SimulationClock.Task>()
    private val fired = AtomicLong(0L)
    private val worker: ExecutorService? = if (offloadActions) {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "tvlink-sim-scheduled").apply { isDaemon = true }
        }
    } else null

    val firedCount: Long get() = fired.get()

    override fun nowNanos(): Long = clock.nowNanos()

    override fun scheduleAt(deadlineNanos: Long, action: () -> Unit): TransportAlarm {
        if (closed.get()) return TransportAlarm { }
        val task = clock.schedule(deadlineNanos) {
            if (!closed.get()) {
                val execute = {
                    if (!closed.get()) {
                        fired.incrementAndGet()
                        action()
                    }
                }
                val exec = worker
                if (exec == null) {
                    execute()
                } else {
                    val latch = CountDownLatch(1)
                    try {
                        exec.execute {
                            try { execute() } finally { latch.countDown() }
                        }
                        latch.await()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        owned += task
        return TransportAlarm {
            task.cancel()
            owned.remove(task)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        owned.forEach { it.cancel() }
        owned.clear()
        worker?.shutdownNow()
    }
}

internal class SimHeaderCache : HeaderCachePort {
    val entries = ConcurrentHashMap<String, DownloadObjects.DownloadHeaderCached>()
    override fun write(id: String, header: DownloadObjects.DownloadHeaderCached) { entries[id] = header }
    override fun read(id: String): DownloadObjects.DownloadHeaderCached? = entries[id]
}

internal class SimPhoneResumeStore(var position: Long = 0L, var duration: Long = 0L) : PhoneResumePositionStore {
    override fun read(episodeId: Int): PosDur? =
        if (position >= 0L && duration > 0L) PosDur(position, duration) else null
}

internal class SimTvResumeStore(var position: Long = -1L, var duration: Long = 0L) : TvResumePositionStore {
    data class Write(val account: Int, val episodeId: Int, val position: Long, val duration: Long)
    val writes = CopyOnWriteArrayList<Write>()
    override fun read(accountKeyIndex: Int, episodeId: Int): PosDur? =
        if (position >= 0L) PosDur(position, duration) else null
    override fun write(accountKeyIndex: Int, episodeId: Int, position: Long, duration: Long) {
        writes += Write(accountKeyIndex, episodeId, position, duration)
        this.position = position
        this.duration = duration
    }
}

/**
 * Fake TV player at the real IPlayer seam. Position is derived from the shared virtual clock so
 * 3 h of playback runs without wall-clock waiting. Real GeneratorPlayer/PlayerRemotePort and
 * PlayerBridgeController produce/execute the wire snapshots and commands.
 */
internal class SimTvPlayer(
    private val clock: SimulationClock,
    @Volatile var durationMs: Long = 4L * 60L * 60L * 1000L,
) : IPlayer {
    @Volatile var playing: Boolean = false
    @Volatile private var anchorNanos: Long = clock.nowNanos()
    @Volatile private var anchorPositionMs: Long = 0L
    val handledEvents = CopyOnWriteArrayList<CSPlayerEvent>()
    val savedCount = AtomicLong(0L)

    fun startAt(positionMs: Long = 0L) {
        anchorPositionMs = positionMs.coerceIn(0L, durationMs)
        anchorNanos = clock.nowNanos()
        playing = true
    }

    fun stop() { playing = false }

    private fun currentPosition(): Long {
        val elapsed = if (playing) (clock.nowNanos() - anchorNanos).coerceAtLeast(0L) / 1_000_000L else 0L
        return (anchorPositionMs + elapsed).coerceIn(0L, durationMs)
    }

    private fun commit() {
        anchorPositionMs = currentPosition()
        anchorNanos = clock.nowNanos()
    }

    override fun getPlaybackSpeed(): Float = 1f
    override fun setPlaybackSpeed(speed: Float) = Unit
    override fun getIsPlaying(): Boolean = playing
    override fun getDuration(): Long = durationMs
    override fun getPosition(): Long = currentPosition()
    override fun seekTime(time: Long, source: PlayerEventSource) {
        val target = if (time < 0L) currentPosition() else currentPosition() + time
        seekTo(target, source)
    }
    override fun seekTo(time: Long, source: PlayerEventSource) {
        anchorPositionMs = time.coerceIn(0L, durationMs)
        anchorNanos = clock.nowNanos()
    }
    override fun getSubtitleOffset(): Long = 0L
    override fun setSubtitleOffset(offset: Long) = Unit
    override fun initCallbacks(eventHandler: (PlayerEvent) -> Unit, requestedListeningPercentages: List<Int>?) = Unit
    override fun releaseCallbacks() = Unit
    override fun updateSubtitleStyle(style: com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle) = Unit
    override fun saveData() { savedCount.incrementAndGet() }
    override fun addTimeStamps(timeStamps: List<VideoSkipStamp>) = Unit
    override fun loadPlayer(
        context: Context,
        sameEpisode: Boolean,
        link: ExtractorLink?,
        data: com.lagradost.cloudstream3.ui.player.ExtractorUri?,
        startPosition: Long?,
        subtitles: Set<SubtitleData>,
        subtitle: SubtitleData?,
        autoPlay: Boolean?,
        preview: Boolean,
    ) {
        startAt(startPosition ?: 0L)
    }
    override fun reloadPlayer(context: Context) = Unit
    override fun getPreview(fraction: Float): Bitmap? = null
    override fun hasPreview(): Boolean = false
    override fun setActiveSubtitles(subtitles: Set<SubtitleData>) = Unit
    override fun setPreferredSubtitles(subtitle: SubtitleData?): Boolean = false
    override fun getCurrentPreferredSubtitle(): SubtitleData? = null
    override fun handleEvent(event: CSPlayerEvent, source: PlayerEventSource) {
        handledEvents += event
        when (event) {
            CSPlayerEvent.Play -> { if (!playing) { commit(); playing = true } }
            CSPlayerEvent.Pause -> { if (playing) { commit(); playing = false } }
            CSPlayerEvent.PlayPauseToggle -> { if (playing) { commit(); playing = false } else { commit(); playing = true } }
            CSPlayerEvent.Restart -> { anchorPositionMs = 0L; anchorNanos = clock.nowNanos() }
            else -> Unit
        }
    }
    override fun onStop() = Unit
    override fun onPause() = Unit
    override fun onResume(context: Context) = Unit
    override fun release() { playing = false }
    override fun isActive(): Boolean = true
    override fun getVideoTracks(): CurrentTracks = CurrentTracks(
        currentVideoTrack = null,
        currentAudioTrack = null,
        currentTextTracks = emptyList(),
        allVideoTracks = emptyList(),
        allAudioTracks = emptyList(),
        allTextTracks = emptyList(),
    )
    override fun getAspectRatio(): Rational? = null
    override fun setMaxVideoSize(width: Int, height: Int, id: String?) = Unit
    override fun setPreferredAudioTrack(trackLanguage: String?, id: String?, formatIndex: Int?) = Unit
    override fun getSubtitleCues(): List<SubtitleCue> = emptyList()
}

private class SimPairingInvite(
    override val host: String,
    override val port: Int,
    keyId: ByteArray,
    secret: ByteArray,
    override val expiresAtMillis: Long,
    override val name: String,
) : PairingInvite {
    private val keyIdBytes = keyId.copyOf()
    private val secretBytes = secret.copyOf()
    override val keyId: ByteArray get() = keyIdBytes.copyOf()
    override val secret: ByteArray get() = secretBytes.copyOf()
    override fun close() {
        keyIdBytes.fill(0)
        secretBytes.fill(0)
    }
}

/**
 * TV-side test glue using production PlayerBridgeController/Broadcaster over a real GeneratorPlayer.
 *
 * Why this is not the production [TvLinkPlayerBridge] object: that object is a FragmentActivity/
 * GeneratorPlayer singleton built on `android.os.Handler(Looper.getMainLooper())` and
 * FragmentLifecycleCallbacks, neither available in a local JVM test without an Android harness.
 * This fixture composes the same production seams it drives (PlayerBridgeController,
 * PlayerSnapshotBroadcaster, PlayerRemotePort, GeneratorPlayer) and mirrors only that thin Android
 * glue. Next/previous/countdown behavior must live in production classes called by both, never
 * here.
 */
/** Real remote source plus a fake system volume, so snapshots carry volume and commands change it. */
internal class SimVolumeSource(
    private val delegate: com.lagradost.cloudstream3.tvlink.player.PlayerRemoteSource,
    private val bridge: SimTvPlayerBridge,
) : com.lagradost.cloudstream3.tvlink.player.PlayerRemoteSource by delegate {
    override fun buildSnapshot(playerGen: String, seq: Long, tvName: String) =
        delegate.buildSnapshot(playerGen, seq, tvName).copy(
            volume = com.lagradost.cloudstream3.lanlink.wire.PlayerVolume(0, bridge.tvVolumeLevel, 15),
        )

    override fun executePlayerVolumeCommand(command: PlayerVolumeCommand): Boolean {
        bridge.volumeCommandLevels += command.level
        bridge.tvVolumeLevel = command.level
        return true
    }
}

internal enum class TvPlayerSwapOrder { DETACH_THEN_ATTACH, ATTACH_THEN_DETACH }

internal class SimTvPlayerBridge(
    private val clock: SimulationClock,
    private val tvName: String = "Living Room TV",
    private var defaultDurationMs: Long = 4L * 60L * 60L * 1000L,
    private val autoplayEnabled: () -> Boolean = { true },
    private val runOnMain: (() -> Unit) -> Unit = { it() },
) : AutoCloseable, TvEpisodeNavTvHook {
    private val lock = Any()
    private var episodePort: TvLinkReceiverSessionPort? = null
    @Volatile private var episodeSenderSession: ReceiverSessionTransport? = null
    private val episodeOutbound = EpisodeOutboundLane(log = { TvLinkLog.log(it) })
    private val episodeTracker = PlayerEpisodeTracker(
        nowMs = { clock.nowMs },
        autoplayEnabled = autoplayEnabled,
        sendRequest = { request, onResult -> sendEpisodeRequest(request, onResult) },
        sendCancel = { cancel -> sendEpisodeCancel(cancel) },
        launchStaged = { handoff, peer, done ->
            val port = episodePort
            if (port == null) done(false) else port.launchStagedEpisodeHandoff(handoff, peer, done)
        },
        nativePrevious = { synchronized(lock) { currentGenerator?.remoteNativePrev() } },
        nativeNext = { synchronized(lock) { currentGenerator?.remoteNativeNext() } },
    )
    private val controller = PlayerBridgeController(
        newId = { java.util.UUID.randomUUID().toString() },
        log = { TvLinkLog.log(it) },
        nowMs = { clock.nowMs },
        episodeUi = { episodeTracker.ui.value },
    )
    private val broadcaster = PlayerSnapshotBroadcaster(log = { TvLinkLog.log(it) })
    private val scheduler = clock.newScheduler()
    private var attachedSource: com.lagradost.cloudstream3.tvlink.PlayerRemotePort? = null
    private var controllerSource: com.lagradost.cloudstream3.tvlink.player.PlayerRemoteSource? = null
    private var volumeSource: SimVolumeSource? = null
    private var currentGenerator: GeneratorPlayer? = null

    /** Fake TV system volume (0..15) exposed through the real snapshot/command path. */
    @Volatile var tvVolumeLevel: Int = 5
    val volumeCommandLevels = CopyOnWriteArrayList<Int>()
    private var samplingAlarm: TransportAlarm? = null
    private var afterActionAlarm: TransportAlarm? = null
    private var samplingScheduled = false
    private var closed = false

    var currentPlayer: SimTvPlayer? = null
        private set
    var currentEpisode: ResultEpisode? = null
        private set
    var currentLinks: List<VideoLink> = emptyList()
        private set

    val episodeUi: EpisodeNavUi get() = episodeTracker.ui.value
    val episodeStaged: Boolean get() = episodeTracker.hasStagedHandoff()

    private fun sendEpisodeRequest(
        request: com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingRequest,
        onResult: (Boolean) -> Unit,
    ) {
        episodeOutbound.sendRequest(
            session = episodeSenderSession,
            request = request,
            isPending = episodeTracker::isRequestPending,
            onResult = onResult,
        )
    }

    private fun sendEpisodeCancel(cancel: com.lagradost.cloudstream3.lanlink.wire.ContinueWatchingCancel) {
        episodeOutbound.sendCancel(episodeSenderSession, cancel)
    }

    fun attachEpisodePort(port: TvLinkReceiverSessionPort) {
        episodePort = port
        port.setEpisodeNavHook(this)
    }

    private fun canSample(): Boolean =
        attachedSource != null && controllerSource != null && broadcaster.hasTargets()

    private fun refreshEpisodeTracker(
        source: com.lagradost.cloudstream3.tvlink.PlayerRemotePort? = attachedSource,
        sourceAttached: Boolean = false,
    ) {
        val src = source ?: return
        val info = src.remoteEpisodeInfo()
        episodeTracker.onPlayerInfo(
            info = if (sourceAttached) info.copy(sourceAttached = true) else info,
            positionMs = src.remotePositionMs(),
            durationMs = src.remoteDurationMs(),
            playing = src.remoteIsPlaying(),
        )
    }

    private fun shouldTick(): Boolean = canSample() || episodeTracker.needsTick()

    private fun scheduleSampling() {
        if (closed || samplingScheduled || !shouldTick()) return
        samplingScheduled = true
        samplingAlarm = scheduler.scheduleAt(clock.nowNanos() + 1_000_000_000L) {
            synchronized(lock) {
                samplingScheduled = false
                if (!closed && shouldTick()) {
                    refreshEpisodeTracker()
                    if (canSample()) controller.sample()?.let(broadcaster::publish)
                    scheduleSampling()
                }
            }
        }
    }

    private fun stopSampling() {
        samplingScheduled = false
        samplingAlarm?.cancel()
        samplingAlarm = null
        afterActionAlarm?.cancel()
        afterActionAlarm = null
    }

    private fun publishAfterAction() {
        if (!canSample()) {
            scheduleSampling()
            return
        }
        refreshEpisodeTracker()
        controller.forceSnapshot()?.let(broadcaster::publish)
        afterActionAlarm?.cancel()
        afterActionAlarm = scheduler.scheduleAt(clock.nowNanos() + 100_000_000L) {
            synchronized(lock) {
                if (!closed && canSample()) {
                    refreshEpisodeTracker()
                    controller.sample()?.let(broadcaster::publish)
                }
            }
        }
    }

    fun currentAttachedSource(): com.lagradost.cloudstream3.tvlink.PlayerRemotePort? =
        synchronized(lock) { attachedSource }

    /** Mirrors production detachPlayer(fragment): stale/old source after new attach is a no-op. */
    fun detachPlayerSource(source: com.lagradost.cloudstream3.tvlink.PlayerRemotePort) {
        synchronized(lock) {
            if (attachedSource !== source) return
            attachedSource = null
            currentGenerator?.let { TvEpisodeNavGate.unregister(it) }
            currentGenerator = null
            episodeTracker.onPlayerClosed()
            stopSampling()
            volumeSource = null
            val stale = controllerSource
            controllerSource = null
            currentPlayer?.stop()
            currentPlayer = null
            if (stale != null) {
                if (broadcaster.hasTargets()) {
                    controller.detach(stale)?.let(broadcaster::publish)
                } else controller.clearSource()
            }
        }
    }

    /** The real GeneratorPlayer.nextMeta the TV resume save would see (private getter, read reflectively). */
    fun currentNextMeta(): Any? = synchronized(lock) {
        val gen = currentGenerator ?: return@synchronized null
        val getter = GeneratorPlayer::class.java.getDeclaredMethod("getNextMeta").apply { isAccessible = true }
        getter.invoke(gen)
    }

    fun attachPlayer(episode: ResultEpisode, links: List<VideoLink>, nextSibling: ResultEpisode? = null): SimTvPlayer = synchronized(lock) {
        val previousPlayer = currentPlayer
        val player = SimTvPlayer(clock, defaultDurationMs)
        val generator = buildGeneratorPlayer(episode, links, player, phoneSent = true, nextSibling = nextSibling)
        val port = generator.remotePort
        val source = SimVolumeSource(port, this)
        currentGenerator?.let { TvEpisodeNavGate.unregister(it) }
        currentGenerator = generator
        TvEpisodeNavGate.register(generator, episodeTracker) { synchronized(lock) { scheduleSampling() } }
        attachedSource = port
        controllerSource = null
        volumeSource = source
        if (previousPlayer !== player) previousPlayer?.stop()
        currentPlayer = player
        currentEpisode = episode
        currentLinks = links
        player.startAt(0L)
        refreshEpisodeTracker(port, sourceAttached = true)
        if (broadcaster.hasTargets()) {
            controllerSource = source
            controller.attach(source, tvName).let(broadcaster::publish)
            scheduleSampling()
        }
        player
    }

    /** Native TV-extension playback player for tests; not a RemoteLinkGenerator. */
    fun attachNativePlayer(episode: ResultEpisode, episodes: List<ResultEpisode>, index: Int): SimTvPlayer = synchronized(lock) {
        val player = SimTvPlayer(clock, defaultDurationMs)
        val generator = buildGeneratorPlayer(episode, emptyList(), player, phoneSent = false, allEpisodes = episodes, index = index)
        val source = generator.remotePort
        currentGenerator?.let { TvEpisodeNavGate.unregister(it) }
        currentGenerator = generator
        TvEpisodeNavGate.register(generator, episodeTracker) { synchronized(lock) { scheduleSampling() } }
        attachedSource = source
        controllerSource = null
        volumeSource = null
        currentPlayer = player
        currentEpisode = episode
        currentLinks = emptyList()
        player.startAt(0L)
        refreshEpisodeTracker(source, sourceAttached = true)
        if (broadcaster.hasTargets()) {
            controllerSource = source
            controller.attach(source, tvName).let(broadcaster::publish)
            scheduleSampling()
        }
        player
    }

    private fun buildGeneratorPlayer(
        episode: ResultEpisode,
        links: List<VideoLink>,
        fake: SimTvPlayer,
        phoneSent: Boolean,
        allEpisodes: List<ResultEpisode> = listOf(episode),
        index: Int = 0,
        nextSibling: ResultEpisode? = null,
    ): GeneratorPlayer {
        val generator = GeneratorPlayer()
        generator.player = fake
        val vm = PlayerGeneratorViewModel()
        val state = VideoState(
            subtitles = persistentSetOf(),
            links = persistentSetOf(*links.toTypedArray()),
            loading = com.lagradost.cloudstream3.mvvm.Resource.Loading(),
            generatorState = GeneratorState(
                meta = episode,
                nextMeta = allEpisodes.getOrNull(index + 1),
                allMeta = allEpisodes,
                response = null,
                index = index,
                id = episode.id,
            ),
            instance = 1,
        )
        setField(PlayerGeneratorViewModel::class.java, vm, "state", state)
        val vmGenerator: VideoGenerator<ResultEpisode> = if (phoneSent) {
            RemoteLinkGenerator(
                episodes = listOf(episode),
                links = links.mapNotNull { it.first },
                nextSiblingMeta = nextSibling,
            )
        } else {
            object : VideoGenerator<ResultEpisode>(allEpisodes) {
                override val hasCache: Boolean = false
                override val canSkipLoading: Boolean = false
                override fun getId(index: Int): Int? = videos.getOrNull(index)?.id
                override suspend fun generateLinks(
                    clearCache: Boolean,
                    sourceTypes: Set<com.lagradost.cloudstream3.utils.ExtractorLinkType>,
                    callback: (Pair<com.lagradost.cloudstream3.utils.ExtractorLink?, com.lagradost.cloudstream3.ui.player.ExtractorUri?>) -> Unit,
                    subtitleCallback: (SubtitleData) -> Unit,
                    offset: Int,
                    isCasting: Boolean,
                ): Boolean = true
            }
        }
        setField(PlayerGeneratorViewModel::class.java, vm, "generator", vmGenerator)
        setField(GeneratorPlayer::class.java, generator, "viewModel", vm)
        setField(GeneratorPlayer::class.java, generator, "currentSelectedLink", links.firstOrNull())
        return generator
    }

    private fun setField(type: Class<*>, target: Any, name: String, value: Any?) {
        var cursor: Class<*>? = type
        while (cursor != null) {
            try {
                val field = cursor.getDeclaredField(name)
                field.isAccessible = true
                field.set(target, value)
                return
            } catch (_: NoSuchFieldException) {
                cursor = cursor.superclass
            }
        }
        throw AssertionError("missing field $name on ${type.name}")
    }

    /** TV-reported player close (what the TV sends when the player screen ends). */
    fun closePlayer() {
        synchronized(lock) {
            if (closed) return
            val stale = controllerSource
            attachedSource = null
            controllerSource = null
            volumeSource = null
            currentGenerator?.let { TvEpisodeNavGate.unregister(it) }
            currentGenerator = null
            episodeTracker.onPlayerClosed(force = true)
            currentPlayer?.stop()
            val snapshot = (if (stale != null) controller.detach(stale) else null) ?: controller.idleSnapshot()
            broadcaster.publish(snapshot)
        }
    }

    fun onSessionOpened(session: ReceiverSessionTransport) {
        broadcaster.register(session) { snapshot -> session.sendPlayerSnapshot(snapshot) }
        synchronized(lock) {
            if (closed) return
            if (episodeTracker.senderPeerId() == session.authenticatedPeerId) {
                episodeSenderSession = session
            }
            val source = attachedSource
            refreshEpisodeTracker(source)
            val snapshot = when {
                source == null -> {
                    val stale = controllerSource
                    if (stale != null) {
                        controllerSource = null
                        controller.detach(stale) ?: controller.idleSnapshot()
                    } else controller.idleSnapshot()
                }
                controllerSource == null -> {
                    val attachSource: com.lagradost.cloudstream3.tvlink.player.PlayerRemoteSource =
                        volumeSource ?: source
                    controllerSource = attachSource
                    controller.attach(attachSource, tvName)
                }
                else -> controller.forceSnapshot() ?: controller.idleSnapshot()
            }
            broadcaster.publish(snapshot)
            scheduleSampling()
        }
    }

    fun onSessionClosed(session: ReceiverSessionTransport) {
        broadcaster.unregister(session)
        synchronized(lock) {
            if (!shouldTick()) stopSampling() else scheduleSampling()
        }
    }

    fun onCommand(session: ReceiverSessionTransport, command: PlayerCommand) {
        synchronized(lock) {
            if (closed) return
            controller.refreshGeneration()?.let(broadcaster::publish)
            val executed = controller.executeCommand(command) {
                session.isLive() && session.authorizeControl()
            }
            if (executed) publishAfterAction()
        }
    }

    fun onOptionCommand(session: ReceiverSessionTransport, command: PlayerOptionCommand) {
        synchronized(lock) {
            if (closed) return
            controller.refreshGeneration()?.let(broadcaster::publish)
            val executed = controller.executeOptionCommand(command) {
                session.isLive() && session.authorizeControl()
            }
            if (executed) publishAfterAction()
        }
    }

    fun onVolumeCommand(session: ReceiverSessionTransport, command: PlayerVolumeCommand) {
        synchronized(lock) {
            if (closed) return
            controller.refreshGeneration()?.let(broadcaster::publish)
            val executed = controller.executeVolumeCommand(command) {
                session.isLive() && session.authorizeControl()
            }
            if (executed) publishAfterAction()
            else if (canSample()) controller.forceSnapshot()?.let(broadcaster::publish)
        }
    }

    fun onEpisodeCommand(session: ReceiverSessionTransport, command: PlayerEpisodeCommand) {
        runOnMain {
            synchronized(lock) {
                if (closed) return@synchronized
                controller.refreshGeneration()?.let(broadcaster::publish)
                val executed = controller.executeEpisodeCommand(
                    command = command,
                    authorized = { session.isLive() && session.authorizeControl() },
                    action = {
                        episodeTracker.onCommand(command.action)
                        true
                    },
                )
                if (executed) {
                    refreshEpisodeTracker()
                    publishAfterAction()
                }
            }
        }
    }

    private fun publishEpisodeStateLocked() {
        refreshEpisodeTracker()
        if (canSample()) controller.forceSnapshot()?.let(broadcaster::publish)
        scheduleSampling()
    }

    override fun onEpisodeHandoffLaunched(session: ReceiverSessionTransport, handoff: Handoff) {
        synchronized(lock) {
            episodeSenderSession = session
            episodeTracker.onHandoffLaunched(session.authenticatedPeerId, handoff)
            val src = attachedSource
            if (src != null && src.remoteEpisodeInfo().isPhoneSent) {
                publishEpisodeStateLocked()
            } else {
                scheduleSampling()
            }
        }
    }

    override fun onEpisodePrefetchedHandoff(session: ReceiverSessionTransport, handoff: Handoff): Boolean {
        synchronized(lock) {
            val staged = episodeTracker.onHandoffReceipt(session.authenticatedPeerId, handoff)
            if (staged) publishEpisodeStateLocked()
            return staged
        }
    }

    override fun onEpisodeContinueWatchingResult(session: ReceiverSessionTransport, result: ContinueWatchingResult) {
        synchronized(lock) {
            episodeTracker.onContinueWatchingResult(session.authenticatedPeerId, result)
            publishEpisodeStateLocked()
        }
    }

    override fun onEpisodeProfileChanged(session: ReceiverSessionTransport, profile: ProfileSnapshot?) {
        synchronized(lock) {
            episodeTracker.onProfileChanged()
            publishEpisodeStateLocked()
        }
    }

    /** Fires the real upstream ended seam: GeneratorPlayer.nextEpisode() through H4 gate. */
    fun signalEnded() {
        synchronized(lock) {
            currentGenerator?.remoteSignalPlaybackEnded()
            refreshEpisodeTracker()
            publishAfterAction()
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            stopSampling()
            currentGenerator?.let { TvEpisodeNavGate.unregister(it) }
            currentGenerator = null
            episodeTracker.onPlayerClosed()
            attachedSource?.let { attachedSource = null; controllerSource = null; volumeSource = null }
            broadcaster.close()
            scheduler.close()
        }
    }
}

/** Fake upstream DataStore for progress sync; any touch from the designated main thread throws. */
internal class SimProgressStore(
    override val isTv: Boolean,
    private val guard: () -> Unit,
) : com.lagradost.cloudstream3.tvlink.progress.ProgressUpstreamPort {
    val headers = ConcurrentHashMap<Int, com.lagradost.cloudstream3.tvlink.progress.ProgressStoredHeader>()
    val resumes = ConcurrentHashMap<Int, com.lagradost.cloudstream3.tvlink.progress.ProgressStoredResume>()
    val positions = ConcurrentHashMap<Int, com.lagradost.cloudstream3.tvlink.progress.ProgressStoredPosition>()
    @Volatile var profile: String = "main"
    override fun currentProfileKey(): String { guard(); return profile }
    override fun hasExtension(apiName: String): Boolean { guard(); return true }
    override fun readHeader(parentId: Int): com.lagradost.cloudstream3.tvlink.progress.ProgressStoredHeader? { guard(); return headers[parentId] }
    override fun readHeaderBackup(parentId: Int): com.lagradost.cloudstream3.tvlink.progress.ProgressStoredHeader? { guard(); return null }
    override fun writeHeader(parentId: Int, header: com.lagradost.cloudstream3.tvlink.progress.ProgressStoredHeader) { guard(); headers[parentId] = header }
    override fun readResumeIds(): List<Int> { guard(); return resumes.keys.toList() }
    override fun readResume(parentId: Int): com.lagradost.cloudstream3.tvlink.progress.ProgressStoredResume? { guard(); return resumes[parentId] }
    override fun writeResume(resume: com.lagradost.cloudstream3.tvlink.progress.ProgressStoredResume) { guard(); resumes[resume.parentId] = resume }
    override fun removeResume(parentId: Int) { guard(); resumes.remove(parentId) }
    override fun readPosition(episodeId: Int): com.lagradost.cloudstream3.tvlink.progress.ProgressStoredPosition? { guard(); return positions[episodeId] }
    override fun writePosition(episodeId: Int, positionMs: Long, durationMs: Long) {
        guard(); positions[episodeId] = com.lagradost.cloudstream3.tvlink.progress.ProgressStoredPosition(positionMs, durationMs)
    }
    override fun dubKey(parentId: Int): String? { guard(); return null }
}

/** Fake focused text field on the TV. */
internal class SimEdit(
    override var password: Boolean = false,
    override var action: String = "search",
    override var hint: String? = "Search",
    override var text: String = "",
) : TvEditField {
    override val identity: Any get() = this
    override val multiline: Boolean = false
    val applied = CopyOnWriteArrayList<String>()
    val submits = AtomicLong(0L)
    val keyboardHides = AtomicLong(0L)
    override fun replaceText(text: String) { this.text = text; applied += text }
    override fun submit() { submits.incrementAndGet() }
    override fun hideKeyboard() { keyboardHides.incrementAndGet() }
}

/** The TV app as seen by the remote: records keys, exposes a settable text field. */
internal class SimRemoteEnv : TvRemoteEnv {
    @Volatile var isFront = true
    @Volatile var hasVolume = true
    @Volatile var edit: SimEdit? = null
    val keys = CopyOnWriteArrayList<com.lagradost.cloudstream3.lanlink.remote.RemoteKeySpec>()
    override fun front() = isFront
    override fun volumeSupported() = hasVolume
    override fun focusedEdit(): TvEditField? = edit
    override fun dispatch(spec: com.lagradost.cloudstream3.lanlink.remote.RemoteKeySpec): Boolean {
        if (!isFront) return false
        keys += spec
        return true
    }
    /** Production runs this on the TV UI thread; the sim routes it to the designated main thread. */
    @Volatile var poster: ((() -> Unit) -> Unit)? = null
    override fun post(action: () -> Unit) { poster?.invoke(action) ?: action() }
}

internal fun SimulationClock.remoteTimers(): com.lagradost.cloudstream3.lanlink.remote.RemoteTimers =
    object : com.lagradost.cloudstream3.lanlink.remote.RemoteTimers {
        override fun nowMs() = this@remoteTimers.nowMs
        override fun schedule(delayMs: Long, action: () -> Unit): com.lagradost.cloudstream3.lanlink.remote.RemoteTimerHandle {
            val task = this@remoteTimers.schedule(this@remoteTimers.nowNanos() + delayMs * 1_000_000L, action)
            return com.lagradost.cloudstream3.lanlink.remote.RemoteTimerHandle { task.cancel() }
        }
    }

internal class SimTvLaunchHost(
    private val onLaunch: (RemoteLinkGenerator) -> Unit,
) : TvLaunchHostPort {
    val navigations = AtomicLong(0L)
    private val host = Any()
    private val auth = Any()
    private val snapshot = TvLaunchHostSnapshot(
        kind = TvLaunchHostKind.MAIN,
        instance = host,
        profile = ProfileSnapshot(4, "Living Room Profile"),
        authorization = auth,
        caller = TvLaunchCaller("", hasPlayGrant = true),
    )

    override suspend fun captureSnapshot(authenticatedPeerId: String): TvLaunchHostSnapshot =
        snapshot.copy(caller = TvLaunchCaller(authenticatedPeerId, hasPlayGrant = true))

    override suspend fun transitionSettingsToMain(
        settingsSnapshot: TvLaunchHostSnapshot,
        authenticatedPeerId: String,
    ): TvLaunchHostSnapshot = captureSnapshot(authenticatedPeerId)

    override fun navigateToPlayer(
        mainSnapshot: TvLaunchHostSnapshot,
        generator: RemoteLinkGenerator,
        session: TvLaunchSession,
        onAccepted: () -> Unit,
    ): Boolean = session.withLive {
        navigations.incrementAndGet()
        onAccepted()
        onLaunch(generator)
        true
    } ?: false
}

/**
 * End-to-end fixture over the real phone runtime/handoff/player-controller and real receiver
 * runtime/session-port/launcher with loopback sockets, virtual keepalive/player time and a fake
 * TV player at the IPlayer seam. New batch-1 scenarios add tests against this fixture.
 */
internal class TvLinkSimulationFixture(
    root: File,
    private val tvPlayerDurationMs: Long = 4L * 60L * 60L * 1000L,
    private val phoneDeviceName: String = "Pixel 9",
    private val tvDeviceName: String = "Living Room TV",
    private val keepAliveEnabled: Boolean = true,
) : AutoCloseable {
    var autoplayNextEnabled: Boolean = true
    /** TV fragment/player swap order exercised by the fixture; tests run both orders. */
    var tvSwapOrder: TvPlayerSwapOrder = TvPlayerSwapOrder.DETACH_THEN_ATTACH
    val clock = SimulationClock()
    private val phoneDir = File(root, "phone-state").apply { mkdirs() }
    private val tvDir = File(root, "tv-state").apply { mkdirs() }
    private val phoneBindingDir = File(root, "phone-bindings")
    private val tvBindingDir = File(root, "tv-bindings")

    val phoneStateStore = TvLinkStateStore(phoneDir)
    val tvStateStore = TvLinkStateStore(tvDir)
    val phoneObserved = observeTvLinkState(phoneStateStore)
    val tvObserved = observeTvLinkState(tvStateStore)
    val phoneDeviceId: String = hex(phoneStateStore.localKeyId())
    val tvDeviceId: String = hex(tvStateStore.localKeyId())
    private val loopback: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val phoneNoise = object : TvLinkReceiverNoise {
        override fun createHandshake(
            protocolName: String,
            role: NoiseRole,
            prologue: ByteArray,
            preSharedKeys: List<ByteArray>,
        ): NoiseHandshake = requireNotNull(
            phoneStateStore.createReceiverHandshake(protocolName, role, prologue, preSharedKeys),
        )
    }
    private val phoneKeepAliveSchedulers = CopyOnWriteArrayList<SimulationScheduler>()
    private val tvNoise = object : TvLinkReceiverNoise {
        override fun createHandshake(
            protocolName: String,
            role: NoiseRole,
            prologue: ByteArray,
            preSharedKeys: List<ByteArray>,
        ): NoiseHandshake = requireNotNull(
            tvStateStore.createReceiverHandshake(protocolName, role, prologue, preSharedKeys),
        )
    }

    val phoneCache = SimHeaderCache()
    val tvCache = SimHeaderCache()
    val phoneResumeStore = SimPhoneResumeStore()
    val tvResumeStore = SimTvResumeStore()
    val logMessages = CopyOnWriteArrayList<String>()
    private val previousLogSink = TvLinkLog.sink

    init {
        TvLinkLog.sink = { message -> logMessages += message }
        TvLinkSocketWriteGuard.beforeSocketWrite = {
            if (Thread.currentThread() === designatedMainThread) {
                throw RuntimeException("NetworkOnMainThreadException")
            }
        }
    }

    private val designatedMainThread: Thread = Thread.currentThread()
    private val mainQueue = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
    private val previousSocketGuard: (() -> Unit)? = TvLinkSocketWriteGuard.beforeSocketWrite
    private val bindExecutor: ExecutorService = Executors.newFixedThreadPool(2)
    private val tvLaunchHost = SimTvLaunchHost { generator -> onTvNavigate(generator) }
    var continueWatchingHook: ContinueWatchingTvHook? = null
    var cwHasExtension: (String) -> Boolean = { false }
    var cwLoadResponse: suspend (String, String) -> LoadResponse? = { _, _ -> null }
    var cwResolvePlayback: suspend (LoadResponse, ResultEpisode) -> CwResolvedPlayback? = { _, _ -> null }

    private var phoneBindingStore: ProfileBindingStore = ProfileBindingStore(phoneBindingDir)
    private var tvBindingStore: ProfileBindingStore = ProfileBindingStore(tvBindingDir)
    @Volatile private var phoneHostEligible: Boolean = false
    private var phoneScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var phoneStateSink = kotlinx.coroutines.flow.MutableStateFlow(TvLinkPhoneState())
    private var phonePlayerSink = kotlinx.coroutines.flow.MutableStateFlow(PlayerRemoteView())
    private var receiverPort: TvLinkReceiverSessionPort? = null
    val remoteEnv = SimRemoteEnv()
    private var tvRemote: TvRemoteCore<ReceiverSessionTransport>? = null
    lateinit var phoneRemote: com.lagradost.cloudstream3.tvlink.remote.PhoneRemoteController
        private set
    /** Set before [start] to run the real progress-sync managers over the real session wiring. */
    var withProgress = false
    /** Real-wiring rule: sync runs only while an approved binding names the current profile (phone "2", TV "4"). */
    var bindingGatedProgress = false
    private fun progressAuthorized(store: () -> ProfileBindingStore, isTv: Boolean): (String, String) -> Boolean = { peer, profile ->
        !bindingGatedProgress || store().bindingFor(peer)?.let {
            profile == (if (isTv) it.tvAccountKeyIndex else it.phoneAccountKeyIndex).toString()
        } == true
    }
    fun revokeBindings() {
        val tvSeenPhone = tvStateStore.peers().firstOrNull()?.deviceId
        phoneBindingStore.revokeBinding(tvDeviceId)
        if (tvSeenPhone != null) tvBindingStore.revokeBinding(tvSeenPhone)
    }
    fun declinedApproval(): Boolean {
        val d = com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision("r", false, ProfileBindingStore.newBindingId())
        return phoneBindingStore.recordApprovedBinding(tvDeviceId, "r", d.bindingId!!, ProfileSnapshot(2, "Phone Profile"), ProfileSnapshot(4, "Living Room Profile"), d, d)
    }
    val phoneProgressStore = SimProgressStore(isTv = false) { guardNotMain("progress store (phone)") }
    val tvProgressStore = SimProgressStore(isTv = true) { guardNotMain("progress store (tv)") }
    var phoneProgress: com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressSyncManager? = null
        private set
    /** Phone-side progress session opens/closes by token (close-exactly-once check). */
    /** TV-side hook order as delivered by the real consent host (open/payload/close with token). */
    val tvProgressEvents = java.util.Collections.synchronizedList(ArrayList<String>())
    val phoneProgressOpened = java.util.Collections.synchronizedList(ArrayList<String>())
    val phoneProgressClosed = java.util.Collections.synchronizedList(ArrayList<String>())
    private fun countingHook(real: com.lagradost.cloudstream3.tvlink.progress.ProgressSyncPhoneHook) =
        object : com.lagradost.cloudstream3.tvlink.progress.ProgressSyncPhoneHook {
            override fun onProgressSessionOpened(peerId: String, token: String, generation: Long) {
                phoneProgressOpened += token; real.onProgressSessionOpened(peerId, token, generation)
            }
            override fun onProgressSessionClosed(peerId: String, token: String, generation: Long) {
                phoneProgressClosed += token; real.onProgressSessionClosed(peerId, token, generation)
            }
            override fun onProgressPayload(peerId: String, token: String, generation: Long, payload: Any): Boolean =
                real.onProgressPayload(peerId, token, generation, payload)
        }
    var tvProgress: com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressSyncManager? = null
        private set
    private fun guardNotMain(what: String) {
        if (Thread.currentThread() === designatedMainThread) throw IllegalStateException("$what touched on the main thread")
    }
    @Volatile internal var tvSession: ReceiverSessionTransport? = null
        private set
    private var receiverAuth: ReceiverLiveAuthorization? = null
    private var tvRuntime: TvLinkReceiverRuntime? = null
    private var tvBridge: SimTvPlayerBridge? = null
    private var tvKeepAliveScheduler: SimulationScheduler? = null
    private var tvPortNumber: Int = 0
    private var started = false
    private var downTargetToken: String? = null

    lateinit var phoneRuntime: TvLinkPhoneRuntime
        private set
    lateinit var phoneWiring: ProductionPhoneHandoffWiring
        private set
    lateinit var phoneController: TvLinkPlayerController
        private set

    val phoneView: PlayerRemoteView get() = phoneController.state.value
    val phonePlayerState: kotlinx.coroutines.flow.StateFlow<PlayerRemoteView> get() = phoneController.state
    val tvPlayer: SimTvPlayer? get() = tvBridge?.currentPlayer
    fun tvNextMeta(): Any? = tvBridge?.currentNextMeta()
    val episodeUi: EpisodeNavUi get() = tvBridge?.episodeUi ?: EpisodeNavUi()
    val episodeStaged: Boolean get() = tvBridge?.episodeStaged == true
    val tvPlatformPort: TvLinkReceiverSessionPort get() = requireNotNull(receiverPort)
    val tvLaunchNavigations: Long get() = tvLaunchHost.navigations.get()
    val phoneTarget: TvLinkPhoneTarget? get() = phoneRuntime.targets.value.firstOrNull()
    val phoneKeepAliveFired: Long get() = phoneKeepAliveSchedulers.sumOf { it.firedCount }
    val tvKeepAliveFired: Long get() = tvKeepAliveScheduler?.firedCount ?: 0L

    fun seedHeader(
        headerId: Int,
        apiName: String = "PlaceholderProvider",
        url: String = "https://media.example/watch?id=opaque%2Fid",
        name: String = "Placeholder Show",
        poster: String? = "https://media.example/poster.jpg",
        type: WireMediaType = WireMediaType.TvSeries,
    ) {
        val header = WireHeader(
            apiName = apiName,
            url = url,
            type = type,
            name = name,
            poster = poster,
            id = headerId,
        )
        phoneCache.entries[header.id.toString()] = HeaderCacheWriter.toDownloadHeaderCached(header, 1L)
    }

    suspend fun start() {
        if (started) return
        startTvProcess()
        startPhoneProcess()
        val offer = requireNotNull(requireNotNull(tvRuntime).also { it.setPairingScreenVisible(true) }.issuePairingOffer())
        val invite = SimPairingInvite(
            host = "127.0.0.1",
            port = tvPortNumber,
            keyId = tvStateStore.localKeyId(),
            secret = offer.token,
            expiresAtMillis = offer.expiresAtMillis,
            name = tvDeviceName,
        )
        val pairedId = try {
            phoneRuntime.pair(invite)
        } finally {
            invite.close()
        }
        require(pairedId == tvDeviceId) {
            "fixture pairing failed pairedId=$pairedId logs=$logMessages"
        }
        waitUntil(5_000L) {
            phoneRuntime.targets.value.isNotEmpty() &&
                phoneWiring.backend.isSendable(tvDeviceId)
        }
        started = true
    }

    private fun startTvProcess() {
        tvBindingStore = ProfileBindingStore(tvBindingDir).also { it.onChanged = { tvProgress?.onAuthorizationChanged() } }
        val auth = receiverLiveAuthorization().also { it.authorizeMain() }
        receiverAuth = auth
        val bridge = SimTvPlayerBridge(clock, tvDeviceName, tvPlayerDurationMs, { autoplayNextEnabled }) {
            runOnDesignatedMain(it)
        }
        tvBridge = bridge
        // Like production: UI-thread work on the designated main thread, status writes on a worker lane
        // (the socket guard fails any write attempted on the designated main thread).
        remoteEnv.poster = { runOnDesignatedMain(it) }
        val statusLane = com.lagradost.cloudstream3.tvlink.remote.LatestWinsSender<com.lagradost.cloudstream3.lanlink.wire.RemoteStatus>()
        val remote = TvRemoteCore<ReceiverSessionTransport>(
            remoteEnv, clock.remoteTimers(),
            { session -> { status -> statusLane.offer(session, status) { session.sendRemoteStatus(it) } } },
        )
        tvRemote = remote
        val port = createProductionReceiverSessionPort(
            bindingStore = tvBindingStore,
            launcher = com.lagradost.cloudstream3.tvlink.handoff.TvLauncher(
                hostPort = tvLaunchHost,
                bindingLookup = { peerId -> tvBindingStore.bindingFor(peerId) },
                headerCacheWriter = HeaderCacheWriter(
                    cachePort = tvCache,
                    ioDispatcher = Dispatchers.IO,
                    nowMillis = { 1L },
                ),
                mainDispatcher = Dispatchers.Unconfined,
            ),
            contextProvider = { session ->
                ProfileBindingSessionContext(
                    authenticatedPeerId = session.authenticatedPeerId,
                    localDeviceId = tvDeviceId,
                    sessionToken = session.sessionToken,
                    sessionGeneration = session.sessionGeneration,
                    pinned = true,
                    authenticated = session.isLive(),
                    playGranted = session.authorizePlay(),
                    eligibleLocalHost = true,
                    localAuthorized = true,
                    localProfile = ProfileSnapshot(4, "Living Room Profile"),
                    localDeviceName = tvDeviceName,
                )
            },
            onConsentState = { _, _ -> },
            resumePositionWriter = TvResumePositionWriter(tvResumeStore, Dispatchers.IO),
            onPlayerSessionOpened = { session ->
                tvSession = session
                bridge.onSessionOpened(session)
                remote.onSessionOpened(session)
            },
            onPlayerSessionClosed = { session ->
                if (tvSession === session) tvSession = null
                bridge.onSessionClosed(session)
                remote.onSessionClosed(session)
            },
            onRemotePayload = { session, payload -> remote.onPayload(session, payload) },
            onPlayerCommand = { session, command -> bridge.onCommand(session, command) },
            onPlayerOptionCommand = { session, command -> bridge.onOptionCommand(session, command) },
            onPlayerVolumeCommand = { session, command -> bridge.onVolumeCommand(session, command) },
            onPlayerEpisodeCommand = { session, command -> bridge.onEpisodeCommand(session, command) },
            continueWatchingHook = continueWatchingHook,
        )
        bridge.attachEpisodePort(port)
        receiverPort = port
        if (withProgress) {
            val manager = com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressSyncManager(
                port = tvProgressStore,
                persistence = com.lagradost.cloudstream3.tvlink.progress.InMemoryProgressPersistence(),
                transport = object : com.lagradost.cloudstream3.tvlink.progress.ProgressSyncTransport {
                    override fun sendClock(peerId: String, token: String, generation: Long, clock: com.lagradost.cloudstream3.lanlink.wire.ProgressClock): Boolean {
                        guardNotMain("progress socket send (tv)"); return port.sendProgressPayload(peerId, token, generation, clock)
                    }
                    override fun sendSummaryPage(peerId: String, token: String, generation: Long, page: com.lagradost.cloudstream3.lanlink.wire.ProgressSummaryPage): Boolean {
                        guardNotMain("progress socket send (tv)"); return port.sendProgressPayload(peerId, token, generation, page)
                    }
                    override fun sendRequestPage(peerId: String, token: String, generation: Long, page: com.lagradost.cloudstream3.lanlink.wire.ProgressRequestPage): Boolean {
                        guardNotMain("progress socket send (tv)"); return port.sendProgressPayload(peerId, token, generation, page)
                    }
                    override fun sendEntryPage(peerId: String, token: String, generation: Long, page: com.lagradost.cloudstream3.lanlink.wire.ProgressEntryPage): Boolean {
                        guardNotMain("progress socket send (tv)"); return port.sendProgressPayload(peerId, token, generation, page)
                    }
                },
                authorizePeer = progressAuthorized({ tvBindingStore }, isTv = true),
                debounceMs = 50L,
                retryMs = 300L,
            )
            port.setProgressSyncHook(object : com.lagradost.cloudstream3.tvlink.progress.ProgressSyncTvHook {
                override fun onProgressSessionOpened(peerId: String, token: String, generation: Long) {
                    tvProgressEvents += "open:$token"; manager.onProgressSessionOpened(peerId, token, generation)
                }
                override fun onProgressSessionClosed(peerId: String, token: String, generation: Long) {
                    tvProgressEvents += "close:$token"; manager.onProgressSessionClosed(peerId, token, generation)
                }
                override fun onProgressPayload(peerId: String, token: String, generation: Long, payload: Any): Boolean {
                    tvProgressEvents += "payload:$token"; return manager.onProgressPayload(peerId, token, generation, payload)
                }
            })
            tvProgress = manager
        }
        startTvRuntime(bindPort = tvPortNumber, reusePort = port, auth = auth)
    }

    private fun startTvRuntime(
        bindPort: Int,
        reusePort: TvLinkReceiverSessionPort,
        auth: ReceiverLiveAuthorization,
    ) {
        val priorScheduler = tvKeepAliveScheduler
        val schedulerWrapper = clock.newScheduler(offloadActions = true)
        tvKeepAliveScheduler = schedulerWrapper
        var lastFailure: Throwable? = null
        // A fixed port (restoreLink) can be held by another process for a moment: retry the bind for ~10 s.
        repeat(if (bindPort != 0) 100 else 8) {
            val listenerPort = CompletableFuture<Int>()
            val runtime = TvLinkReceiverRuntime(
                state = tvObserved,
                noise = tvNoise,
                pairingWindow = PairingWindow(),
                authorization = auth,
                stopReceiver = {},
                publishError = { listenerPort.completeExceptionally(it) },
                connectionListenerForTest = { handle ->
                    bindTvLinkReceiver(
                        chooseAddress = { loopback },
                        port = bindPort,
                        scheduler = schedulerWrapper,
                        executor = bindExecutor,
                        allowLoopbackForTest = true,
                        onConnection = handle,
                    ).also {
                        listenerPort.complete(it.localPort)
                    }
                },
                sessionPort = reusePort,
                sessionDeadlineScheduler = schedulerWrapper,
                sessionKeepAliveEnabled = keepAliveEnabled,
            )
            runtime.start()
            try {
                tvPortNumber = listenerPort.get(5, TimeUnit.SECONDS)
                tvRuntime = runtime
                priorScheduler?.close()
                return
            } catch (failure: Throwable) {
                lastFailure = failure
                runtime.stop()
                Thread.sleep(if (bindPort != 0) 100L else 50L)
            }
        }
        schedulerWrapper.close()
        throw AssertionError("TV simulation receiver could not bind port $bindPort", lastFailure)
    }

    private fun startPhoneProcess() {
        phoneBindingStore = ProfileBindingStore(phoneBindingDir).also { it.onChanged = { phoneProgress?.onAuthorizationChanged() } }
        val stateSink = kotlinx.coroutines.flow.MutableStateFlow(TvLinkPhoneState())
        val playerSink = kotlinx.coroutines.flow.MutableStateFlow(PlayerRemoteView())
        phoneStateSink = stateSink
        phonePlayerSink = playerSink
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        phoneScope = scope
        val controller = TvLinkPlayerController(
            scope = scope,
            stateSink = playerSink,
            nowMs = { clock.nowMs },
            sendCommand = { outgoing ->
                phoneRuntime.sendPlayerCommand(
                    outgoing.command,
                    outgoing.peerId,
                    outgoing.sessionToken,
                    outgoing.sessionGeneration,
                )
            },
            sendOptionCommand = { outgoing ->
                phoneRuntime.sendPlayerOptionCommand(
                    outgoing.command,
                    outgoing.peerId,
                    outgoing.sessionToken,
                    outgoing.sessionGeneration,
                )
            },
            sendVolumeCommand = { outgoing ->
                phoneRuntime.sendPlayerVolumeCommand(
                    outgoing.command,
                    outgoing.peerId,
                    outgoing.sessionToken,
                    outgoing.sessionGeneration,
                )
            },
            sendEpisodeCommand = { outgoing ->
                phoneRuntime.sendPlayerEpisodeCommand(
                    outgoing.command,
                    outgoing.peerId,
                    outgoing.sessionToken,
                    outgoing.sessionGeneration,
                )
            },
            log = { TvLinkLog.log(it) },
        )
        phoneController = controller
        var progressRuntime: TvLinkPhoneRuntime? = null
        val progressManager = if (!withProgress) null else com.lagradost.cloudstream3.tvlink.progress.TvLinkProgressSyncManager(
            port = phoneProgressStore,
            persistence = com.lagradost.cloudstream3.tvlink.progress.InMemoryProgressPersistence(),
            transport = object : com.lagradost.cloudstream3.tvlink.progress.ProgressSyncTransport {
                override fun sendClock(peerId: String, token: String, generation: Long, clock: com.lagradost.cloudstream3.lanlink.wire.ProgressClock): Boolean {
                    guardNotMain("progress socket send (phone)"); return progressRuntime?.sendProgressPayloadBlocking(peerId, token, generation, clock) ?: false
                }
                override fun sendSummaryPage(peerId: String, token: String, generation: Long, page: com.lagradost.cloudstream3.lanlink.wire.ProgressSummaryPage): Boolean {
                    guardNotMain("progress socket send (phone)"); return progressRuntime?.sendProgressPayloadBlocking(peerId, token, generation, page) ?: false
                }
                override fun sendRequestPage(peerId: String, token: String, generation: Long, page: com.lagradost.cloudstream3.lanlink.wire.ProgressRequestPage): Boolean {
                    guardNotMain("progress socket send (phone)"); return progressRuntime?.sendProgressPayloadBlocking(peerId, token, generation, page) ?: false
                }
                override fun sendEntryPage(peerId: String, token: String, generation: Long, page: com.lagradost.cloudstream3.lanlink.wire.ProgressEntryPage): Boolean {
                    guardNotMain("progress socket send (phone)"); return progressRuntime?.sendProgressPayloadBlocking(peerId, token, generation, page) ?: false
                }
            },
            authorizePeer = progressAuthorized({ phoneBindingStore }, isTv = false),
            debounceMs = 50L,
            retryMs = 300L,
        )
        phoneProgress = progressManager
        val runtime = productionTvLinkPhoneRuntime(
            state = phoneObserved,
            noise = phoneNoise,
            ioDispatcher = Dispatchers.IO,
            progressSyncHook = progressManager?.let { real -> countingHook(real) },
            discoveryHints = discoveryEndpointHints(),
            phoneStateSink = stateSink,
            initialRetryMillis = 100L,
            maxRetryMillis = 400L,
            localDeviceName = { phoneDeviceName },
            sessionSchedulerFactory = {
                clock.newScheduler(offloadActions = true).also { phoneKeepAliveSchedulers += it }
            },
            sessionKeepAliveEnabled = keepAliveEnabled,
        )
        phoneRuntime = runtime
        progressRuntime = runtime
        val wiring = createProductionPhoneHandoff(
            runtime = runtime,
            state = phoneObserved,
            bindingStore = phoneBindingStore,
            headerCache = phoneCache,
            capabilities = productionProviderCapabilityLookup(),
            scope = scope,
            contextForTarget = { target ->
                ProfileBindingSessionContext(
                    authenticatedPeerId = target.peerId,
                    localDeviceId = phoneDeviceId,
                    sessionToken = target.sessionToken,
                    sessionGeneration = target.sessionGeneration,
                    pinned = true,
                    authenticated = true,
                    playGranted = true,
                    eligibleLocalHost = phoneHostEligible,
                    localAuthorized = true,
                    localProfile = ProfileSnapshot(2, "Phone Profile"),
                    localDeviceName = phoneDeviceName,
                )
            },
            clockMillis = { System.nanoTime() / 1_000_000L },
            ioDispatcher = Dispatchers.IO,
            phoneResumePositionStore = phoneResumeStore,
            playerObserver = controller,
            cwHasExtension = { api -> cwHasExtension(api) },
            cwLoadResponse = { api, url -> cwLoadResponse(api, url) },
            cwResolvePlayback = { response, episode -> cwResolvePlayback(response, episode) },
        )
        phoneWiring = wiring
        val virtualSleep: suspend (Long) -> Unit = { ms ->
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val task = clock.schedule(clock.nowNanos() + ms * 1_000_000L) { gate.complete(Unit) }
            try { gate.await() } finally { task.cancel() }
        }
        phoneRemote = com.lagradost.cloudstream3.tvlink.remote.PhoneRemoteController(
            scope = scope,
            targets = runtime.targets,
            send = { payload, t -> runtime.sendRemote(payload, t.peerId, t.sessionToken, t.sessionGeneration) },
            nowMs = { clock.nowMs },
            sleep = virtualSleep,
        ).also { remote ->
            runtime.remoteInboundListener = { target, payload -> remote.onInbound(target, payload) }
            remote.start()
        }
        controller.start()
        com.lagradost.cloudstream3.tvlink.lockscreen.TvLinkEpisodeNavRegistry.nav = controller
        phoneHostEligible = true
        runtime.setForeground(true)
    }

    private fun onTvNavigate(generator: RemoteLinkGenerator) {
        val episode = generator.videos.firstOrNull() as? ResultEpisode
            ?: throw AssertionError("fixture TV launch missing episode")
        val linksField = RemoteLinkGenerator::class.java.getDeclaredField("orderedLinks").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        val links = linksField.get(generator) as List<VideoLink>
        val bridge = requireNotNull(tvBridge)
        val oldSource = bridge.currentAttachedSource()
        when (tvSwapOrder) {
            TvPlayerSwapOrder.DETACH_THEN_ATTACH -> {
                if (oldSource != null) bridge.detachPlayerSource(oldSource)
                bridge.attachPlayer(episode, links, generator.nextSiblingMeta)
            }
            TvPlayerSwapOrder.ATTACH_THEN_DETACH -> {
                bridge.attachPlayer(episode, links, generator.nextSiblingMeta)
                if (oldSource != null) bridge.detachPlayerSource(oldSource)
            }
        }
    }

    suspend fun sendToTv(
        episode: ResultEpisode,
        links: List<ExtractorLink>,
        subtitles: List<SubtitleData> = emptyList(),
        operationId: String,
        autoApprove: Boolean = true,
        siblings: List<ResultEpisode> = emptyList(),
    ): TvHandoffStatus {
        if (phoneCache.read(episode.parentId.toString()) == null) {
            seedHeader(
                headerId = episode.parentId,
                apiName = episode.apiName,
                name = episode.headerName,
                url = "https://media.example/watch?id=opaque%2F${episode.parentId}",
            )
        }
        val request = SendToTvRequest(episode, links, subtitles, operationId, siblings = siblings)
        phoneScope.launch { phoneWiring.backend.send(tvDeviceId, request) }
        val deadline = System.nanoTime() + 8_000_000_000L
        while (true) {
            pumpMainQueue()
            val update = phoneWiring.backend.status.value
            val status = update.status
            if (update.operationId == operationId) {
                if (status is TvHandoffStatus.Playing) return status
                if (status is TvHandoffStatus.CantPlay || status == TvHandoffStatus.Declined) {
                    throw AssertionError("fixture handoff failed: $status")
                }
            }
            if (autoApprove) {
                phoneWiring.backend.bindingConsentPrompt()?.let { prompt ->
                    phoneWiring.backend.promptOwner(prompt.requestId)?.allow()
                }
                requireNotNull(receiverPort).prompt.value?.let { tvPrompt ->
                    if (requireNotNull(receiverPort).promptRendered(tvPrompt.handle, resumed = true)) {
                        requireNotNull(receiverPort).tvOk(tvPrompt.handle)
                    }
                }
            }
            if (System.nanoTime() >= deadline) {
                throw AssertionError("fixture handoff timeout op=$operationId last=${phoneWiring.backend.status.value}")
            }
            delay(10)
        }
    }

    suspend fun sendAndAwaitPlaying(
        episode: ResultEpisode,
        links: List<ExtractorLink>,
        subtitles: List<SubtitleData> = emptyList(),
        operationId: String,
        siblings: List<ResultEpisode> = emptyList(),
    ): TvHandoffStatus {
        val status = sendToTv(episode, links, subtitles, operationId, siblings = siblings)
        awaitPhoneView(6_000L) { it.visible && it.active && it.playing && it.title != null }
        return status
    }

    suspend fun awaitPhoneView(timeoutMs: Long = 5_000L, predicate: (PlayerRemoteView) -> Boolean): PlayerRemoteView {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            pumpMainQueue()
            val value = phoneController.state.value
            if (predicate(value)) return value
            delay(10)
        }
        pumpMainQueue()
        val last = phoneController.state.value
        throw AssertionError("phone view timeout last=$last status=${phoneWiring.backend.status.value}")
    }

    fun advanceVirtualTime(millis: Long) {
        clock.advanceByMillis(millis)
    }

    /** Stops the TV listener and closes its live sockets; the media process keeps playing. */
    suspend fun takeLinkDown() {
        downTargetToken = phoneRuntime.targets.value.firstOrNull()?.sessionToken
        tvRuntime?.stop()
        tvRuntime = null
        val deadline = System.nanoTime() + 3_000_000_000L
        while (phoneRuntime.targets.value.isNotEmpty() && System.nanoTime() < deadline) {
            delay(10)
        }
    }

    /** Restores the TV listener on the same port; the foreground phone auto-reconnects. */
    suspend fun restoreLink() {
        val port = requireNotNull(receiverPort)
        val auth = requireNotNull(receiverAuth)
        // Rebinding the released port can lose a race with other processes on the host; if the phone has not
        // reconnected after a while, restart the listener once more (bounded) instead of failing the test.
        var lastFailure: AssertionError? = null
        repeat(3) {
            startTvRuntime(tvPortNumber, port, auth)
            try {
                awaitPhoneTargetChangedToken(downTargetToken, 8_000L)
                return
            } catch (failure: AssertionError) {
                lastFailure = failure
                tvRuntime?.stop()
                tvRuntime = null
            }
        }
        throw lastFailure ?: AssertionError("phone did not reconnect to TV")
    }

    private suspend fun awaitPhoneTargetChangedToken(previousToken: String?, timeoutMs: Long = 30_000L) {
        // A pure wait: the phone's retry backoff is 100-400 ms, but a loaded build host can stall it for seconds.
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            pumpMainQueue()
            val target = phoneRuntime.targets.value.firstOrNull()
            if (target != null && target.sessionToken != previousToken) return
            delay(10)
        }
        throw AssertionError("phone did not reconnect to TV")
    }

    suspend fun restartPhoneProcess() {
        val oldScope = phoneScope
        val oldRuntime = phoneRuntime
        val previous = oldRuntime.targets.value.firstOrNull()?.sessionToken
        oldScope.cancel()
        oldRuntime.close()
        val deadline = System.nanoTime() + 3_000_000_000L
        while (oldRuntime.targets.value.isNotEmpty() && System.nanoTime() < deadline) delay(10)
        startPhoneProcess()
        awaitPhoneTargetChangedToken(previous)
        waitUntil(5_000L) { phoneWiring.backend.isSendable(tvDeviceId) }
    }

    /** Stops the phone process/runtime entirely while the TV keeps its current/staged player. */
    suspend fun stopPhoneProcess() {
        val oldScope = phoneScope
        val oldRuntime = phoneRuntime
        oldScope.cancel()
        oldRuntime.close()
        val deadline = System.nanoTime() + 3_000_000_000L
        while (oldRuntime.targets.value.isNotEmpty() && System.nanoTime() < deadline) delay(10)
    }

    suspend fun restartTvProcess() {
        val oldToken = phoneRuntime.targets.value.firstOrNull()?.sessionToken
        val oldRuntime = tvRuntime
        val oldPort = receiverPort
        val oldBridge = tvBridge
        tvRuntime = null
        receiverPort = null
        tvBridge = null
        oldRuntime?.stop()
        oldPort?.close()
        oldBridge?.close()
        tvKeepAliveScheduler?.close()
        tvKeepAliveScheduler = null
        startTvProcess()
        awaitPhoneTargetChangedToken(oldToken)
        waitUntil(5_000L) { phoneWiring.backend.isSendable(tvDeviceId) }
    }

    val tvVolumeLevel: Int get() = requireNotNull(tvBridge).tvVolumeLevel
    val volumeCommandLevels: List<Int> get() = requireNotNull(tvBridge).volumeCommandLevels
    fun setPhoneVolume(level: Int) = phoneController.setVolume(level)

    fun closeTvPlayer() { tvBridge?.closePlayer() }

    fun setPhoneForeground(foreground: Boolean) {
        phoneHostEligible = foreground
        phoneRuntime.setForeground(foreground)
    }

    fun setLocalPlayerOpen(open: Boolean) {
        com.lagradost.cloudstream3.tvlink.TvLinkLocalPlayer.setForTest(open)
    }

    /** Seeds an already-approved binding matching the fixture profiles (for locked-phone tests). */
    fun seedApprovedPhoneBinding() {
        val requestId = "seed-request"
        val bindingId = ProfileBindingStore.newBindingId()
        val decision = com.lagradost.cloudstream3.lanlink.wire.ProfileBindingDecision(
            requestId = requestId,
            approved = true,
            bindingId = bindingId,
        )
        val tvSeenPhone = requireNotNull(tvStateStore.peers().firstOrNull()).deviceId
        for ((store, peer) in listOf(phoneBindingStore to tvDeviceId, tvBindingStore to tvSeenPhone)) {
            require(
                store.recordApprovedBinding(
                    authenticatedPeerId = peer,
                    requestId = requestId,
                    bindingId = bindingId,
                    phoneProfile = ProfileSnapshot(2, "Phone Profile"),
                    tvProfile = ProfileSnapshot(4, "Living Room Profile"),
                    phoneDecision = decision,
                    tvDecision = decision,
                ),
            ) { "seed binding failed" }
        }
    }

    fun sendPhoneAction(action: com.lagradost.cloudstream3.lanlink.wire.PlayerAction, arg: Long? = null) {
        phoneController.send(action, arg)
    }

    /** Called on the designated main thread to exercise fatal phone-side socket write handling. */
    internal fun sendPhoneCommandOnDesignatedMain(): Boolean {
        val target = phoneRuntime.targets.value.firstOrNull() ?: return false
        return phoneRuntime.sendPlayerCommandBlocking(
            com.lagradost.cloudstream3.lanlink.wire.PlayerCommand("hardening", "gen", com.lagradost.cloudstream3.lanlink.wire.PlayerAction.pause),
            target.peerId,
            phoneDeviceId,
            target.sessionToken,
            target.sessionGeneration,
        )
    }

    fun sendPhoneEpisode(action: com.lagradost.cloudstream3.lanlink.wire.PlayerEpisodeAction) {
        phoneController.sendEpisode(action)
    }

    fun signalTvEnded() {
        requireNotNull(tvBridge).signalEnded()
    }

    fun attachNativePlayback(episode: ResultEpisode, episodes: List<ResultEpisode>, index: Int) {
        requireNotNull(tvBridge).attachNativePlayer(episode, episodes, index)
    }

    internal fun pumpMainQueue() {
        while (true) {
            val next = mainQueue.poll() ?: return
            try { next() } catch (_: Throwable) {}
        }
    }

    private fun runOnDesignatedMain(block: () -> Unit) {
        if (Thread.currentThread() === designatedMainThread) block() else mainQueue += block
    }

    private suspend fun waitUntil(timeoutMs: Long, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            pumpMainQueue()
            if (predicate()) return
            delay(10)
        }
        pumpMainQueue()
        if (predicate()) return
        throw AssertionError("fixture condition timeout after ${timeoutMs}ms")
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    override fun close() {
        try { com.lagradost.cloudstream3.tvlink.TvLinkLocalPlayer.resetForTest() } catch (_: Throwable) {}
        try {
            if (::phoneController.isInitialized &&
                com.lagradost.cloudstream3.tvlink.lockscreen.TvLinkEpisodeNavRegistry.nav === phoneController
            ) {
                com.lagradost.cloudstream3.tvlink.lockscreen.TvLinkEpisodeNavRegistry.nav =
                    com.lagradost.cloudstream3.tvlink.lockscreen.NoEpisodeNav
            }
            com.lagradost.cloudstream3.tvlink.lockscreen.LockscreenKeep.clear()
        } catch (_: Throwable) {}
        try { phoneScope.cancel() } catch (_: Throwable) {}
        try { if (::phoneRuntime.isInitialized) phoneRuntime.close() } catch (_: Throwable) {}
        try { tvRuntime?.stop() } catch (_: Throwable) {}
        try { receiverPort?.close() } catch (_: Throwable) {}
        try { tvBridge?.close() } catch (_: Throwable) {}
        try { tvKeepAliveScheduler?.close() } catch (_: Throwable) {}
        try { receiverAuth?.fence() } catch (_: Throwable) {}
        try { bindExecutor.shutdownNow() } catch (_: Throwable) {}
        try { clock.close() } catch (_: Throwable) {}
        TvLinkLog.sink = previousLogSink
        TvLinkSocketWriteGuard.beforeSocketWrite = previousSocketGuard
    }
}
