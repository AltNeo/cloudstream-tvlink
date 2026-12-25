package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.wire.PlayerOption
import com.lagradost.cloudstream3.lanlink.wire.PlayerRemoteText
import com.lagradost.cloudstream3.ui.player.AudioTrack
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.getAutoSelectLanguageTagIETF
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.getDownloadSubsLanguageTagIETF
import com.lagradost.cloudstream3.utils.SubtitleHelper
import java.util.Locale

/**
 * Pure subtitle ordering for the existing option list. The phone uses its own existing subtitle
 * language preference for display order; the TV uses its own preference before wire trimming so
 * preferred languages and English survive the bounded option cap.
 */
internal object PlayerSubtitleOrder {
    const val SUBTITLE_INLINE_LIMIT = 8
    const val SUBTITLE_INLINE_PREVIEW = 5
    const val OFF_LABEL = "Off"

    private val ignoredTags = setOf(
        "und",
        "undetermined",
        "unknown",
        "undefined",
        "none",
    )

    fun normalizedLanguageTag(tag: String?): String? {
        val cleaned = tag?.trim()?.replace('_', '-')?.lowercase(Locale.ROOT) ?: return null
        if (cleaned.isEmpty() || cleaned in ignoredTags) return null
        return cleaned
    }

    fun isEnglishTag(tag: String?): Boolean {
        val normalized = normalizedLanguageTag(tag) ?: return false
        return normalized.substringBefore('-') == "en"
    }

    fun sameLanguage(left: String?, right: String?): Boolean {
        val a = normalizedLanguageTag(left) ?: return false
        val b = normalizedLanguageTag(right) ?: return false
        if (a == b) return true
        val aParts = a.split('-')
        val bParts = b.split('-')
        if (aParts.firstOrNull() != bParts.firstOrNull()) return false
        // A base tag matches regional/script variants, but two explicit variants (pt-BR vs
        // pt-PT, zh-Hans vs zh-Hant) are distinct preferences.
        return aParts.size == 1 || bParts.size == 1
    }

    fun preferredNonEnglishTags(preferredTags: List<String>): List<String> =
        preferredTags
            .mapNotNull(::normalizedLanguageTag)
            .filterNot(::isEnglishTag)
            .distinct()

    private fun subtitleTag(sub: SubtitleData): String? = normalizedLanguageTag(sub.getIETF_tag())

    /**
     * TV wire order: current choice, TV preferred non-English language(s), English, then the rest
     * alphabetically. The first 23 rows therefore preserve selected/preferred/English before the
     * existing bounded option trim runs.
     */
    fun orderForWire(
        subs: List<SubtitleData>,
        selected: SubtitleData?,
        preferredTags: List<String>,
    ): List<SubtitleData> {
        if (subs.isEmpty()) return emptyList()
        val preferred = preferredNonEnglishTags(preferredTags)
        val englishRank = preferred.size
        val restRank = preferred.size + 1
        fun rank(sub: SubtitleData): Int {
            if (selected != null && sub == selected) return -1
            val own = subtitleTag(sub)
            if (own != null) {
                val preferredRank = preferred.indexOfFirst { sameLanguage(own, it) }
                if (preferredRank >= 0) return preferredRank
                if (isEnglishTag(own)) return englishRank
            }
            return restRank
        }
        return subs.withIndex()
            .sortedWith(
                compareBy<IndexedValue<SubtitleData>> { rank(it.value) }
                    .thenBy { it.value.originalName.lowercase(Locale.ROOT) }
                    .thenBy { it.value.nameSuffix.lowercase(Locale.ROOT) }
                    .thenBy { it.index },
            )
            .map { it.value }
    }

    fun optionLanguageTag(option: PlayerOption): String? {
        val label = option.label.trim()
        if (label.isEmpty() || label.equals(OFF_LABEL, ignoreCase = true)) return null
        return normalizedLanguageTag(SubtitleHelper.fromLanguageToTagIETF(label, halfMatch = true))
    }

    private fun matchesAny(option: PlayerOption, tags: List<String>): Boolean =
        optionLanguageTag(option)?.let { own -> tags.any { sameLanguage(own, it) } } == true

    /**
     * Phone display order: Off, current choice, phone preferred languages (in preference order),
     * English, then the rest alphabetically. IDs stay untouched; no wire fields are added.
     */
    fun orderOptions(
        options: List<PlayerOption>,
        selectedId: Long?,
        preferredTags: List<String>,
    ): List<PlayerOption> {
        if (options.isEmpty()) return emptyList()
        val preferred = preferredNonEnglishTags(preferredTags)
        val usedIds = HashSet<Long>(options.size)
        val ordered = ArrayList<PlayerOption>(options.size)
        val offIndex = options.indexOfFirst { it.label.trim().equals(OFF_LABEL, ignoreCase = true) }
        if (offIndex >= 0) {
            ordered += options[offIndex]
            usedIds += options[offIndex].id
        }
        val candidates = options.filterIndexed { index, _ -> index != offIndex }
        val selected = selectedId?.let { id -> candidates.firstOrNull { it.id == id } }
        if (selected != null && usedIds.add(selected.id)) ordered += selected
        val byLabel = compareBy<PlayerOption> { it.label.lowercase(Locale.ROOT) }.thenBy { it.label }
        for (tag in preferred) {
            candidates
                .filter { it.id !in usedIds && matchesAny(it, listOf(tag)) }
                .sortedWith(byLabel)
                .forEach { if (usedIds.add(it.id)) ordered += it }
        }
        candidates
            .filter { it.id !in usedIds && isEnglishTag(optionLanguageTag(it)) }
            .sortedWith(byLabel)
            .forEach { if (usedIds.add(it.id)) ordered += it }
        candidates
            .filter { it.id !in usedIds }
            .sortedWith(byLabel)
            .forEach { if (usedIds.add(it.id)) ordered += it }
        return ordered
    }

    fun showsMore(options: List<PlayerOption>): Boolean = options.size > SUBTITLE_INLINE_LIMIT

    fun inlineOptions(options: List<PlayerOption>): List<PlayerOption> =
        if (showsMore(options)) options.take(SUBTITLE_INLINE_PREVIEW) else options

    fun phonePreferredSubtitleTags(): List<String> = try {
        buildList {
            add(getAutoSelectLanguageTagIETF())
            addAll(getDownloadSubsLanguageTagIETF())
        }
    } catch (_: Throwable) {
        emptyList()
    }

    fun tvPreferredSubtitleTags(): List<String> = try {
        listOf(getAutoSelectLanguageTagIETF())
    } catch (_: Throwable) {
        emptyList()
    }
}


/** Cleans a subtitle option label without dropping meaningful suffixes or repeating the language. */
internal object PlayerSubtitleLabel {
    fun label(originalName: String, nameSuffix: String, languageCode: String? = null): String {
        val base = originalName.trim()
        val suffix = nameSuffix.trim()
        if (base.isEmpty()) return suffix
        if (suffix.isEmpty()) return base
        val tag = PlayerSubtitleOrder.normalizedLanguageTag(
            SubtitleHelper.fromLanguageToTagIETF(languageCode, halfMatch = true)
                ?: SubtitleHelper.fromLanguageToTagIETF(base, halfMatch = true),
        )
        val languageWords = if (tag == null) emptyList() else {
            buildList {
                SubtitleHelper.fromTagToEnglishLanguageName(tag)?.let { add(it) }
                SubtitleHelper.fromTagToEnglishLanguageName(tag.substringBefore('-'))?.let { add(it) }
                add(tag)
                add(tag.substringBefore('-'))
            }.filter { it.isNotBlank() }.distinctBy { it.lowercase(Locale.ROOT) }
        }
        val cleanedSuffix = suffix.split(Regex("\\s+"))
            .filterNot { token ->
                languageWords.any { word ->
                    word.equals(token, ignoreCase = true) ||
                        token.trim('.', ',', ':', ';', '-', '(', ')', '[', ']').equals(word, ignoreCase = true)
                }
            }
            .joinToString(" ")
            .trim()
        if (cleanedSuffix.isEmpty() || cleanedSuffix.equals(base, ignoreCase = true)) return base
        return "$base $cleanedSuffix"
    }
}

/** Human-readable audio labels; never exposes "und" tokens or MIME types. */
internal object PlayerAudioLabel {
    const val DEFAULT_AUDIO = "Default audio"

    private val ignoredTokens = setOf(
        "und",
        "undetermined",
        "unknown",
        "undefined",
        "none",
    )

    private val mimePattern = Regex(
        "(?i)\\b(?:audio|video|application|text|image)/[a-z0-9][a-z0-9.+-]*",
    )

    private fun normalizeToken(raw: String): String =
        raw.trim().trim('.', ',', ';', ':', '(', ')', '[', ']', '{', '}').lowercase(Locale.ROOT)

    private fun isIgnoredToken(token: String): Boolean {
        val normalized = normalizeToken(token)
        return normalized in ignoredTokens || normalized.startsWith("und-")
    }

    private fun looksLikeMime(value: String): Boolean = mimePattern.containsMatchIn(value)

    private fun looksLikeUrl(value: String): Boolean = PlayerRemoteText.looksLikeUrl(value)

    private fun cleanLabelSegment(segment: String): String? {
        val trimmed = segment.trim()
        if (trimmed.isEmpty() || looksLikeUrl(trimmed)) return null
        val kept = trimmed.split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .filterNot { isIgnoredToken(it) || looksLikeMime(it) || looksLikeUrl(it) }
            .joinToString(" ")
            .trim()
        if (kept.isEmpty() || isIgnoredToken(kept)) return null
        return kept
    }

    fun cleanTrackLabel(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val kept = raw.split('·')
            .mapNotNull(::cleanLabelSegment)
        if (kept.isEmpty()) return null
        return kept.joinToString(" · ")
    }

    fun languageLabel(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        if (looksLikeMime(trimmed) || looksLikeUrl(trimmed)) return null
        if (isIgnoredToken(trimmed)) return null
        val normalized = trimmed.replace('_', '-')
        val name = SubtitleHelper.fromTagToEnglishLanguageName(normalized)
            ?: SubtitleHelper.fromTagToEnglishLanguageName(
                normalized.substringBefore('-').lowercase(Locale.ROOT),
            )
            ?: SubtitleHelper.fromLanguageToTagIETF(normalized, halfMatch = false)?.let {
                SubtitleHelper.fromTagToEnglishLanguageName(it)
            }
        if (name.isNullOrBlank()) return null
        val cleaned = cleanLabelSegment(name) ?: return null
        return cleaned
    }

    fun channelLabel(count: Int?): String? = when {
        count == null || count <= 0 -> null
        count == 1 -> "Mono"
        count == 2 -> "Stereo"
        count == 6 -> "5.1"
        count == 8 -> "7.1"
        else -> "${count}ch"
    }

    fun codecLabel(mime: String?): String? {
        val value = mime?.trim()?.lowercase(Locale.ROOT) ?: return null
        if (value.isEmpty()) return null
        return when {
            "eac3" in value || "ec-3" in value -> "EAC3"
            "ac3" in value || "ac-3" in value -> "AC3"
            "mp4a" in value || "aac" in value -> "AAC"
            "opus" in value -> "Opus"
            "vorbis" in value -> "Vorbis"
            "flac" in value -> "FLAC"
            "mpeg" in value -> "MP3"
            "truehd" in value -> "TrueHD"
            "dts" in value -> "DTS"
            else -> null
        }
    }

    private fun baseLabelFor(track: AudioTrack): String =
        cleanTrackLabel(track.label)
            ?: languageLabel(track.language)
            ?: DEFAULT_AUDIO

    private fun detailSuffix(track: AudioTrack, base: String): String {
        val channel = channelLabel(track.channelCount)
        val codec = codecLabel(track.sampleMimeType)
        return buildList {
            if (channel != null && !base.endsWith(channel, ignoreCase = true)) add(channel)
            if (codec != null && !base.endsWith(codec, ignoreCase = true)) add(codec)
        }.joinToString(" ")
    }

    fun labelFor(track: AudioTrack): String {
        val base = baseLabelFor(track)
        val count = track.channelCount
        // Keep compact "English" for ordinary stereo tracks; name useful multichannel layouts.
        val extra = if (count != null && count > 2) channelLabel(count) else null
        if (extra == null || base.endsWith(extra, ignoreCase = true)) return base
        return "$base $extra"
    }

    /**
     * Builds unique labels for one audio list: equal names get channel/codec details when known
     * ("English 5.1", "English Stereo AAC") and any remaining duplicates are numbered like subtitles.
     */
    fun labelsFor(tracks: List<AudioTrack>): List<String> {
        val bases = tracks.map(::baseLabelFor)
        val counts = bases.groupingBy { it }.eachCount()
        val detailed = tracks.mapIndexed { index, track ->
            val base = bases[index]
            if ((counts[base] ?: 0) <= 1) {
                labelFor(track)
            } else {
                val suffix = detailSuffix(track, base)
                if (suffix.isEmpty()) base else "$base $suffix"
            }
        }
        val used = HashMap<String, Int>()
        return detailed.map { label ->
            val occurrence = (used[label] ?: 0) + 1
            used[label] = occurrence
            if (occurrence == 1) label else "$label $occurrence"
        }
    }
}
