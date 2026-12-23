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

    suspend fun navigateToPlayer(
        mainSnapshot: TvLaunchHostSnapshot,
        generator: RemoteLinkGenerator,
        session: TvLaunchSession,
        onAccepted: () -> Unit,
    ): Boolean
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
        if (settingsSnapshot.kind != TvLaunchHostKind.SETTINGS) return@withContext null
        val settings = settingsSnapshot.instance as? TvLinkSettingsActivity
            ?: return@withContext null
        if (!settings.isFinishing) {
            try {
                settings.finish()
            } catch (_: Exception) {
                return@withContext null
            }
        }
        val deadline = System.nanoTime() + awaitTimeoutMillis * 1_000_000L
        while (true) {
            val next = captureOnMain(authenticatedPeerId)
            if (next != null &&
                next.kind == TvLaunchHostKind.MAIN &&
                next.instance !== settings &&
                next.authorization != null
            ) {
                return@withContext next
            }
            if (System.nanoTime() >= deadline) return@withContext null
            delay(pollDelayMillis)
        }
        null
    }

    override suspend fun navigateToPlayer(
        mainSnapshot: TvLaunchHostSnapshot,
        generator: RemoteLinkGenerator,
        session: TvLaunchSession,
        onAccepted: () -> Unit,
    ): Boolean = withContext(mainDispatcher) {
        if (mainSnapshot.kind != TvLaunchHostKind.MAIN) return@withContext false
        session.withLive {
            val current = TvLink.currentLaunchHost() ?: return@withLive false
            if (current.host != ReceiverHost.MAIN) return@withLive false
            if (current.activity !== mainSnapshot.instance) return@withLive false
            if (current.authorization == null ||
                current.authorization !== mainSnapshot.authorization
            ) {
                return@withLive false
            }
            val caller = mainSnapshot.caller ?: return@withLive false
            if (!caller.hasPlayGrant || !TvLink.isPinnedPlayCaller(caller.peerId)) {
                return@withLive false
            }
            val activity = mainSnapshot.instance as? FragmentActivity ?: return@withLive false
            val navHost = activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment)
                as? NavHostFragment ?: return@withLive false
            var args: android.os.Bundle? = null
            var accepted = false
            try {
                args = GeneratorPlayer.newInstance(generator, 0)
                navHost.navController.navigate(
                    R.id.global_to_navigation_player,
                    args,
                    playerNavOptions,
                )
                accepted =
                    navHost.navController.currentDestination?.id == R.id.navigation_player
                if (accepted) onAccepted()
            } catch (error: Exception) {
                TvLinkFailureLog.log("tv-navigate", error)
            } finally {
                // Release exactly this registration if navigation was refused or threw.
                if (!accepted) GeneratorPlayer.discardUnconsumed(args)
            }
            accepted
        } ?: false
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
