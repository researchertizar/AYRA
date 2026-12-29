package com.aira.mobile

import com.aira.mobile.actions.ActionOutcome
import com.aira.mobile.brain.AgentActionParser
import com.aira.mobile.brain.ConversationContextTracker
import com.aira.mobile.brain.LocalIntent
import com.aira.mobile.brain.LocalIntentRouter
import com.aira.mobile.brain.SttCandidateRanker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationContinuityAndCloseTest {
    @Test
    fun failedStepsDoNotReplaceTheLastSuccessfulTarget() {
        val tracker = ConversationContextTracker()
        val opened = LocalIntent.OpenApp("Maps")
        val result = ActionOutcome.combine(listOf(
            ActionOutcome("Opening Maps", contextUpdates = listOf(opened)),
            ActionOutcome("App missing"),
            ActionOutcome("Torch unavailable", "LOCKED")
        ))
        result.contextUpdates.forEach(tracker::recordExecuted)
        assertEquals(listOf(opened), result.contextUpdates)
        assertEquals("Maps", tracker.snapshot().lastAppName)
    }

    @Test
    fun closesNamedAndCurrentAppsAndHandlesAliases() {
        assertEquals(LocalIntent.CloseApp("WhatsApp"), LocalIntentRouter.route("close whatsapp"))
        assertEquals(LocalIntent.CloseApp("Telegram"), LocalIntentRouter.route("exit telegram"))
        assertEquals(LocalIntent.CloseApp("YouTube"), LocalIntentRouter.route("quit yt"))
        assertEquals(LocalIntent.CloseApp("current"), LocalIntentRouter.route("close it"))
        assertEquals(LocalIntent.CloseApp("current"), LocalIntentRouter.route("close this app"))

        val parsed = AgentActionParser.parse("""Sure. <action>{"tool":"close_app","name":"WhatsApp"}</action>""")
        assertEquals(LocalIntent.CloseApp("WhatsApp"), parsed.action)
    }

    @Test
    fun resolvesPronounFollowUpsAndFlashlightVariations() {
        val tracker = ConversationContextTracker()

        // 1) Turn flashlight on -> "turn it off" turns flashlight off
        assertEquals(LocalIntent.Flashlight(true), LocalIntentRouter.route("lights on", tracker.snapshot()))
        tracker.recordExecuted(LocalIntent.Flashlight(true))
        assertEquals(LocalIntent.Flashlight(false), LocalIntentRouter.route("turn it off", tracker.snapshot()))
        assertEquals(LocalIntent.Flashlight(false), LocalIntentRouter.route("flashlight", tracker.snapshot()))
        tracker.recordExecuted(LocalIntent.Flashlight(false))

        // 2) Exact phrasing from user's Realme log: "Turn flashlight off"
        assertEquals(LocalIntent.Flashlight(false), LocalIntentRouter.route("Turn flashlight off", tracker.snapshot()))
        assertEquals(LocalIntent.Flashlight(true), LocalIntentRouter.route("ayrah flashlight", tracker.snapshot()))

        // 3) Open WhatsApp -> "close it" or "turn it off" closes WhatsApp!
        tracker.recordExecuted(LocalIntent.OpenApp("WhatsApp"))
        assertEquals(LocalIntent.CloseApp("WhatsApp"), LocalIntentRouter.route("close it", tracker.snapshot()))
        assertEquals(LocalIntent.CloseApp("WhatsApp"), LocalIntentRouter.route("turn it off", tracker.snapshot()))
    }

    @Test
    fun respondsInstantlyToGreetingsAndCreatorQuestions() {
        val tracker = ConversationContextTracker()
        val snap = tracker.snapshot(creatorName = "Ahayas")
        val greet = LocalIntentRouter.route("Hey", snap)
        assertTrue(greet is LocalIntent.ConversationalFastReply && greet.reply.contains("Ahayas"))
        val who = LocalIntentRouter.route("who am I?", snap)
        assertTrue(who is LocalIntent.ConversationalFastReply && who.reply.contains("Ahayas"))
    }

    @Test
    fun sttRankerPicksActionableCandidateAndRepairsHomophones() {
        val best = SttCandidateRanker.pickBestTranscript(
            listOf("close what's up", "close whatsapp")
        )
        assertEquals("close whatsapp", best)
        assertEquals("flashlight on", SttCandidateRanker.repairCommonMistakes("flight on"))
    }
}
