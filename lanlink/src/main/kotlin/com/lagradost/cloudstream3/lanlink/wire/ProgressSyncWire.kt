@file:OptIn(ExperimentalSerializationApi::class)

package com.lagradost.cloudstream3.lanlink.wire

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Values exchanged once per session to measure the peer's wall-clock offset. */
@Serializable
data class ProgressClock(val sentAtMs: Long) {
    override fun toString(): String = "ProgressClock(sentAtMs=$sentAtMs)"
}

@Serializable
data class ProgressSummaryItemWire(
    val keyHash: Long,
    val timeMs: Long,
)

@Serializable
data class ProgressSummaryPage(
    val syncId: String,
    val page: Int,
    val more: Boolean,
    val items: List<ProgressSummaryItemWire>,
) {
    override fun toString(): String =
        "ProgressSummaryPage(hasSyncId=${syncId.isNotEmpty()}, page=$page, more=$more, items=${items.size})"
}

@Serializable
data class ProgressRequestPage(
    val syncId: String,
    val page: Int,
    val more: Boolean,
    val keyHashes: List<Long>,
) {
    override fun toString(): String =
        "ProgressRequestPage(hasSyncId=${syncId.isNotEmpty()}, page=$page, more=$more, hashes=${keyHashes.size})"
}

/** Card display metadata needed for the receiver's Continue Watching entry; no raw ids/log text. */
@Serializable
data class ProgressCardMetaWire(
    val type: WireMediaType,
    val name: String,
    val poster: String? = null,
    val cacheTimeMs: Long,
) {
    override fun toString(): String =
        "ProgressCardMetaWire(type=$type, hasName=${name.isNotEmpty()}, hasPoster=${poster != null}, " +
            "cacheTimeMs=$cacheTimeMs)"
}

@Serializable
data class ProgressCardWire(
    val apiName: String,
    val url: String,
    val dubKey: String? = null,
    val parentId: Int,
    val episodeId: Int? = null,
    val episode: Int? = null,
    val season: Int? = null,
    val timeMs: Long,
    val finishedRemoved: Boolean = false,
    val meta: ProgressCardMetaWire? = null,
) {
    override fun toString(): String =
        "ProgressCardWire(hasApiName=${apiName.isNotEmpty()}, hasUrl=${url.isNotBlank()}, " +
            "hasDubKey=${dubKey != null}, parentIdPresent=true, hasEpisodeId=${episodeId != null}, " +
            "hasEpisode=${episode != null}, hasSeason=${season != null}, timeMs=$timeMs, " +
            "finishedRemoved=$finishedRemoved, hasMeta=${meta != null})"
}

@Serializable
data class ProgressPositionWire(
    val apiName: String,
    val url: String,
    val dubKey: String? = null,
    val parentId: Int? = null,
    val episodeId: Int,
    val episode: Int,
    val season: Int? = null,
    val positionMs: Long,
    val durationMs: Long,
    val timeMs: Long,
    val dated: Boolean = true,
) {
    override fun toString(): String =
        "ProgressPositionWire(hasApiName=${apiName.isNotEmpty()}, hasUrl=${url.isNotBlank()}, " +
            "hasDubKey=${dubKey != null}, hasParentId=${parentId != null}, hasEpisodeId=true, " +
            "episode=$episode, hasSeason=${season != null}, positionMs=$positionMs, " +
            "durationMs=$durationMs, timed=$dated)"
}

@Serializable
data class ProgressEntryPage(
    val syncId: String,
    val page: Int,
    val more: Boolean,
    val cards: List<ProgressCardWire> = emptyList(),
    val positions: List<ProgressPositionWire> = emptyList(),
) {
    override fun toString(): String =
        "ProgressEntryPage(hasSyncId=${syncId.isNotEmpty()}, page=$page, more=$more, " +
            "cards=${cards.size}, positions=${positions.size})"
}

object ProgressSyncLimits {
    const val MAX_BODY_UTF8_BYTES = 12_000
    const val MAX_CONTROL_BODY_UTF8_BYTES = 1_024
    const val MAX_SUMMARY_ITEMS = 128
    const val MAX_REQUEST_HASHES = 256
    const val MAX_CARDS_PER_PAGE = 16
    const val MAX_POSITIONS_PER_PAGE = 32
    const val MAX_NAME_UTF8_BYTES = 256
    const val MAX_DUB_KEY_UTF8_BYTES = 64
    const val MAX_POSTER_UTF8_BYTES = 1_024
    const val MAX_POSITION_MS = 7L * 24L * 60L * 60L * 1_000L
}

object ProgressSyncValidation {
    private fun validateSyncId(value: String) {
        HandoffValidation.validateOpaqueId("ProgressSync.syncId", value)
    }

    fun validateClock(value: ProgressClock) {
        if (value.sentAtMs < 0L) {
            throw WireFormatException("ProgressClock.sentAtMs must be non-negative", field = WireField.envelope)
        }
    }

    fun validateSummaryPage(value: ProgressSummaryPage) {
        validateSyncId(value.syncId)
        if (value.page < 0) throw WireFormatException("ProgressSummaryPage.page must be non-negative")
        if (value.items.size > ProgressSyncLimits.MAX_SUMMARY_ITEMS) {
            throw WireFormatException(
                "ProgressSummaryPage.items exceeds ${ProgressSyncLimits.MAX_SUMMARY_ITEMS} entries",
            )
        }
        value.items.forEach {
            if (it.timeMs < -1L) throw WireFormatException("ProgressSummaryItem.timeMs is invalid")
        }
    }

    fun validateRequestPage(value: ProgressRequestPage) {
        validateSyncId(value.syncId)
        if (value.page < 0) throw WireFormatException("ProgressRequestPage.page must be non-negative")
        if (value.keyHashes.size > ProgressSyncLimits.MAX_REQUEST_HASHES) {
            throw WireFormatException(
                "ProgressRequestPage.keyHashes exceeds ${ProgressSyncLimits.MAX_REQUEST_HASHES} entries",
            )
        }
    }

    fun validateEntryPage(value: ProgressEntryPage) {
        validateSyncId(value.syncId)
        if (value.page < 0) throw WireFormatException("ProgressEntryPage.page must be non-negative")
        if (value.cards.size > ProgressSyncLimits.MAX_CARDS_PER_PAGE) {
            throw WireFormatException(
                "ProgressEntryPage.cards exceeds ${ProgressSyncLimits.MAX_CARDS_PER_PAGE} entries",
            )
        }
        if (value.positions.size > ProgressSyncLimits.MAX_POSITIONS_PER_PAGE) {
            throw WireFormatException(
                "ProgressEntryPage.positions exceeds ${ProgressSyncLimits.MAX_POSITIONS_PER_PAGE} entries",
            )
        }
        value.cards.forEach(::validateCard)
        value.positions.forEach(::validatePosition)
    }

    /**
     * A title url is an opaque id (real extensions use JSON, relative paths or plain ids), so it gets exactly the
     * validation the handoff header / ContinueWatchingRequest gives a title url: not blank, size limit, no
     * control/format text. It is a key and a header value only; sync never fetches it.
     */
    private fun validateTitleUrl(field: String, value: String) {
        HandoffValidation.validateText(
            field,
            value,
            allowBlank = false,
            maxBytes = HandoffLimits.MAX_URL_UTF8_BYTES,
        )
    }

    private fun validateCard(value: ProgressCardWire) {
        HandoffValidation.validateText(
            "ProgressCard.apiName",
            value.apiName,
            allowBlank = false,
            maxBytes = ProgressSyncLimits.MAX_NAME_UTF8_BYTES,
        )
        validateTitleUrl("ProgressCard.url", value.url)
        value.dubKey?.let {
            HandoffValidation.validateText(
                "ProgressCard.dubKey",
                it,
                allowBlank = false,
                maxBytes = ProgressSyncLimits.MAX_DUB_KEY_UTF8_BYTES,
            )
        }
        if (value.timeMs < 0L) throw WireFormatException("ProgressCard.timeMs must be non-negative")
        if (value.episode != null && value.episode < 0) {
            throw WireFormatException("ProgressCard.episode must be non-negative")
        }
        if (value.season != null && value.season < 0) {
            throw WireFormatException("ProgressCard.season must be non-negative")
        }
        if (!value.finishedRemoved && value.episodeId == null) {
            throw WireFormatException("ProgressCard.episodeId is required unless finishedRemoved")
        }
        value.meta?.let { meta ->
            HandoffValidation.validateText(
                "ProgressCard.meta.name",
                meta.name,
                allowBlank = false,
                maxBytes = ProgressSyncLimits.MAX_NAME_UTF8_BYTES,
            )
            meta.poster?.let { poster ->
                HandoffValidation.validateText(
                    "ProgressCard.meta.poster",
                    poster,
                    allowBlank = false,
                    maxBytes = ProgressSyncLimits.MAX_POSTER_UTF8_BYTES,
                )
                HandoffValidation.validateUrl("ProgressCard.meta.poster", poster)
            }
            if (meta.cacheTimeMs < 0L) {
                throw WireFormatException("ProgressCard.meta.cacheTimeMs must be non-negative")
            }
        }
    }

    private fun validatePosition(value: ProgressPositionWire) {
        HandoffValidation.validateText(
            "ProgressPosition.apiName",
            value.apiName,
            allowBlank = false,
            maxBytes = ProgressSyncLimits.MAX_NAME_UTF8_BYTES,
        )
        validateTitleUrl("ProgressPosition.url", value.url)
        value.dubKey?.let {
            HandoffValidation.validateText(
                "ProgressPosition.dubKey",
                it,
                allowBlank = false,
                maxBytes = ProgressSyncLimits.MAX_DUB_KEY_UTF8_BYTES,
            )
        }
        if (value.episode < 0) throw WireFormatException("ProgressPosition.episode must be non-negative")
        if (value.season != null && value.season < 0) {
            throw WireFormatException("ProgressPosition.season must be non-negative")
        }
        if (value.positionMs < 0L || value.positionMs > ProgressSyncLimits.MAX_POSITION_MS) {
            throw WireFormatException("ProgressPosition.positionMs is out of bounds")
        }
        if (value.durationMs < 0L || value.durationMs > ProgressSyncLimits.MAX_POSITION_MS) {
            throw WireFormatException("ProgressPosition.durationMs is out of bounds")
        }
        if (value.timeMs < 0L) throw WireFormatException("ProgressPosition.timeMs must be non-negative")
        if (!value.dated && value.timeMs != 0L) {
            throw WireFormatException("ProgressPosition undated timeMs must be 0")
        }
    }
}

/** Packs wire pages without ever exceeding the existing 12k body budget. */
object ProgressWirePager {
    /** A single entry that alone exceeds the page body budget cannot be sent: the caller skips that entry only. */
    fun cardFits(card: ProgressCardWire): Boolean =
        encodedSize(ProgressEntryPage("s", 0, false, listOf(card), emptyList())) <= ProgressSyncLimits.MAX_BODY_UTF8_BYTES

    fun positionFits(position: ProgressPositionWire): Boolean =
        encodedSize(ProgressEntryPage("s", 0, false, emptyList(), listOf(position))) <= ProgressSyncLimits.MAX_BODY_UTF8_BYTES

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private inline fun <reified T> encodedSize(value: T): Int =
        HandoffValidation.utf8Size(json.encodeToString(value))

    fun summaryPages(syncId: String, items: List<ProgressSummaryItemWire>): List<ProgressSummaryPage> {
        if (items.isEmpty()) return emptyList()
        val pages = ArrayList<ProgressSummaryPage>()
        var current = ArrayList<ProgressSummaryItemWire>()
        for (item in items) {
            val candidate = current + item
            val probe = ProgressSummaryPage(syncId, pages.size, more = false, items = candidate)
            if (current.isNotEmpty() &&
                (candidate.size > ProgressSyncLimits.MAX_SUMMARY_ITEMS ||
                    encodedSize(probe) > ProgressSyncLimits.MAX_BODY_UTF8_BYTES)
            ) {
                pages += ProgressSummaryPage(syncId, pages.size, more = true, items = current.toList())
                current = ArrayList()
            }
            current += item
        }
        if (current.isNotEmpty()) {
            pages += ProgressSummaryPage(syncId, pages.size, more = false, items = current.toList())
        }
        return pages
    }

    fun requestPages(syncId: String, hashes: Set<Long>): List<ProgressRequestPage> {
        if (hashes.isEmpty()) return emptyList()
        val pages = ArrayList<ProgressRequestPage>()
        val ordered = hashes.sorted()
        var offset = 0
        while (offset < ordered.size) {
            var end = (offset + ProgressSyncLimits.MAX_REQUEST_HASHES).coerceAtMost(ordered.size)
            var chunk = ordered.subList(offset, end)
            while (end - offset > 1 &&
                encodedSize(ProgressRequestPage(syncId, pages.size, false, chunk)) >
                ProgressSyncLimits.MAX_BODY_UTF8_BYTES
            ) {
                end -= 1
                chunk = ordered.subList(offset, end)
            }
            pages += ProgressRequestPage(syncId, pages.size, end < ordered.size, chunk.toList())
            offset = end
        }
        return pages
    }

    fun entryPages(
        syncId: String,
        cards: List<ProgressCardWire>,
        positions: List<ProgressPositionWire>,
    ): List<ProgressEntryPage> {
        if (cards.isEmpty() && positions.isEmpty()) return emptyList()
        val pages = ArrayList<ProgressEntryPage>()
        var pageCards = ArrayList<ProgressCardWire>()
        var pagePositions = ArrayList<ProgressPositionWire>()
        var pageIndex = 0
        fun full(cardsNext: List<ProgressCardWire>, posNext: List<ProgressPositionWire>): Boolean {
            if (cardsNext.size > ProgressSyncLimits.MAX_CARDS_PER_PAGE ||
                posNext.size > ProgressSyncLimits.MAX_POSITIONS_PER_PAGE
            ) return true
            return encodedSize(ProgressEntryPage(syncId, pageIndex, false, cardsNext, posNext)) >
                ProgressSyncLimits.MAX_BODY_UTF8_BYTES
        }
        fun flush(more: Boolean) {
            pages += ProgressEntryPage(syncId, pageIndex++, more, pageCards.toList(), pagePositions.toList())
            pageCards = ArrayList()
            pagePositions = ArrayList()
        }
        (cards.map { it as Any? to it } + positions.map { it as Any? to it }).forEach { pair ->
            when (val value = pair.second) {
                is ProgressCardWire -> {
                    if (pageCards.isNotEmpty() || pagePositions.isNotEmpty()) {
                        if (full(pageCards + value, pagePositions)) flush(more = true)
                    }
                    pageCards += value
                }
                is ProgressPositionWire -> {
                    if (pageCards.isNotEmpty() || pagePositions.isNotEmpty()) {
                        if (full(pageCards, pagePositions + value)) flush(more = true)
                    }
                    pagePositions += value
                }
            }
        }
        if (pageCards.isNotEmpty() || pagePositions.isNotEmpty()) flush(more = false)
        // Mark previous pages more=true already; a page that got flushed just before a new item
        // has more=true, and the final page has more=false.
        return pages
    }
}

