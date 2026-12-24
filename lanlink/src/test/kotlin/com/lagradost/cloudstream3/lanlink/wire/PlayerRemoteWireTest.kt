package com.lagradost.cloudstream3.lanlink.wire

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
}
