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
        assertEquals(LocalIntent.StopSpeaking, LocalIntentRouter.route("stop talking"))
        assertEquals(LocalIntent.Flashlight(true), LocalIntentRouter.route("Hey AIRA, turn on flashlight"))
        assertEquals(LocalIntent.Flashlight(false), LocalIntentRouter.route("torch off"))
        assertEquals(LocalIntent.Volume("max"), LocalIntentRouter.route("max volume"))
        assertEquals(LocalIntent.DeviceVitals, LocalIntentRouter.route("whats my battery"))
        assertEquals(LocalIntent.Scroll("down"), LocalIntentRouter.route("scroll down"))
        assertEquals(LocalIntent.GlobalNav("back"), LocalIntentRouter.route("go back"))
    }

    @Test
    fun routesAlarmsTimersCallsNamesAndMessaging() {
        assertEquals(LocalIntent.SetAlarm(7, 30, "Wake up"), LocalIntentRouter.route("set alarm for 7:30 am named Wake up"))
        assertEquals(LocalIntent.SetTimer(300, "AIRA Timer"), LocalIntentRouter.route("set timer for 5 minutes"))
        assertEquals(LocalIntent.CallNumber("+919876543210"), LocalIntentRouter.route("call +91 9876543210"))
        assertEquals(LocalIntent.CallNumber("Mom"), LocalIntentRouter.route("call Mom"))
        assertEquals(
            LocalIntent.SendWhatsApp("+919876543210", "on my way"),
            LocalIntentRouter.route("send whatsapp to +919876543210 saying on my way")
        )
        assertEquals(
            LocalIntent.SendWhatsApp("Rahul", "I am outside"),
            LocalIntentRouter.route("whatsapp Rahul saying I am outside")
        )
        assertEquals(
            LocalIntent.SendSms("Mom", "Reached safely"),
            LocalIntentRouter.route("text Mom that Reached safely")
        )
    }

    @Test
    fun routesSettingsCameraClipboardMemoryAndCompounds() {
        assertEquals(LocalIntent.OpenSettings("wifi"), LocalIntentRouter.route("open wifi settings"))
        assertEquals(LocalIntent.OpenSettings("bluetooth"), LocalIntentRouter.route("bluetooth"))
        assertEquals(LocalIntent.OpenCamera(false), LocalIntentRouter.route("open camera"))
        assertEquals(LocalIntent.OpenCamera(true), LocalIntentRouter.route("take a selfie"))
        assertEquals(LocalIntent.TakeScreenshot, LocalIntentRouter.route("take a screenshot"))
        assertEquals(LocalIntent.CopyClipboard("123456"), LocalIntentRouter.route("copy 123456 to clipboard"))
        assertEquals(LocalIntent.ReadClipboard, LocalIntentRouter.route("read clipboard"))
        assertEquals(LocalIntent.RememberNote("bike is in B2"), LocalIntentRouter.route("remember that bike is in B2"))
        assertEquals(LocalIntent.ListMemories, LocalIntentRouter.route("what do you remember"))
        assertEquals(LocalIntent.ClearMemories, LocalIntentRouter.route("forget everything"))

        val compound = LocalIntentRouter.route("turn on flashlight and open camera")
        assertTrue(compound is LocalIntent.MultiIntent)
        val steps = (compound as LocalIntent.MultiIntent).steps
        assertEquals(2, steps.size)
        assertEquals(LocalIntent.Flashlight(true), steps[0])
        assertEquals(LocalIntent.OpenCamera(false), steps[1])
    }

    @Test
    fun routesNaturalConversationalPhrasing() {
        assertEquals(LocalIntent.Flashlight(true), LocalIntentRouter.route("hey airaaa it's really dark in here"))
        assertEquals(LocalIntent.Flashlight(true), LocalIntentRouter.route("give me some light"))
        assertEquals(LocalIntent.Flashlight(false), LocalIntentRouter.route("kill the torch"))
        assertEquals(LocalIntent.DeviceVitals, LocalIntentRouter.route("how much battery is left?"))
        assertEquals(LocalIntent.Volume("up"), LocalIntentRouter.route("turn it up"))
        assertEquals(LocalIntent.Volume("down"), LocalIntentRouter.route("too loud"))
    }

    @Test
    fun routesAppsAliasesWebAndAccessibility() {
        assertEquals(LocalIntent.OpenApp("YouTube"), LocalIntentRouter.route("open yt"))
        assertEquals(LocalIntent.OpenApp("Instagram"), LocalIntentRouter.route("open insta"))
        val yt = LocalIntentRouter.route("search on youtube for lo-fi beats")
        assertTrue(yt is LocalIntent.OpenUrl && yt.url.contains("youtube.com/results?search_query="))
        assertEquals(LocalIntent.TapText("Skip Ad"), LocalIntentRouter.route("tap on the Skip Ad"))
        assertTrue(LocalIntentRouter.route("what's on my screen?") is LocalIntent.InspectScreen)
        assertNull(LocalIntentRouter.route("explain quantum entanglement in simple terms"))
    }
}
