package com.lagradost.cloudstream3.lanlink.wire

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerRemoteWireTest {
    private val snapshot = PlayerSnapshot(
        playerGen = "gen-1",
        seq = 7L,
        active = true,
        playing = true,
        buffering = false,
        positionMs = 12_000L,
        durationMs = 300_000L,
        title = "The Salt Line",
        episodeLabel = "S1 E4",
        tvName = "Living Room TV",
        capabilities = listOf("playPause", "seek"),
    )

    @Test
    fun snapshot_and_command_round_trip_without_leaking_labels_in_toString() {
        val encodedSnapshot = WireCodec.encode(WireCodec.playerSnapshotEnvelope(snapshot, 3L))
        val decodedSnapshot = WireCodec.decode(encodedSnapshot) as WireMessage.Known
        assertEquals("PlayerSnapshot", decodedSnapshot.envelope.t)
        assertEquals(snapshot, decodedSnapshot.payload)
        val snapshotText = snapshot.toString()
        assertFalse(snapshotText.contains("The Salt Line"))
        assertFalse(snapshotText.contains("Living Room TV"))
        assertFalse(snapshotText.contains("gen-1"))

        val command = PlayerCommand(id = "cmd-1", playerGen = "gen-1", action = PlayerAction.pause)
        val encodedCommand = WireCodec.encode(WireCodec.playerCommandEnvelope(command, 4L))
        val decodedCommand = WireCodec.decode(encodedCommand) as WireMessage.Known
        assertEquals("PlayerCommand", decodedCommand.envelope.t)
        assertEquals(command, decodedCommand.payload)
        assertFalse(command.toString().contains("cmd-1"))
    }

    @Test
    fun snapshots_accept_normalized_labels_timing_and_negative_sequence() {
        val messy = snapshot.copy(
            seq = -1L,
            positionMs = PlayerRemoteLimits.MAX_POSITION_MS + 50L,
            durationMs = Long.MIN_VALUE,
            title = "Movies.com: X",
            episodeLabel = "影".repeat(400),
            tvName = "Living Room TV",
        )
        val decoded = WireCodec.decode(
            WireCodec.encode(WireCodec.playerSnapshotEnvelope(messy, 1L)),
        ) as WireMessage.Known
        assertEquals(messy, decoded.payload)
        val normalized = messy.normalized()
        assertEquals(0L, normalized.seq)
        assertEquals(0L, normalized.durationMs)
        assertEquals(PlayerRemoteLimits.MAX_POSITION_MS, normalized.positionMs)
        assertEquals("Movies.com: X", normalized.title)
        assertTrue(HandoffValidation.utf8Size(normalized.episodeLabel.orEmpty()) <= PlayerRemoteLimits.MAX_EPISODE_UTF8_BYTES)
        assertTrue(normalized.tvName.orEmpty().isNotBlank())
    }

    @Test
    fun snapshots_refuse_only_impossible_player_gen_or_invalid_capabilities_artwork() {
        for (bad in listOf(
            snapshot.copy(capabilities = List(9) { "cap$it" }),
            snapshot.copy(capabilities = listOf("playPause", "playPause")),
            snapshot.copy(capabilities = listOf("bad capability")),
            snapshot.copy(playerGen = "gen 1"),
        )) {
            val error = assertThrowsWireFormat { WireCodec.playerSnapshotEnvelope(bad, 1L) }
            assertTrue(error.field == WireField.playerGen || error.field == WireField.capabilities)
        }
    }


    @Test
    fun artwork_base64_is_bounded_jpeg_only_and_redacted() {
        val art = "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHhA6IywlKC4wNzY0KTA0NTQ0"
        val withArt = snapshot.copy(artworkBase64 = art)
        val decoded = WireCodec.decode(WireCodec.encode(WireCodec.playerSnapshotEnvelope(withArt, 1L)))
        assertEquals(withArt, (decoded as WireMessage.Known).payload)
        assertTrue(withArt.toString().contains("hasArtwork=true"))
        assertFalse(withArt.toString().contains(art))

        for (bad in listOf(
            snapshot.copy(artworkBase64 = ""),
            snapshot.copy(artworkBase64 = "https://media.example/poster.jpg"),
            snapshot.copy(artworkBase64 = "/9j/abc"),
            snapshot.copy(artworkBase64 = "/9j/" + "A".repeat(8_000)),
        )) {
            assertThrowsWireFormat { WireCodec.playerSnapshotEnvelope(bad, 1L) }
        }
    }


    @Test
    fun option_lists_and_commands_validate_bound_selection_and_redact_labels() {
        val optionSnapshot = snapshot.copy(
            sourceOptions = listOf(
                PlayerOption(11L, "Mirror A"),
                PlayerOption(12L, "Hidden Mirror", "Hidden by profile"),
            ),
            selectedSourceId = 11L,
            subtitleOptions = listOf(PlayerOption(21L, "Off"), PlayerOption(22L, "English")),
            selectedSubtitleId = 21L,
            audioOptions = listOf(PlayerOption(31L, "English")),
            selectedAudioId = 31L,
            qualityOptions = listOf(PlayerOption(41L, "1080p")),
            selectedQualityId = 41L,
        )
        val decoded = WireCodec.decode(WireCodec.encode(WireCodec.playerSnapshotEnvelope(optionSnapshot, 1L)))
        assertEquals(optionSnapshot, (decoded as WireMessage.Known).payload)
        assertFalse(optionSnapshot.toString().contains("Mirror A"))
        assertFalse(optionSnapshot.sourceOptions.first().toString().contains("Mirror A"))

        val optionCommand = PlayerOptionCommand("opt-1", "gen-1", PlayerOptionGroup.source, 11L)
        val decodedCommand = WireCodec.decode(WireCodec.encode(WireCodec.playerOptionCommandEnvelope(optionCommand, 2L)))
        assertEquals(optionCommand, (decodedCommand as WireMessage.Known).payload)
        assertFalse(optionCommand.toString().contains("opt-1"))

        for (bad in listOf(
            optionSnapshot.copy(sourceOptions = listOf(PlayerOption(11L, "A"), PlayerOption(11L, "B"))),
            optionSnapshot.copy(sourceOptions = listOf(PlayerOption(0L, "A"))),
            optionSnapshot.copy(selectedSourceId = 99L),
            optionSnapshot.copy(sourceOptions = listOf(PlayerOption(11L, "https://media.example/source"))),
            optionSnapshot.copy(sourceOptions = listOf(PlayerOption(11L, "A", "https://media.example/hidden"))),
            optionSnapshot.copy(sourceOptions = List(PlayerRemoteLimits.MAX_SOURCE_OPTIONS + 1) {
                PlayerOption((it + 1).toLong(), "S$it")
            }),
        )) {
            assertThrowsWireFormat { WireCodec.playerSnapshotEnvelope(bad, 1L) }
        }
        for (bad in listOf(
            optionCommand.copy(id = ""),
            optionCommand.copy(playerGen = "bad gen"),
            optionCommand.copy(optionId = 0L),
        )) {
            assertThrowsWireFormat { WireCodec.playerOptionCommandEnvelope(bad, 1L) }
        }
    }

    @Test
    fun commands_accept_missing_or_out_of_range_args_and_refuse_only_bad_opaque_ids() {
        for (accepted in listOf(
            PlayerCommand("cmd-seek", "gen-1", PlayerAction.seekTo, 300_000L),
            PlayerCommand("cmd-1", "gen-1", PlayerAction.play, 0L),
            PlayerCommand("cmd-1", "gen-1", PlayerAction.pause, 1L),
            PlayerCommand("cmd-1", "gen-1", PlayerAction.seekTo, null),
            PlayerCommand("cmd-1", "gen-1", PlayerAction.seekTo, -1L),
        )) {
            val decoded = WireCodec.decode(WireCodec.encode(WireCodec.playerCommandEnvelope(accepted, 1L)))
            assertEquals(accepted, (decoded as WireMessage.Known).payload)
        }
        for (bad in listOf(
            PlayerCommand("", "gen-1", PlayerAction.pause),
            PlayerCommand("cmd 1", "gen-1", PlayerAction.pause),
            PlayerCommand("cmd-1", "gen 1", PlayerAction.pause),
        )) {
            val error = assertThrowsWireFormat { WireCodec.playerCommandEnvelope(bad, 1L) }
            assertTrue(error.field == WireField.id || error.field == WireField.playerGen)
        }
    }

    @Test
    fun unknown_future_player_types_remain_ignored_and_unknown_actions_fail_closed() {
        val future = WireEnvelope(1, 1, t = "PlayerSnapshotV2", body = JsonObject(emptyMap()))
        assertEquals(WireMessage.Ignore, WireCodec.decode(WireCodec.encode(future)))
        assertThrowsWireFormat {
            WireCodec.decode(
                """{"v":1,"seq":1,"t":"PlayerCommand","body":{"id":"c","playerGen":"g","action":"future"}}""",
            )
        }
    }


    @Test
    fun seek_helper_clamps_to_duration_and_rejects_invalid_targets() {
        assertEquals(250_000L, PlayerRemoteSeek.clamp(300_000L, 250_000L))
        assertEquals(100_000L, PlayerRemoteSeek.clamp(100_000L, 250_000L))
        assertEquals(100_000L, PlayerRemoteSeek.clamp(100_000L, 0L))
        assertEquals(null, PlayerRemoteSeek.clamp(-1L, 250_000L))
        assertEquals(null, PlayerRemoteSeek.clamp(PlayerRemoteLimits.MAX_POSITION_MS + 1L, 250_000L))
    }

    private fun assertThrowsWireFormat(block: () -> Unit): WireFormatException {
        try {
            block()
            throw AssertionError("expected malformed player wire data to be rejected")
        } catch (error: WireFormatException) {
            return error
        }
    }
    @Test
    fun display_label_sanitizer_handles_null_blank_controls_unicode_long_and_urls() {
        assertEquals(null, PlayerRemoteText.cleanLabel(null))
        assertEquals(null, PlayerRemoteText.cleanLabel("   \n\t  "))
        assertEquals("a b", PlayerRemoteText.cleanLabel("a\u0000b"))
        assertEquals(null, PlayerRemoteText.cleanLabel("https://media.example/source"))
        assertEquals(null, PlayerRemoteText.cleanLabel("www.example.com/show"))
        val long = PlayerRemoteText.cleanLabel("x".repeat(400), 128)
        assertTrue(long != null && long.toByteArray(Charsets.UTF_8).size <= 128)
        val unicode = PlayerRemoteText.cleanLabel("日本語 タイトル", 128)
        assertEquals("日本語 タイトル", unicode)
    }


    private fun longLabel(prefix: String, index: Int): String =
        (prefix + index + " " + "x".repeat(128)).take(128)

    private fun validArtwork(): String = "/9j/" + "A".repeat(7_996)

    private fun bodyUtf8Size(envelope: WireEnvelope): Int =
        Json.encodeToString(JsonElement.serializer(), envelope.body).toByteArray(Charsets.UTF_8).size

    @Test
    fun snapshot_fit_drops_artwork_before_options_and_stays_within_old_12k_cap() {
        val sources = List(16) { i -> PlayerOption(100L + i, longLabel("Source", i)) }
        val subtitles = List(24) { i ->
            PlayerOption(200L + i, if (i == 0) "Off" else longLabel("Subtitle", i))
        }
        val original = snapshot.copy(
            artworkBase64 = validArtwork(),
            sourceOptions = sources,
            selectedSourceId = 105L,
            subtitleOptions = subtitles,
            selectedSubtitleId = 210L,
        )
        assertEquals(12_000, PlayerRemoteLimits.MAX_SNAPSHOT_BODY_UTF8_BYTES)
        val encoded = WireCodec.encode(WireCodec.playerSnapshotEnvelope(original, 1L))
        val decoded = WireCodec.decode(encoded) as WireMessage.Known
        val payload = decoded.payload as PlayerSnapshot
        junit.framework.TestCase.assertTrue(bodyUtf8Size(decoded.envelope) <= 12_000)
        assertEquals(null, payload.artworkBase64)
        // Options were not touched because dropping optional artwork was sufficient.
        assertEquals(sources, payload.sourceOptions)
        assertEquals(subtitles, payload.subtitleOptions)
        assertEquals(105L, payload.selectedSourceId)
        assertEquals(210L, payload.selectedSubtitleId)
    }

    @Test
    fun snapshot_fit_max_options_long_labels_art_preserves_selected_and_off_auto() {
        val sources = List(16) { i ->
            PlayerOption(
                100L + i,
                longLabel("Source", i),
                if (i == 0 || i == 7) null else "x".repeat(64),
            )
        }
        val subtitles = List(24) { i ->
            PlayerOption(
                200L + i,
                if (i == 0) "Off" else longLabel("Subtitle", i),
                if (i == 0 || i == 15) null else "y".repeat(64),
            )
        }
        val audio = List(8) { i ->
            PlayerOption(
                300L + i,
                longLabel("Audio", i),
                if (i == 0 || i == 4) null else "z".repeat(64),
            )
        }
        val quality = List(8) { i ->
            PlayerOption(
                400L + i,
                if (i == 0) "Auto" else longLabel("Quality", i),
                if (i == 0 || i == 5) null else "w".repeat(64),
            )
        }
        val original = snapshot.copy(
            artworkBase64 = validArtwork(),
            sourceOptions = sources,
            selectedSourceId = 107L,
            subtitleOptions = subtitles,
            selectedSubtitleId = 215L,
            audioOptions = audio,
            selectedAudioId = 304L,
            qualityOptions = quality,
            selectedQualityId = 405L,
            volume = PlayerVolume(min = 2, level = 9, max = 15),
        )
        val encoded = WireCodec.encode(WireCodec.playerSnapshotEnvelope(original, 1L))
        val decoded = WireCodec.decode(encoded) as WireMessage.Known
        val payload = decoded.payload as PlayerSnapshot
        junit.framework.TestCase.assertTrue(bodyUtf8Size(decoded.envelope) <= 12_000)
        assertEquals(null, payload.artworkBase64)
        assertEquals(107L, payload.selectedSourceId)
        assertEquals(215L, payload.selectedSubtitleId)
        assertEquals(304L, payload.selectedAudioId)
        assertEquals(405L, payload.selectedQualityId)
        assertTrue(payload.sourceOptions.any { it.id == 107L })
        assertTrue(payload.subtitleOptions.any { it.id == 200L && it.label == "Off" })
        assertTrue(payload.subtitleOptions.any { it.id == 215L })
        assertTrue(payload.audioOptions.any { it.id == 304L })
        assertTrue(payload.qualityOptions.any { it.id == 400L && it.label == "Auto" })
        assertTrue(payload.qualityOptions.any { it.id == 405L })
        assertEquals(PlayerVolume(min = 2, level = 9, max = 15), payload.volume)
        assertTrue(
            payload.sourceOptions.size < 16 ||
                payload.subtitleOptions.size < 24 ||
                payload.audioOptions.size < 8 ||
                payload.qualityOptions.size < 8,
        )
    }


    @Test
    fun volume_snapshot_and_command_validate_bounds_and_old_missing_field() {
        val withVolume = snapshot.copy(volume = PlayerVolume(min = 2, level = 8, max = 15))
        val encoded = WireCodec.encode(WireCodec.playerSnapshotEnvelope(withVolume, 1L))
        val decoded = WireCodec.decode(encoded) as WireMessage.Known
        assertEquals(withVolume, decoded.payload)
        assertTrue(bodyUtf8Size(decoded.envelope) <= 12_000)
        assertTrue(withVolume.toString().contains("hasVolume=true"))
        assertFalse(withVolume.toString().contains("level=8"))

        val defaultMin = PlayerVolume(level = 4, max = 10)
        assertEquals(0, defaultMin.min)
        val oldWithoutVolume = """
            {"v":1,"seq":1,"t":"PlayerSnapshot","body":{
              "playerGen":"gen-1","seq":7,"active":true,"playing":true,
              "buffering":false,"positionMs":12000,"durationMs":300000,
              "title":"The Salt Line","episodeLabel":"S1 E4","tvName":"Living Room TV",
              "capabilities":["playPause","seek"]}}
        """.trimIndent()
        val oldDecoded = WireCodec.decode(oldWithoutVolume) as WireMessage.Known
        assertTrue((oldDecoded.payload as PlayerSnapshot).volume == null)

        for (bad in listOf(
            withVolume.copy(volume = PlayerVolume(min = -1, level = 0, max = 15)),
            withVolume.copy(volume = PlayerVolume(min = 2, level = 1, max = 15)),
            withVolume.copy(volume = PlayerVolume(min = 2, level = 16, max = 15)),
            withVolume.copy(volume = PlayerVolume(min = 0, level = 0, max = 0)),
            withVolume.copy(volume = PlayerVolume(min = 0, level = 0, max = 256)),
        )) {
            val error = assertThrowsWireFormat { WireCodec.playerSnapshotEnvelope(bad, 1L) }
            assertEquals(WireField.volume, error.field)
        }

        val command = PlayerVolumeCommand(id = "vol-1", playerGen = "gen-1", level = 10)
        val encodedCommand = WireCodec.encode(WireCodec.playerVolumeCommandEnvelope(command, 2L))
        assertEquals(command, (WireCodec.decode(encodedCommand) as WireMessage.Known).payload)
        assertFalse(command.toString().contains("vol-1"))
        assertFalse(command.toString().contains("gen-1"))
        assertTrue(encodedCommand.toByteArray(Charsets.UTF_8).size <= PlayerRemoteLimits.MAX_COMMAND_BODY_UTF8_BYTES + 128)
        for (bad in listOf(
            command.copy(id = ""),
            command.copy(playerGen = "bad gen"),
            command.copy(level = -1),
            command.copy(level = PlayerRemoteLimits.MAX_VOLUME_LEVEL + 1),
        )) {
            assertThrowsWireFormat { WireCodec.playerVolumeCommandEnvelope(bad, 2L) }
        }
    }

}
