package com.lagradost.cloudstream3.tvlink.handoff

import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.lanlink.wire.Handoff
import com.lagradost.cloudstream3.tvlink.TvLinkLog
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.PosDur
import com.lagradost.cloudstream3.utils.VIDEO_POS_DUR
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Active phone-profile saved resume position; read off-main while building a handoff. */
internal interface PhoneResumePositionStore {
    fun read(episodeId: Int): PosDur?
}

internal object UpstreamPhoneResumePositionStore : PhoneResumePositionStore {
    override fun read(episodeId: Int): PosDur? = DataStoreHelper.getViewPos(episodeId)
}

/** Explicit-profile TV resume position store; never reads or mutates the global selected account. */
internal interface TvResumePositionStore {
    fun read(accountKeyIndex: Int, episodeId: Int): PosDur?
    fun write(accountKeyIndex: Int, episodeId: Int, position: Long, duration: Long)
}

internal object UpstreamTvResumePositionStore : TvResumePositionStore {
    private fun folder(accountKeyIndex: Int): String = "$accountKeyIndex/$VIDEO_POS_DUR"

    override fun read(accountKeyIndex: Int, episodeId: Int): PosDur? =
        getKey<PosDur>(folder(accountKeyIndex), episodeId.toString())

    override fun write(accountKeyIndex: Int, episodeId: Int, position: Long, duration: Long) {
        setKey(folder(accountKeyIndex), episodeId.toString(), PosDur(position, duration))
    }
}

internal fun isPhoneResumePositionEligible(phonePosition: Long?, duration: Long): Boolean {
    if (phonePosition == null || phonePosition <= 0L || duration <= 0L) return false
    if (phonePosition >= duration) return false
    return phonePosition.toDouble() / duration.toDouble() < 0.9
}

/**
 * Before TV navigation, persists the phone position only when it is valid and farther than the
 * bound profile's saved TV position. [beforeWrite] is the actor's last lease/current-op fence.
 */
internal class TvResumePositionWriter(
    private val store: TvResumePositionStore = UpstreamTvResumePositionStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    suspend fun apply(
        handoff: Handoff,
        accountKeyIndex: Int,
        effectDispatcher: CoroutineDispatcher = ioDispatcher,
        beforeWrite: suspend () -> Unit,
    ): Boolean = withContext(effectDispatcher) {
        if (accountKeyIndex < 0) {
            TvLinkLog.log("tvresume source=none")
            return@withContext false
        }
        val episodeId = handoff.episode.id
        val saved = try {
            store.read(accountKeyIndex, episodeId)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            TvLinkLog.log("tvresume step=read reason=failed")
            TvLinkLog.log("tvresume source=none")
            return@withContext false
        }
        val tvSource = if (saved != null) "tv" else "none"
        if (!isPhoneResumePositionEligible(handoff.startPositionMs, handoff.episode.duration)) {
            TvLinkLog.log("tvresume source=$tvSource")
            return@withContext false
        }
        val phonePosition = handoff.startPositionMs ?: return@withContext false
        val duration = handoff.episode.duration
        val tvPosition = saved?.position?.takeIf { it > 0L } ?: 0L
        if (phonePosition <= tvPosition) {
            TvLinkLog.log("tvresume source=$tvSource")
            return@withContext false
        }
        beforeWrite()
        try {
            store.write(accountKeyIndex, episodeId, phonePosition, duration)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            TvLinkLog.log("tvresume step=write reason=failed")
            TvLinkLog.log("tvresume source=$tvSource")
            return@withContext false
        }
        TvLinkLog.log("tvresume source=phone")
        true
    }
}
