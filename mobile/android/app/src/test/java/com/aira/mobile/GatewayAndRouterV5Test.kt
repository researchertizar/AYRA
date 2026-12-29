package com.aira.mobile

import com.aira.mobile.brain.IntelligenceGateway
import com.aira.mobile.brain.LocalIntent
import com.aira.mobile.brain.LocalIntentRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayAndRouterV5Test {

    @Test
    fun `free only cloud gateway blocks paid openrouter routes and upgrades legacy model ids`() {
        // Legacy gpt-4o-mini auto-maps to free Llama 3.3 70B when freeOnly = true
        val resolvedOr = IntelligenceGateway.resolveSafeModelId("openrouter", "openai/gpt-4o-mini", freeOnly = true)
        assertTrue(resolvedOr.endsWith(":free"))
        assertTrue(IntelligenceGateway.isRouteFreeEligible("openrouter", resolvedOr, freeOnly = true))

        // Paid explicit route without :free is blocked by eligibility check
        assertFalse(IntelligenceGateway.isRouteFreeEligible("openrouter", "anthropic/claude-3.5-sonnet", freeOnly = true))

        // Groq approved free model passes
        val resolvedGroq = IntelligenceGateway.resolveSafeModelId("groq", "", freeOnly = true)
        assertEquals("llama-3.3-70b-versatile", resolvedGroq)
        assertTrue(IntelligenceGateway.isRouteFreeEligible("groq", resolvedGroq, freeOnly = true))
    }

    @Test
    fun `offline local intent router parses ringer duration connectivity brightness reminders and dynamic prayer rules`() {
        // 1. Ringer with temporary duration
        val vibrate1h = LocalIntentRouter.route("Put my phone on vibrate for 1 hour")
        assertTrue(vibrate1h is LocalIntent.SetRinger)
        assertEquals("vibrate", (vibrate1h as LocalIntent.SetRinger).mode)
        assertEquals(60, vibrate1h.durationMinutes)

        // 2. Display brightness
        val bright = LocalIntentRouter.route("Set brightness to 75%")
        assertTrue(bright is LocalIntent.SetBrightness)
        assertEquals(75, (bright as LocalIntent.SetBrightness).percent)

        // 3. Connectivity
        val wifiOff = LocalIntentRouter.route("Turn off Wi-Fi")
        assertTrue(wifiOff is LocalIntent.SetConnectivity)
        assertEquals("wifi", (wifiOff as LocalIntent.SetConnectivity).target)
        assertEquals(false, wifiOff.enabled)

        // 4. Relative persistent reminder
        val rem = LocalIntentRouter.route("Remind me in 15 minutes to check the stove")
        assertTrue(rem is LocalIntent.CreateReminder)
        assertEquals(900, (rem as LocalIntent.CreateReminder).delaySeconds)
        assertEquals("check the stove", rem.title)

        // 5. Dynamic prayer schedule query & daily Azaan automation rule
        val qPrayer = LocalIntentRouter.route("What are today's prayer times?")
        assertTrue(qPrayer is LocalIntent.QueryPrayerTimes)

        val fajrAuto = LocalIntentRouter.route("Wake me up 20 minutes before Fajr every day")
        assertTrue(fajrAuto is LocalIntent.ProposeAutomation)
        val draft = (fajrAuto as LocalIntent.ProposeAutomation).draft
        assertEquals("dynamic_prayer", draft.triggerKind)
        assertEquals("fajr", draft.prayerName)
        assertEquals(-20, draft.offsetMinutes)
    }
}
