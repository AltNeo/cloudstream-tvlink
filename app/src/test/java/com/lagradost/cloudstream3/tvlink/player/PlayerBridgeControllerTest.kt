package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.lanlink.wire.PlayerAction
import com.lagradost.cloudstream3.lanlink.wire.PlayerCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerOption
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionCommand
import com.lagradost.cloudstream3.lanlink.wire.PlayerOptionGroup
import com.lagradost.cloudstream3.lanlink.wire.PlayerSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerBridgeControllerTest {
    private class FakeSource : PlayerRemoteSource {
        var key = "ep-1|The Salt Line|S1 E4"
        var title = "The Salt Line"
        var episode = "S1 E4"
        var playing = false
        var buffering = false
        var positionMs = 0L
        var durationMs = 300_000L
        var executeResult = true
        var onExecute: ((PlayerCommand) -> Unit)? = null
        val executed = ArrayList<PlayerCommand>()
        val executedOptions = ArrayList<PlayerOptionCommand>()
        var optionResult = true
        var optionLabel = "Source A"
        var executes = 0

        override fun displayKey(): String = key
        override fun buildSnapshot(playerGen: String, seq: Long, tvName: String): PlayerSnapshot =
            PlayerSnapshot(
                playerGen = playerGen,
                seq = seq,
                active = true,
                playing = playing,
                buffering = buffering,
                positionMs = positionMs,
                durationMs = durationMs,
                title = title,
                episodeLabel = episode,
                tvName = tvName,
                capabilities = listOf("playPause", "seek"),
                sourceOptions = listOf(PlayerOption(11L, optionLabel)),
                selectedSourceId = 11L,
            )

        override fun executePlayerCommand(command: PlayerCommand): Boolean {
            executed += command
            onExecute?.invoke(command)
            return executeResult
        }

        override fun executePlayerOptionCommand(command: PlayerOptionCommand): Boolean {
            executedOptions += command
            return optionResult
        }
    }

    private fun ids(vararg values: String): () -> String {
        val queue = ArrayDeque(values.toList())
        return { queue.removeFirst() }
    }

    @Test
    fun attach_emits_initial_snapshot_and_playing_samples_but_idle_does_not() {
        val source = FakeSource()
        val logs = ArrayList<String>()
        val controller = PlayerBridgeController(newId = ids("gen-1"), log = { logs += it })
        val attached = controller.attach(source, "Living Room TV")
        assertEquals("gen-1", attached.playerGen)
        assertEquals(0L, attached.seq)
        assertTrue(attached.active)
        assertFalse(attached.playing)
        assertEquals(listOf("playPause", "seek"), attached.capabilities)
        assertNull("unchanged paused state is not spammed", controller.sample())

        source.playing = true
        val playing1 = controller.sample()
        assertNotNull(playing1)
        assertEquals(1L, playing1!!.seq)
        assertTrue(playing1.playing)
        val playing2 = controller.sample()
        assertNotNull(playing2)
        assertEquals(2L, playing2!!.seq)

        source.playing = false
        val paused = controller.sample()
        assertNotNull(paused)
        assertEquals(3L, paused!!.seq)
        assertFalse(paused.playing)
        assertNull(controller.sample())
        assertTrue(logs.isEmpty())
    }

    @Test
    fun display_episode_change_rotates_generation_and_drops_old_commands() {
        val source = FakeSource()
        val controller = PlayerBridgeController(newId = ids("gen-1", "gen-2"), log = {})
        controller.attach(source, "Living Room TV")
        val oldPause = PlayerCommand("cmd-1", "gen-1", PlayerAction.pause)
        assertTrue(controller.executeCommand(oldPause) { true })
        assertEquals(1, source.executed.size)

        source.key = "ep-2|The Salt Line|S1 E5"
        source.episode = "S1 E5"
        val rotated = controller.sample()
        assertNotNull(rotated)
        assertEquals("gen-2", rotated!!.playerGen)
        assertEquals(0L, rotated.seq)
        assertEquals("S1 E5", rotated.episodeLabel)

        assertFalse(controller.executeCommand(PlayerCommand("cmd-2", "gen-1", PlayerAction.play)) { true })
        assertEquals(1, source.executed.size)
        assertTrue(controller.executeCommand(PlayerCommand("cmd-3", "gen-2", PlayerAction.play)) { true })
        assertEquals(2, source.executed.size)
    }

    @Test
    fun execute_checks_authorization_duplicates_invalid_and_reports_enums_only() {
        val source = FakeSource()
        val logs = ArrayList<String>()
        val controller = PlayerBridgeController(newId = ids("gen-1"), log = { logs += it })
        controller.attach(source, "Living Room TV")
        val pause = PlayerCommand("cmd-1", "gen-1", PlayerAction.pause)

        assertFalse(controller.executeCommand(pause) { false })
        assertTrue(source.executed.isEmpty())
        assertEquals(listOf("player-command drop reason=unauthorized"), logs)

        assertTrue(controller.executeCommand(pause) { true })
        assertEquals(1, source.executed.size)
        assertFalse(controller.executeCommand(pause) { true })
        assertEquals(1, source.executed.size)
        assertFalse(
            controller.executeCommand(PlayerCommand("cmd bad", "gen-1", PlayerAction.play)) { true },
        )
        assertFalse(
            controller.executeCommand(PlayerCommand("cmd-old", "gen-0", PlayerAction.play)) { true },
        )
        source.executeResult = false
        assertFalse(
            controller.executeCommand(PlayerCommand("cmd-fail", "gen-1", PlayerAction.play)) { true },
        )
        val text = logs.joinToString("\n")
        assertFalse(text.contains("cmd-1"))
        assertFalse(text.contains("gen-1"))
        assertFalse(text.contains("Living Room TV"))
        assertTrue(text.contains("duplicate_id"))
        assertTrue(text.contains("stale_generation"))
        assertTrue(text.contains("reason=invalid"))
        assertTrue(text.contains("action=pause result=ok"))
    }



    @Test
    fun option_command_auth_generation_duplicate_and_snapshot_state_change() {
        val source = FakeSource()
        val controller = PlayerBridgeController(newId = ids("gen-1", "gen-2"), log = {})
        controller.attach(source, "Living Room TV")
        val option = PlayerOptionCommand("opt-1", "gen-1", PlayerOptionGroup.source, 11L)
        assertFalse(controller.executeOptionCommand(option) { false })
        assertTrue(source.executedOptions.isEmpty())
        assertTrue(controller.executeOptionCommand(option) { true })
        assertEquals(listOf(option), source.executedOptions)
        assertFalse(controller.executeOptionCommand(option) { true })
        assertEquals(1, source.executedOptions.size)
        assertFalse(controller.executeOptionCommand(option.copy(id = "opt-old", playerGen = "gen-0")) { true })
        assertFalse(controller.executeOptionCommand(option.copy(id = "opt-bad", optionId = 0L)) { true })

        // New generation invalidates old option command immediately before gate.
        source.key = "ep-2|Show|E2"
        assertFalse(controller.executeOptionCommand(option.copy(id = "opt-stale", playerGen = "gen-1")) { true })
        assertTrue(controller.executeOptionCommand(option.copy(id = "opt-new", playerGen = "gen-2")) { true })

        // Option label/selected change counts as state for the next heartbeat sample.
        source.optionLabel = "Source B"
        val changed = controller.sample()
        assertNotNull(changed)
        assertEquals("Source B", changed!!.sourceOptions.single().label)
    }

    @Test
    fun execute_command_refreshes_generation_before_gate_after_reload_key_change() {
        val source = FakeSource()
        val controller = PlayerBridgeController(newId = ids("gen-1", "gen-2"), log = {})
        controller.attach(source, "Living Room TV")
        assertTrue(controller.executeCommand(PlayerCommand("cmd-1", "gen-1", PlayerAction.pause)) { true })
        assertEquals(1, source.executed.size)

        // Same episode/title/id but the underlying ExoPlayer identity changed (reload/source swap).
        source.key = "ep-1|The Salt Line|S1 E4|reloaded-player"
        assertFalse(controller.executeCommand(PlayerCommand("cmd-2", "gen-1", PlayerAction.play)) { true })
        assertEquals("old-generation command must not touch reloaded media", 1, source.executed.size)
        assertTrue(controller.executeCommand(PlayerCommand("cmd-3", "gen-2", PlayerAction.play)) { true })
        assertEquals(2, source.executed.size)
    }

    @Test
    fun refresh_generation_reports_snapshot_only_when_key_changed() {
        val source = FakeSource()
        val controller = PlayerBridgeController(newId = ids("gen-1", "gen-2"), log = {})
        controller.attach(source, "Living Room TV")
        assertNull(controller.refreshGeneration())
        source.key = "ep-2|The Salt Line|S1 E5"
        val refreshed = controller.refreshGeneration()
        assertNotNull(refreshed)
        assertEquals("gen-2", refreshed!!.playerGen)
        assertNull(controller.refreshGeneration())
    }


    @Test
    fun accepted_command_can_publish_immediate_post_action_snapshot_without_periodic_tick() {
        val source = FakeSource()
        source.playing = true
        source.positionMs = 12_000L
        val controller = PlayerBridgeController(newId = ids("gen-1"), log = {})
        controller.attach(source, "Living Room TV")
        source.onExecute = { command ->
            if (command.action == PlayerAction.pause) source.playing = false
            if (command.action == PlayerAction.seekTo) source.positionMs = command.arg ?: source.positionMs
        }
        assertTrue(controller.executeCommand(PlayerCommand("cmd-1", "gen-1", PlayerAction.pause)) { true })
        val immediate = controller.forceSnapshot()
        assertNotNull(immediate)
        assertEquals(1L, immediate!!.seq)
        assertFalse(immediate.playing)
    }

    @Test
    fun artwork_change_is_a_state_change_for_sampling() {
        val source = FakeSource()
        var art: String? = null
        val custom = object : PlayerRemoteSource {
            override fun displayKey(): String = "ep-1|Title|E1|player-1"
            override fun buildSnapshot(playerGen: String, seq: Long, tvName: String): PlayerSnapshot =
                PlayerSnapshot(
                    playerGen = playerGen,
                    seq = seq,
                    active = true,
                    playing = false,
                    positionMs = 1_000L,
                    durationMs = 300_000L,
                    title = "Title",
                    episodeLabel = "E1",
                    tvName = tvName,
                    capabilities = listOf("playPause", "seek"),
                    artworkBase64 = art,
                )
            override fun executePlayerCommand(command: PlayerCommand): Boolean = true
        }
        val controller = PlayerBridgeController(newId = ids("gen-1"), log = {})
        controller.attach(custom, "Living Room TV")
        assertNull(controller.sample())
        art = "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHhA6IywlKC4wNzY0KTA0NTQ0"
        val artSnapshot = controller.sample()
        assertNotNull(artSnapshot)
        assertEquals(1L, artSnapshot!!.seq)
        assertEquals(art, artSnapshot.artworkBase64)
        assertTrue(source.executed.isEmpty())
    }

    @Test
    fun detach_emits_inactive_snapshot_and_invalidates_commands() {
        val source = FakeSource()
        val controller = PlayerBridgeController(newId = ids("gen-1", "idle-gen"), log = {})
        controller.attach(source, "Living Room TV")
        val detached = controller.detach(source)
        assertNotNull(detached)
        assertEquals("gen-1", detached!!.playerGen)
        assertFalse(detached.active)
        assertEquals(1L, detached.seq)
        assertFalse(controller.executeCommand(PlayerCommand("cmd-1", "gen-1", PlayerAction.pause)) { true })
        assertNull(controller.sample())
        assertNull(controller.detach(source))

        val idle = controller.idleSnapshot()
        assertFalse(idle.active)
        assertEquals("idle-gen", idle.playerGen)
        assertEquals("Living Room TV", idle.tvName)
    }


    @Test
    fun generation_key_changes_for_same_episode_reload_identity_and_title() {
        val base = playerGenerationKey(itemId = 12, title = "The Salt Line", episode = "S1 E4", playerIdentity = 111)
        val reloaded = playerGenerationKey(itemId = 12, title = "The Salt Line", episode = "S1 E4", playerIdentity = 222)
        val retitled = playerGenerationKey(itemId = 12, title = "Other", episode = "S1 E4", playerIdentity = 111)
        assertTrue(base != reloaded)
        assertTrue(base != retitled)
    }

    @Test
    fun force_snapshot_always_advances_seq_for_session_attach() {
        val source = FakeSource()
        val controller = PlayerBridgeController(newId = ids("gen-1"), log = {})
        controller.attach(source, "Living Room TV")
        val forced = controller.forceSnapshot()
        assertNotNull(forced)
        assertEquals(1L, forced!!.seq)
        assertEquals("gen-1", forced.playerGen)
    }
}
