package com.lagradost.cloudstream3.tvlink

import com.lagradost.cloudstream3.tvlink.handoff.HandoffFailure
import com.lagradost.cloudstream3.tvlink.handoff.HandoffText
import com.lagradost.cloudstream3.tvlink.handoff.HandoffUiState
import com.lagradost.cloudstream3.tvlink.handoff.DroppedSource
import com.lagradost.cloudstream3.tvlink.handoff.TvHandoffStatus
import com.lagradost.cloudstream3.tvlink.handoff.TvPicker
import com.lagradost.cloudstream3.tvlink.handoff.TvTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffUiTextTest {
    private fun prompt(role: BindingConsentRole) =
        BindingConsentPrompt("req-1", "Alex", "Living Room TV", "Family", role)

    @Test
    fun binding_consent_ui_text_matches_exact_phone_tv_words() {
        val expected = "Play as Alex on Living Room TV, profile Family?"
        assertEquals(expected, prompt(BindingConsentRole.PHONE).text)
        assertEquals(expected, prompt(BindingConsentRole.TV).text)
        assertEquals(expected, BindingConsentText.prompt("Alex", "Living Room TV", "Family"))
        assertEquals(listOf("Allow", "Cancel"), bindingConsentControls(BindingConsentRole.PHONE).map { it.label })
        assertEquals(listOf("OK", "Cancel"), bindingConsentControls(BindingConsentRole.TV).map { it.label })
        assertEquals("Profile binding declined", BindingConsentText.DECLINED)
        assertEquals("PIN-locked profiles aren't supported", BindingConsentText.PIN_LOCKED)
        assertEquals("Profile consent timed out", BindingConsentText.TIMED_OUT)
        assertEquals("Sending to Living Room TV...", BindingConsentText.sending("Living Room TV"))
    }

    @Test
    fun tv_consent_ok_has_initial_dpad_focus_and_cancel_reachable() {
        val tv = bindingConsentControls(BindingConsentRole.TV)
        // OK first and initially focused; Cancel is the next DPAD target, so one press activates OK.
        assertEquals("allow", tv.first().id)
        assertTrue(tv.first().initialFocus)
        assertEquals(1, tv.count { it.initialFocus })
        assertEquals("cancel", tv[1].id)
        assertFalse(tv[1].initialFocus)
        // Phone is touch: no forced focus.
        assertTrue(bindingConsentControls(BindingConsentRole.PHONE).none { it.initialFocus })
    }

    @Test
    fun names_are_cleaned_bounded_and_prompt_does_not_leak_in_diagnostics() {
        val spoof = "A\u202Elex\u0000"
        assertEquals("Alex", BindingConsentText.clean(spoof, "Profile"))
        assertEquals("Profile", BindingConsentText.clean(" \u200B ", "Profile"))
        assertEquals(BindingConsentText.MAX_NAME_CHARS, BindingConsentText.clean("x".repeat(500), "Profile").length)
        val p = prompt(BindingConsentRole.TV)
        assertFalse(p.toString().contains("req-1"))
        assertFalse(p.toString().contains("Alex"))
        val withPhone = BindingConsentPrompt(
            "req-2", "Alex", "Living Room TV", "Family", BindingConsentRole.TV,
            phoneName = "Pixel\u202E 9\u0000",
        )
        assertEquals("Pixel 9", withPhone.phoneName)
        assertEquals("Play as Alex on Living Room TV, profile Family?", withPhone.text)
        assertFalse(withPhone.toString().contains("Pixel"))
        val withoutPhone = prompt(BindingConsentRole.TV)
        assertEquals("", withoutPhone.phoneName)
    }

    @Test
    fun handoff_ui_text_matches_phone_and_tv_copy_exactly() {
        assertEquals("Sending to Living Room TV...", HandoffText.sending("Living Room TV"))
        assertEquals("Playing on Living Room TV", HandoffText.playing("Living Room TV"))
        assertEquals("Can't play on Living Room TV", HandoffText.headline("Living Room TV"))
        assertEquals("Send to TV", HandoffText.PICKER_TITLE)
        assertEquals("TV isn't ready", HandoffText.reason(HandoffFailure.NOT_READY))
        assertEquals("PIN-locked profiles aren't supported", HandoffText.reason(HandoffFailure.PROFILE_LOCKED))
        assertEquals("PIN-locked profiles aren't supported", HandoffText.reason(HandoffFailure.PHONE_PROFILE_LOCKED))
        assertEquals("Switch TV profile to Family", HandoffText.reason(HandoffFailure.PROFILE_MISMATCH, "Family"))
        assertEquals("Switch the TV profile", HandoffText.reason(HandoffFailure.PROFILE_MISMATCH, null))
        assertEquals("Switch the TV profile", HandoffText.reason(HandoffFailure.PROFILE_MISMATCH, "  "))
        assertEquals("The TV cannot play this type of source yet", HandoffText.reason(HandoffFailure.UNSUPPORTED))
        assertEquals("TV is busy", HandoffText.reason(HandoffFailure.BUSY))
        assertEquals("TV disconnected \u2014 play here?", HandoffText.reason(HandoffFailure.DISCONNECTED))
        assertEquals("TV didn't answer", HandoffText.reason(HandoffFailure.TIMEOUT))
        assertEquals("Profile consent timed out", HandoffText.reason(HandoffFailure.CONSENT_TIMEOUT))
        assertEquals("No streams found for this title", HandoffText.reason(HandoffFailure.NO_LINKS))

        // Card lines: headline then exactly one reason; no per-source drop note.
        val drops = listOf(DroppedSource("SourceA", 2))
        assertEquals(
            listOf("Playing on Living Room TV"),
            handoffCardText(TvHandoffStatus.Playing("Living Room TV", drops))!!.lines,
        )
        // Once the phone media bar shows playback, the success card is redundant.
        assertEquals(
            null,
            handoffCardText(
                TvHandoffStatus.Playing("Living Room TV", drops),
                mediaBarShowsPlayback = true,
            ),
        )
        // Other status/failure cards stay visible above the bar.
        assertEquals(
            listOf("Sending to Living Room TV..."),
            handoffCardText(
                TvHandoffStatus.Sending("Living Room TV", drops),
                mediaBarShowsPlayback = true,
            )!!.lines,
        )
        assertEquals(
            listOf("Can't play on Living Room TV", "TV is busy"),
            handoffCardText(
                TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.BUSY),
                mediaBarShowsPlayback = true,
            )!!.lines,
        )
        assertEquals(
            listOf("Sending to Living Room TV..."),
            handoffCardText(TvHandoffStatus.Sending("Living Room TV", drops))!!.lines,
        )
        val cant = handoffCardText(
            TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.BUSY),
        )!!
        assertEquals(listOf("Can't play on Living Room TV", "TV is busy"), cant.lines)
        assertFalse(cant.canPlayHere)
        assertTrue(
            handoffCardText(TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.DISCONNECTED, canPlayHere = true))!!
                .canPlayHere,
        )
        assertEquals(listOf("Profile binding declined"), handoffCardText(TvHandoffStatus.Declined)!!.lines)
        assertEquals(null, handoffCardText(TvHandoffStatus.Idle))

        // Connecting copy is exact, sanitized/bounded, and connect failure keeps exact copy.
        assertEquals("Connecting to Living Room TV...", HandoffText.connecting("Living Room TV"))
        assertEquals(
            listOf("Connecting to Living Room TV..."),
            handoffCardText(TvHandoffStatus.Sending("Living Room TV"), connecting = "Living Room TV")!!.lines,
        )
        val rawTv = "  Living Room TV \n\u202E"
        assertEquals("Living Room TV", HandoffText.safeTvName(rawTv))
        assertFalse(HandoffText.connecting(rawTv).contains("\n"))
        assertFalse(HandoffText.connecting(rawTv).contains("\u202E"))
        assertEquals(64, HandoffText.safeTvName("T".repeat(200)).length)
        assertEquals(
            "Can't reach Living Room TV. Open CloudStream on the TV and try again",
            HandoffText.reason(HandoffFailure.CONNECT_FAILED, " Living Room TV\n"),
        )
    }
    @Test
    fun handoff_card_sits_above_the_full_media_bar_including_countdown_row() {
        val hostBottom = 2_400
        val safeBottom = 48
        val basePadding = 36
        val gap = 24
        val barTopWithoutRow = 2_200
        val barTopWithCountdownRow = 2_050 // row adds height, pushing the bar top up

        val before = HandoffCardPlacement.extraBottomPaddingPx(
            hostBottomPx = hostBottom,
            barTopPx = barTopWithoutRow,
            safeBottomPx = safeBottom,
            basePaddingPx = basePadding,
            gapPx = gap,
        )
        val after = HandoffCardPlacement.extraBottomPaddingPx(
            hostBottomPx = hostBottom,
            barTopPx = barTopWithCountdownRow,
            safeBottomPx = safeBottom,
            basePaddingPx = basePadding,
            gapPx = gap,
        )
        assertEquals(150, after - before)
        assertEquals(
            barTopWithCountdownRow - gap,
            hostBottom - (safeBottom + basePadding + after),
        )
        // No bar / card lower than top: default safe placement.
        assertEquals(
            0,
            HandoffCardPlacement.extraBottomPaddingPx(
                hostBottomPx = hostBottom,
                barTopPx = null,
                safeBottomPx = safeBottom,
                basePaddingPx = basePadding,
                gapPx = gap,
            ),
        )
    }

    @Test
    fun no_tv_link_card_over_local_player_except_local_send_failure() {
        val playing = HandoffUiState(
            status = TvHandoffStatus.Playing("Living Room TV"),
            startedInLocalPlayer = true,
        )
        val sending = HandoffUiState(
            status = TvHandoffStatus.Sending("Living Room TV"),
            startedInLocalPlayer = true,
        )
        val failureLocal = HandoffUiState(
            status = TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.BUSY),
            startedInLocalPlayer = true,
        )
        val failureOther = HandoffUiState(
            status = TvHandoffStatus.CantPlay("Living Room TV", HandoffFailure.BUSY),
            startedInLocalPlayer = false,
        )
        val picker = HandoffUiState(
            picker = TvPicker(listOf(com.lagradost.cloudstream3.tvlink.handoff.TvTarget("p", "Living Room TV", true, true))),
            startedInLocalPlayer = true,
        )
        assertTrue(handoffOverlayVisible(playing, localPlayerOpen = false))
        assertFalse("success hidden over local player", handoffOverlayVisible(playing, localPlayerOpen = true))
        assertFalse("sending hidden over local player", handoffOverlayVisible(sending, localPlayerOpen = true))
        assertFalse("picker hidden over local player", handoffOverlayVisible(picker, localPlayerOpen = true))
        assertFalse("older failure hidden over local player", handoffOverlayVisible(failureOther, localPlayerOpen = true))
        assertTrue("failure of a send started locally stays", handoffOverlayVisible(failureLocal, localPlayerOpen = true))
        assertTrue(handoffOverlayVisible(failureOther, localPlayerOpen = false))
    }

}
