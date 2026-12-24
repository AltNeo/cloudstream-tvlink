package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.ui.player.AudioTrack
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.ui.player.VideoTrack

/**
 * Local target-identity keys for option IDs. Keys may include local URL/header references but
 * are never logged or sent on the wire; only TV-minted random positive IDs leave the TV.
 */
internal object PlayerOptionKeys {
    fun sourceKey(link: VideoLink): String {
        val first = link.first
        val second = link.second
        val audioTracks = first?.audioTracks?.joinToString(",") { audio ->
            "${audio.url}|${headersKey(audio.headers)}"
        }.orEmpty()
        return "s|${first?.source.orEmpty()}|${first?.name.orEmpty()}|${first?.quality ?: 0}|" +
            "${first?.url.orEmpty()}|${first?.referer.orEmpty()}|${headersKey(first?.headers)}|" +
            "${first?.extractorData.orEmpty()}|${first?.type?.name.orEmpty()}|$audioTracks|" +
            "${second?.name.orEmpty()}|${second?.uri?.toString().orEmpty()}|" +
            "${second?.basePath.orEmpty()}|${second?.relativePath.orEmpty()}|${second?.displayName.orEmpty()}|" +
            "${second?.id ?: 0}|${second?.parentId ?: 0}|${second?.episode ?: 0}|${second?.season ?: 0}"
    }

    fun subtitleKey(sub: SubtitleData): String =
        "sub|${sub.originalName}|${sub.nameSuffix}|${sub.languageCode.orEmpty()}|" +
            "${sub.origin.name}|${sub.mimeType}|${sub.url}|${headersKey(sub.headers)}"

    /** Content key; never calls Map.toString(), which may be redacted to a count only. */
    fun headersKey(headers: Map<String, String>?): String {
        if (headers.isNullOrEmpty()) return ""
        val entries = headers.entries.map { it.key to it.value }.sortedWith(
            compareBy<Pair<String, String>> { it.first }.thenBy { it.second },
        )
        return buildString {
            for ((name, value) in entries) {
                append(name.length).append(':').append(name).append('=').append(value.length)
                    .append(':').append(value).append(';')
            }
        }
    }

    fun audioKey(track: AudioTrack): String =
        "a|${track.id.orEmpty()}|${track.formatIndex}|${track.language.orEmpty()}|" +
            "${track.label.orEmpty()}|${track.sampleMimeType.orEmpty()}|${track.channelCount ?: -1}"

    fun qualityKey(track: VideoTrack): String =
        "q|${track.id.orEmpty()}|${track.width}|${track.height}|${track.label.orEmpty()}|" +
            "${track.language.orEmpty()}|${track.sampleMimeType.orEmpty()}"

    /** Disambiguates identical local identities deterministically by occurrence order. */
    fun unique(baseKeys: List<String>): List<String> {
        val counts = HashMap<String, Int>()
        return baseKeys.map { base ->
            val count = (counts[base] ?: 0) + 1
            counts[base] = count
            if (count == 1) base else "$base#$count"
        }
    }
}
