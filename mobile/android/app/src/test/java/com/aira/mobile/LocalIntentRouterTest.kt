package com.aira.mobile

import com.aira.mobile.brain.LocalIntent
import com.aira.mobile.brain.LocalIntentRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalIntentRouterTest {
    @Test
    fun routesBasicSystemCommands() {
        assertEquals(LocalIntent.Ack, LocalIntentRouter.route("Okay."))
        assertEquals(LocalIntent.Flashlight(true), LocalIntentRouter.route("Hey AIRA, turn on flashlight"))
        assertEquals(LocalIntent.Flashlight(false), LocalIntentRouter.route("torch off"))
        assertEquals(LocalIntent.Volume("up"), LocalIntentRouter.route("volume up"))
        assertEquals(LocalIntent.DeviceVitals, LocalIntentRouter.route("check battery"))
        assertEquals(LocalIntent.Scroll("down"), LocalIntentRouter.route("scroll down"))
        assertEquals(LocalIntent.GlobalNav("back"), LocalIntentRouter.route("go back"))
    }

    @Test
    fun routesAlarmsTimersCallsAndMessaging() {
        assertEquals(LocalIntent.SetAlarm(7, 30, "Wake up"), LocalIntentRouter.route("set alarm for 7:30 am named Wake up"))
        assertEquals(LocalIntent.SetTimer(300, "AIRA Timer"), LocalIntentRouter.route("set timer for 5 minutes"))
        assertEquals(LocalIntent.CallNumber("+919876543210"), LocalIntentRouter.route("call +91 9876543210"))
        assertEquals(
            LocalIntent.SendWhatsApp("+919876543210", "on my way"),
            LocalIntentRouter.route("send whatsapp to +919876543210 saying on my way")
        )
    }

    @Test
    fun routesAppsWebAndAccessibility() {
        assertEquals(LocalIntent.OpenApp("YouTube"), LocalIntentRouter.route("open YouTube"))
        val yt = LocalIntentRouter.route("search on youtube for lo-fi beats")
        assertTrue(yt is LocalIntent.OpenUrl && yt.url.contains("youtube.com/results?search_query="))
        assertEquals(LocalIntent.TapText("Skip Ad"), LocalIntentRouter.route("tap on the Skip Ad"))
        assertTrue(LocalIntentRouter.route("what's on my screen?") is LocalIntent.InspectScreen)
        assertNull(LocalIntentRouter.route("explain quantum entanglement in simple terms"))
    }
}
