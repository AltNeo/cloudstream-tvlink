package com.lagradost.cloudstream3.tvlink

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
    }
}
