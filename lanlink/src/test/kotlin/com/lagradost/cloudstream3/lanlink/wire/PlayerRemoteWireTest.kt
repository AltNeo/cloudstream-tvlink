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
    fun snapshots_reject_urls_controls_and_oversized_or_duplicate_fields() {
        for (bad in listOf(
            snapshot.copy(title = "https://media.example/secret"),
            snapshot.copy(title = "www.example.com/show"),
            snapshot.copy(title = "https://media.example/x\nnext"),
            snapshot.copy(episodeLabel = "a\u0000b"),
            snapshot.copy(episodeLabel = "x".repeat(257)),
            snapshot.copy(tvName = "https://tv.example/room"),
            snapshot.copy(capabilities = List(9) { "cap$it" }),
            snapshot.copy(capabilities = listOf("playPause", "playPause")),
            snapshot.copy(capabilities = listOf("bad capability")),
            snapshot.copy(playerGen = "gen 1"),
            snapshot.copy(seq = -1L),
            snapshot.copy(positionMs = -1L),
            snapshot.copy(durationMs = PlayerRemoteLimits.MAX_POSITION_MS + 1L),
        )) {
            assertThrowsWireFormat { WireCodec.playerSnapshotEnvelope(bad, 1L) }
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
    fun commands_require_explicit_action_and_seek_argument() {
        val validSeek = PlayerCommand("cmd-seek", "gen-1", PlayerAction.seekTo, 300_000L)
        val decoded = WireCodec.decode(WireCodec.encode(WireCodec.playerCommandEnvelope(validSeek, 1L)))
        assertEquals(validSeek, (decoded as WireMessage.Known).payload)

        for (bad in listOf(
            PlayerCommand("cmd-1", "gen-1", PlayerAction.play, 0L),
            PlayerCommand("cmd-1", "gen-1", PlayerAction.pause, 1L),
            PlayerCommand("cmd-1", "gen-1", PlayerAction.seekTo, null),
            PlayerCommand("cmd-1", "gen-1", PlayerAction.seekTo, -1L),
            PlayerCommand("", "gen-1", PlayerAction.pause),
            PlayerCommand("cmd 1", "gen-1", PlayerAction.pause),
            PlayerCommand("cmd-1", "gen 1", PlayerAction.pause),
        )) {
            assertThrowsWireFormat { WireCodec.playerCommandEnvelope(bad, 1L) }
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

    private fun assertThrowsWireFormat(block: () -> Unit) {
        try {
            block()
            throw AssertionError("expected malformed player wire data to be rejected")
        } catch (_: IllegalArgumentException) {
            assertTrue(true)
        }
    }
}
