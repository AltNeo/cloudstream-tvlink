package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.ui.player.AudioTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PlayerAudioLabelTest {
    private fun audio(
        label: String? = null,
        language: String? = null,
        mime: String? = null,
    ) = AudioTrack(
        id = "audio-1",
        label = label,
        language = language,
        sampleMimeType = mime,
        channelCount = 2,
        formatIndex = 0,
    )

    @Test
    fun und_language_and_mime_become_default_audio() {
        val label = PlayerAudioLabel.labelFor(
            audio(language = "und", mime = "audio/mp4a-latm"),
        )
        assertEquals("Default audio", label)
        assertFalse(label.contains("und", ignoreCase = true))
        assertFalse(label.contains("audio/", ignoreCase = true))
    }

    @Test
    fun known_language_is_shown_as_language_name() {
        assertEquals("English", PlayerAudioLabel.labelFor(audio(language = "en")))
        assertEquals("English", PlayerAudioLabel.labelFor(audio(language = "en-US")))
        assertEquals("German", PlayerAudioLabel.labelFor(audio(language = "de")))
        assertEquals(
            "English",
            PlayerAudioLabel.labelFor(audio(language = "eng", mime = "audio/mp4a-latm")),
        )
    }

    @Test
    fun human_labels_are_kept_but_mime_and_url_fragments_are_never_shown() {
        assertEquals(
            "Commentary",
            PlayerAudioLabel.labelFor(audio(label = "Commentary", language = "und")),
        )
        assertEquals(
            "English",
            PlayerAudioLabel.labelFor(audio(label = "English · audio/mp4a-latm", language = "und")),
        )
        assertEquals(
            "Default audio",
            PlayerAudioLabel.labelFor(
                audio(label = "und · audio/mp4a-latm", language = "und", mime = "audio/mp4a-latm"),
            ),
        )
        assertEquals(
            "Default audio",
            PlayerAudioLabel.labelFor(audio(label = "https://tv.example/audio.mp4", language = "und")),
        )
    }

    @Test
    fun malformed_or_control_language_falls_back_safely() {
        assertEquals("Default audio", PlayerAudioLabel.labelFor(audio(language = "\u0000")))
        assertEquals("Default audio", PlayerAudioLabel.labelFor(audio(language = "undetermined")))
        assertEquals("Default audio", PlayerAudioLabel.labelFor(audio(language = "audio/mpeg")))
        assertEquals(
            "Default audio",
            PlayerAudioLabel.labelFor(audio(label = "und-US", language = "und")),
        )
        assertEquals(
            "English",
            PlayerAudioLabel.labelFor(audio(label = "English audio/mp4a-latm", language = "und")),
        )
        assertEquals("Default audio", PlayerAudioLabel.labelFor(audio()))
    }
}
