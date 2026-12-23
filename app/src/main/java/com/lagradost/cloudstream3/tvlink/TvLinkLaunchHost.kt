package com.lagradost.cloudstream3.tvlink

import androidx.activity.ComponentActivity
import androidx.fragment.app.FragmentActivity
import androidx.navigation.NavOptions
import androidx.navigation.fragment.NavHostFragment
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.tvlink.handoff.ProfileSnapshot
import com.lagradost.cloudstream3.tvlink.handoff.RemoteLinkGenerator
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

enum class TvNavigationOutcome { ACCEPTED, NOT_RUN, UNKNOWN }

enum class TvLaunchHostKind {
    MAIN,
    SETTINGS,
    OTHER,
}

data class TvLaunchCaller(
    val peerId: String,
    val hasPlayGrant: Boolean,
) {
    override fun toString(): String =
        "TvLaunchCaller(peerIdPresent=${peerId.isNotBlank()}, hasPlayGrant=$hasPlayGrant)"
}

data class TvLaunchHostSnapshot(
    val kind: TvLaunchHostKind,
    val instance: Any,
    val profile: ProfileSnapshot?,
    val authorization: Any?,
    val caller: TvLaunchCaller?,
) {
    override fun toString(): String =
        "TvLaunchHostSnapshot(kind=$kind, hasProfile=${profile != null}, " +
            "authorized=${authorization != null}, hasCaller=${caller != null})"
}

/**
 * Opaque live receiver-session handle supplied by the authenticated dispatch/handler.
 * Implementations must consult the actual receiver connection/session identity; a closed,
 * disconnected or replaced session must report false. Never use a constant-true handle.
 */
interface TvLaunchSession {
    fun isLive(): Boolean

    /** Runs [action] only while this exact session is still live; null if closed/stale. */
    fun <T : Any> withLive(action: () -> T): T?
}

/** Testable host/lifecycle port consumed by TvLauncher and future handoff handler wiring. */
interface TvLaunchHostPort {
    suspend fun captureSnapshot(authenticatedPeerId: String): TvLaunchHostSnapshot?

    suspend fun transitionSettingsToMain(
        settingsSnapshot: TvLaunchHostSnapshot,
        authenticatedPeerId: String,
    ): TvLaunchHostSnapshot?

    fun navigateToPlayer(
        mainSnapshot: TvLaunchHostSnapshot,
        generator: RemoteLinkGenerator,
        session: TvLaunchSession,
        onAccepted: () -> Unit,
    ): Boolean

    fun navigateOutcome(mainSnapshot: TvLaunchHostSnapshot, generator: RemoteLinkGenerator,
                        session: TvLaunchSession, onAccepted: () -> Unit): TvNavigationOutcome = try {
        if (navigateToPlayer(mainSnapshot, generator, session, onAccepted)) TvNavigationOutcome.ACCEPTED
        // Legacy Boolean ports cannot prove whether navigation was already handed over.
        else TvNavigationOutcome.UNKNOWN
    } catch (e: Throwable) { TvNavigationOutcome.UNKNOWN }
}

internal data class TvLinkHostAuthSnapshot(
    val host: ReceiverHost,
    val activity: ComponentActivity,
    val authorization: Any?,
) {
    override fun toString(): String =
        "TvLinkHostAuthSnapshot(host=$host, authorized=${authorization != null})"
}

/**
 * Production host adapter over TvLink's existing lifecycle/auth state.
 * Captures the current RESUMED Main/TvLinkSettings host, active profile, live authorization
 * and pinned play caller; closes TvLinkSettings then waits for authorized Main to resume.
 */
internal class TvLinkLaunchHost(
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val awaitTimeoutMillis: Long = 5_000L,
    private val pollDelayMillis: Long = 10L,
) : TvLaunchHostPort {
    override suspend fun captureSnapshot(authenticatedPeerId: String): TvLaunchHostSnapshot? =
        withContext(mainDispatcher) {
            captureOnMain(authenticatedPeerId)
        }

    override suspend fun transitionSettingsToMain(
        settingsSnapshot: TvLaunchHostSnapshot,
        authenticatedPeerId: String,
    ): TvLaunchHostSnapshot? = withContext(mainDispatcher) {
        if (settingsSnapshot.kind != TvLaunchHostKind.SETTINGS) {
            TvLinkLog.log("tvhost step=transition reason=kind")
            return@withContext null
        }
        val settings = settingsSnapshot.instance as? TvLinkSettingsActivity
        if (settings == null) {
            TvLinkLog.log("tvhost step=transition reason=activity")
            return@withContext null
        }
        if (!settings.isFinishing) {
            try {
                settings.finish()
            } catch (_: Exception) {
                TvLinkLog.log("tvhost step=transition reason=finish_error")
                return@withContext null
            }
        }
        val deadline = System.nanoTime() + awaitTimeoutMillis * 1_000_000L
        var lastReason = "no_host"
        while (true) {
            val next = captureOnMain(authenticatedPeerId)
            when {
                next == null -> lastReason = "no_host"
                next.kind != TvLaunchHostKind.MAIN -> lastReason = "not_main"
                next.instance === settings -> lastReason = "same_settings"
                next.authorization == null -> lastReason = "auth_null"
                else -> {
                    TvLinkLog.log("tvhost step=transition reason=ok")
                    return@withContext next
                }
            }
            if (System.nanoTime() >= deadline) {
                TvLinkLog.log("tvhost step=transition reason=$lastReason")
                return@withContext null
            }
            delay(pollDelayMillis)
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    override fun navigateToPlayer(mainSnapshot: TvLaunchHostSnapshot, generator: RemoteLinkGenerator,
                                  session: TvLaunchSession, onAccepted: () -> Unit): Boolean =
        navigateOutcome(mainSnapshot, generator, session, onAccepted) == TvNavigationOutcome.ACCEPTED

    override fun navigateOutcome(
        mainSnapshot: TvLaunchHostSnapshot,
        generator: RemoteLinkGenerator,
        session: TvLaunchSession,
        onAccepted: () -> Unit,
    ): TvNavigationOutcome {
        fun reject(reason: String): TvNavigationOutcome {
            TvLinkLog.log("tvhost step=navigate reason=$reason")
            return TvNavigationOutcome.NOT_RUN
        }
        if (mainSnapshot.kind != TvLaunchHostKind.MAIN) return reject("kind")
        return session.withLive {
            val current = TvLink.currentLaunchHost() ?: return@withLive reject("no_host")
            if (current.host != ReceiverHost.MAIN) return@withLive reject("host")
            if (current.activity !== mainSnapshot.instance) return@withLive reject("activity")
            if (current.authorization == null ||
                current.authorization !== mainSnapshot.authorization
            ) {
                return@withLive reject("auth")
            }
            val caller = mainSnapshot.caller ?: return@withLive reject("caller")
            if (!caller.hasPlayGrant || !TvLink.isPinnedPlayCaller(caller.peerId)) {
                return@withLive reject("grant")
            }
            val activity = mainSnapshot.instance as? FragmentActivity
                ?: return@withLive reject("activity_type")
            val navHost = activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment)
                as? NavHostFragment ?: return@withLive reject("navhost")
            var args: android.os.Bundle? = null
            var accepted = false
            var handedToNavigation = false
            var outcome = TvNavigationOutcome.NOT_RUN
            try {
                args = GeneratorPlayer.newInstance(generator, 0)
                handedToNavigation = true
                navHost.navController.navigate(
                    R.id.global_to_navigation_player,
                    args,
                    playerNavOptions,
                )
                accepted =
                    navHost.navController.currentDestination?.id == R.id.navigation_player
                if (accepted) { outcome = TvNavigationOutcome.ACCEPTED; onAccepted() }
                else outcome = TvNavigationOutcome.UNKNOWN
            } catch (error: Exception) {
                TvLinkFailureLog.log("tv-navigate", error)
                TvLinkLog.log("tvhost step=navigate reason=error")
                outcome = if (accepted) TvNavigationOutcome.ACCEPTED else if (handedToNavigation) TvNavigationOutcome.UNKNOWN else TvNavigationOutcome.NOT_RUN
            } finally {
                // Release exactly this registration if navigation was refused or threw.
                if (outcome == TvNavigationOutcome.NOT_RUN) GeneratorPlayer.discardUnconsumed(args)
            }
            if (accepted) TvLinkLog.log("tvhost step=navigate reason=ok")
            return@withLive outcome
        } ?: reject("session")
    }

    private fun captureOnMain(authenticatedPeerId: String): TvLaunchHostSnapshot? {
        val host = TvLink.currentLaunchHost() ?: return null
        val kind = when (host.host) {
            ReceiverHost.MAIN -> TvLaunchHostKind.MAIN
            ReceiverHost.SETTINGS -> TvLaunchHostKind.SETTINGS
            else -> TvLaunchHostKind.OTHER
        }
        val profile = try {
            DataStoreHelper.getCurrentAccount()?.let { account ->
                ProfileSnapshot(
                    accountKeyIndex = account.keyIndex,
                    profileName = account.name,
                    locked = account.lockPin != null,
                )
            }
        } catch (_: Throwable) {
            null
        }
        return TvLaunchHostSnapshot(
            kind = kind,
            instance = host.activity,
            profile = profile,
            authorization = host.authorization,
            caller = TvLaunchCaller(
                peerId = authenticatedPeerId,
                hasPlayGrant = TvLink.isPinnedPlayCaller(authenticatedPeerId),
            ),
        )
    }

    private companion object {
        val playerNavOptions: NavOptions = NavOptions.Builder()
            .setPopUpTo(R.id.navigation_player, inclusive = true, saveState = false)
            .build()
    }
}
