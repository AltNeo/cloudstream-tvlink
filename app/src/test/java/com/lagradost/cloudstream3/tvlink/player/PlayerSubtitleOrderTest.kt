package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.wire.PlayerOption
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSubtitleOrderTest {
    private fun option(id: Long, label: String) = PlayerOption(id, label)

    private fun sub(name: String, suffix: String, index: Int = 0) = SubtitleData(
        originalName = name,
        nameSuffix = suffix,
        url = "https://media.example/sub-$index.vtt",
        origin = SubtitleOrigin.URL,
        mimeType = "text/vtt",
        headers = emptyMap(),
        languageCode = null,
    )

    private fun labels(options: List<PlayerOption>): List<String> = options.map { it.label }

    @Test
    fun phone_order_is_off_current_preferred_english_then_rest() {
        val options = listOf(
            option(1, "Off"),
            option(2, "Albanian"),
            option(3, "German"),
            option(4, "English"),
            option(5, "English 2"),
            option(6, "French"),
            option(7, "Spanish"),
        )
        val ordered = PlayerSubtitleOrder.orderOptions(
            options,
            selectedId = 7,
            preferredTags = listOf("de"),
        )
        assertEquals(
            listOf("Off", "Spanish", "German", "English", "English 2", "Albanian", "French"),
            labels(ordered),
        )
        assertEquals(options.size, ordered.size)
        assertEquals(options.map { it.id }.toSet(), ordered.map { it.id }.toSet())
    }

    @Test
    fun preferred_languages_keep_their_phone_order_and_english_is_not_duplicated() {
        val options = listOf(
            option(1, "Off"),
            option(2, "Albanian"),
            option(3, "English"),
            option(4, "French"),
            option(5, "German"),
            option(6, "Spanish"),
        )
        val ordered = PlayerSubtitleOrder.orderOptions(
            options,
            selectedId = 1,
            preferredTags = listOf("fr", "de"),
        )
        assertEquals(
            listOf("Off", "French", "German", "English", "Albanian", "Spanish"),
            labels(ordered),
        )
    }

    @Test
    fun tv_wire_order_keeps_selected_preferred_and_english_before_trimming() {
        val subs = ArrayList<SubtitleData>()
        var index = 0
        repeat(30) {
            subs += sub("Albanian", "Release ${it + 1}", index++)
        }
        val selected = sub("Spanish", "Selected", index++)
        val german = sub("German", "1", index++)
        val english = sub("English", "1", index++)
        subs += selected
        subs += german
        subs += english
        repeat(28) {
            subs += sub("Zulu", "Release ${it + 1}", index++)
        }
        assertEquals(61, subs.size)

        val ordered = PlayerSubtitleOrder.orderForWire(
            subs,
            selected = selected,
            preferredTags = listOf("de"),
        )
        assertEquals(selected, ordered[0])
        assertEquals(german, ordered[1])
        assertEquals(english, ordered[2])
        val trimmed = ordered.take(23)
        assertTrue(trimmed.contains(selected))
        assertTrue(trimmed.contains(german))
        assertTrue(trimmed.contains(english))
        // Rest stays alphabetical after the prioritized rows.
        val rest = ordered.drop(3).map { it.originalName }
        assertEquals(rest.sorted(), rest)
    }

    @Test
    fun wire_order_matches_regional_tags_and_keeps_english_second_without_selection() {
        val subs = listOf(
            sub("Albanian", "1", 1),
            sub("German", "1", 2),
            sub("English", "1", 3),
            sub("French", "1", 4),
        )
        val ordered = PlayerSubtitleOrder.orderForWire(
            subs,
            selected = null,
            preferredTags = listOf("de-DE"),
        )
        assertEquals(listOf("German", "English", "Albanian", "French"), ordered.map { it.originalName })
        assertTrue(PlayerSubtitleOrder.sameLanguage("en-US", "en"))
        assertFalse(PlayerSubtitleOrder.sameLanguage("zh-Hant", "zh-Hans"))
        assertFalse(PlayerSubtitleOrder.sameLanguage("pt-BR", "pt-PT"))
        assertTrue(PlayerSubtitleOrder.sameLanguage("pt-BR", "pt"))
        assertEquals(
            listOf("de-de", "de", "fr"),
            PlayerSubtitleOrder.preferredNonEnglishTags(listOf("en", "de-DE", "de", "fr")),
        )
    }

    @Test
    fun subtitle_overflow_shows_first_few_plus_more_above_threshold() {
        val eight = (1..8).map { option(it.toLong(), "Subtitle $it") }
        assertFalse(PlayerSubtitleOrder.showsMore(eight))
        assertEquals(8, PlayerSubtitleOrder.inlineOptions(eight).size)

        val nine = (1..9).map { option(it.toLong(), "Subtitle $it") }
        assertTrue(PlayerSubtitleOrder.showsMore(nine))
        assertEquals(
            listOf("Subtitle 1", "Subtitle 2", "Subtitle 3", "Subtitle 4", "Subtitle 5"),
            labels(PlayerSubtitleOrder.inlineOptions(nine)),
        )
    }

    @Test
    fun malformed_or_off_label_does_not_break_ordering() {
        val options = listOf(
            option(1, "Off"),
            option(2, ""),
            option(3, "und"),
            option(4, "English"),
        )
        val ordered = PlayerSubtitleOrder.orderOptions(
            options,
            selectedId = 2,
            preferredTags = listOf("en"),
        )
        assertEquals(listOf("Off", "", "English", "und"), labels(ordered))
    }
    @Test
    fun subtitle_label_does_not_repeat_language_in_suffix() {
        assertEquals("English QA Embedded", PlayerSubtitleLabel.label("English", "QA Embedded English", "en"))
        assertEquals("English", PlayerSubtitleLabel.label("English", "English", null))
        assertEquals("English SDH", PlayerSubtitleLabel.label("English", "SDH", null))
        assertEquals("English QA Embedded", PlayerSubtitleLabel.label("English", "QA Embedded", "en"))
        assertEquals("QA Audio A QA Track", PlayerSubtitleLabel.label("QA Audio A", "QA Track", null))
    }

}
