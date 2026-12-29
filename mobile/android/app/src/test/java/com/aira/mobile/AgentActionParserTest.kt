package com.aira.mobile

import com.aira.mobile.brain.AgentActionParser
import com.aira.mobile.brain.LocalIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentActionParserTest {
    @Test
    fun stripsThinkTagsAndExtractsFlashlightAction() {
        val raw = """
            <think>The user wants light right now.</think>
            Turning on the torch.
            <action>{"tool":"flashlight","on":true}</action>
        """.trimIndent()

        val parsed = AgentActionParser.parse(raw)
        assertEquals("Turning on the torch.", parsed.spokenReply)
        assertEquals(LocalIntent.Flashlight(true), parsed.action)
    }

    @Test
    fun parsesWhatsAppAndFencedJsonActions() {
        val raw = """
            ```json
            {"tool":"whatsapp","target":"Rahul","message":"I am outside"}
            ```
            Drafting that message.
        """.trimIndent()

        val parsed = AgentActionParser.parse(raw)
        assertEquals("Drafting that message.", parsed.spokenReply)
        assertEquals(LocalIntent.SendWhatsApp("Rahul", "I am outside"), parsed.action)
    }

    @Test
    fun parsesPlainTextWithoutAction() {
        val raw = "<think>Simple answer</think>Gravity bends spacetime around mass."
        val parsed = AgentActionParser.parse(raw)
        assertEquals("Gravity bends spacetime around mass.", parsed.spokenReply)
        assertNull(parsed.action)
    }

    @Test
    fun parsesAlarmAndOpenSettings() {
        val alarm = AgentActionParser.parse("""<action>{"tool":"set_alarm","hour":6,"minute":45,"label":"Gym"}</action>""")
        assertEquals(LocalIntent.SetAlarm(6, 45, "Gym"), alarm.action)

        val wifi = AgentActionParser.parse("""<action>{"tool":"open_settings","panel":"wifi"}</action>""")
        assertTrue(wifi.action == LocalIntent.OpenSettings("wifi"))
    }
}
