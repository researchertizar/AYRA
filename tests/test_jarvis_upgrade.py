import json
import os
import tempfile
import threading
import unittest
from pathlib import Path

from aira.assistant import Assistant
from aira.config import Settings
from aira.nlu import DialogueContext, fuzzy_match_apps, is_closing_phrase, parse_natural_intent
from aira.skills import TimerManager, format_duration, get_system_vitals, parse_duration_seconds
from aira.store import Store
from aira.tools import AppEntry
from aira.voice.tts import PiperSynthesizer, split_speech_chunks


class JarvisUpgradeTests(unittest.TestCase):
    def test_nlu_natural_phrasings_vitals_timers_and_followups(self):
        ctx = DialogueContext(
            last_ambiguous_apps=["VLC Media Player", "VLC Reset"],
            last_search_results=["C:/docs/bio.md", "C:/docs/astro.txt"],
        )
        self.assertEqual(parse_natural_intent("it's too loud", ctx).kind, "windows_action")
        self.assertEqual(parse_natural_intent("turn it up a bit", ctx).arguments["action"], "volume_up")
        self.assertEqual(parse_natural_intent("stop talking", ctx).kind, "stop_speaking")
        self.assertEqual(parse_natural_intent("how's my laptop doing?", ctx).kind, "system_vitals")

        timer = parse_natural_intent("remind me in 5 minutes to stretch", ctx)
        self.assertEqual(timer.kind, "timer_set")
        self.assertEqual(timer.arguments["seconds"], 300)
        self.assertEqual(timer.arguments["label"], "stretch")

        pick = parse_natural_intent("open the first one", ctx)
        self.assertEqual(pick.kind, "launch_app")
        self.assertEqual(pick.arguments["query"], "VLC Media Player")

        read_second = parse_natural_intent("summarize the second one", ctx)
        self.assertEqual(read_second.kind, "document_followup")
        self.assertEqual(read_second.arguments["path"], "C:/docs/astro.txt")
        self.assertTrue(read_second.arguments["summarize"])

        self.assertTrue(is_closing_phrase("Thanks, bye!"))
        self.assertTrue(is_closing_phrase("that's all"))
        self.assertFalse(is_closing_phrase("open notepad"))

    def test_fuzzy_app_matching_tolerates_typos(self):
        apps = [AppEntry("Notepad", "notepad.exe"), AppEntry("Calculator", "calc.exe")]
        matched = fuzzy_match_apps("notpad", apps)
        self.assertEqual([a.name for a in matched], ["Notepad"])

    def test_timer_manager_and_system_vitals(self):
        self.assertEqual(parse_duration_seconds("1 hour 15 mins"), 4500)
        self.assertEqual(format_duration(4500), "1h 15m")
        vitals = get_system_vitals()
        self.assertTrue(vitals.summary())

        fired = threading.Event()
        seen: list[str] = []
        mgr = TimerManager(on_fire=lambda _tid, label: (seen.append(label), fired.set()))
        mgr.add(1, "Stretch")
        self.assertEqual(len(mgr.active()), 1)
        self.assertTrue(fired.wait(timeout=3.0))
        self.assertEqual(seen, ["Stretch"])
        mgr.cancel_all()

    def test_assistant_injects_preferences_and_supports_seamless_cloud_chat(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            store = Store(root / "aira.sqlite3")
            try:
                store.save_preference("Call me Captain")
                settings = Settings(approved_roots=[str(root)], cloud_consent_mode="seamless_chat")
                assistant = Assistant(settings, store)
                seen_payloads: list[dict] = []

                class _FakeCloud:
                    provider_id = "Google Gemini"

                    def complete(self, payload):
                        seen_payloads.append(dict(payload))
                        return "All systems nominal, Captain."

                assistant.cloud_provider = _FakeCloud()
                self.assertFalse(assistant.needs_local_model("How are stars formed?"))
                reply = assistant.ask("How are stars formed?")
                self.assertIn("Captain", reply)
                self.assertIn("Call me Captain", seen_payloads[0]["content"])
            finally:
                store.close()

    def test_streaming_tts_splits_sentences_and_honors_barge_in_stop(self):
        chunks = split_speech_chunks("First sentence. Second sentence! Third sentence?")
        self.assertEqual(chunks, ["First sentence.", "Second sentence!", "Third sentence?"])

        played: list[bytes] = []
        with tempfile.TemporaryDirectory() as folder:
            model = Path(folder) / "voice.onnx"
            model.write_bytes(b"onnx")
            Path(str(model) + ".json").write_text(json.dumps({"audio": {"sample_rate": 22050}}), encoding="utf-8")

            class _FakeVoice:
                class config:
                    sample_rate = 22050

                def synthesize(self, text):
                    class _Chunk:
                        audio_int16_bytes = text.encode("utf-8")
                    return [_Chunk()]

            synth = PiperSynthesizer(
                {"english": model},
                piper_voice_factory=lambda _p: _FakeVoice(),
                player=lambda audio: (played.append(audio.pcm), synth.stop()),
            )
            synth.speak_streaming("Sentence one. Sentence two. Sentence three.", "english")
            # Stopped immediately after sentence one (barge-in)
            self.assertEqual(len(played), 1)
            self.assertEqual(played[0], b"Sentence one.")

    def test_offscreen_jarvis_orb_and_hud_render(self):
        os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
        from PySide6.QtWidgets import QApplication

        from aira.ui.hud_overlay import JarvisHudOverlay
        from aira.ui.widgets import JarvisOrbWidget, TelemetryGaugePill, VoiceWaveformBar

        app = QApplication.instance() or QApplication([])
        orb = JarvisOrbWidget(size=78)
        for st in ("idle", "listening", "thinking", "speaking", "error"):
            orb.set_state(st)
            orb.set_audio_level(0.6)
            self.assertFalse(orb.grab().isNull())

        wave = VoiceWaveformBar()
        wave.set_mode("listening")
        wave.set_level(0.7)
        self.assertFalse(wave.grab().isNull())

        gauge = TelemetryGaugePill("RAM")
        gauge.set_metric(55, "3.4G free")
        self.assertFalse(gauge.grab().isNull())

        hud = JarvisHudOverlay()
        hud.set_visual_state("listening", "Live conversation · listening")
        hud.set_reply("All systems online.")
        self.assertFalse(hud.grab().isNull())
        hud.close()
        app.processEvents()

    def test_routing_precision_no_hijacks_and_no_history_duplication(self):
        # Everyday chat must not hijack into web search or vitals or file deletion
        self.assertIsNone(Assistant.online_query("How are you today?"))
        self.assertIsNone(Assistant.online_query("Explain electrical current in a resistor"))
        self.assertEqual(Assistant.online_query("search the web latest Mars news"), "latest Mars news")
        self.assertIsNone(Assistant.direct_action("delete all timers"))
        self.assertEqual(parse_natural_intent("delete all timers", DialogueContext()).kind, "timer_cancel")
        self.assertIsNone(parse_natural_intent("What is DDR5 RAM?", DialogueContext()))
        self.assertIsNone(parse_natural_intent("Remember to check battery before flight", DialogueContext()))
        self.assertTrue(is_closing_phrase("Hey AIRA, goodbye"))

        # Timer duration must not sum numbers inside reminder label
        t = parse_natural_intent("remind me in 5 minutes to run for 30 minutes", DialogueContext())
        self.assertIsNotNone(t)
        self.assertEqual(t.arguments["seconds"], 300)

        # Turn-1 seamless_chat must not duplicate active user prompt or leak local file search results
        with tempfile.TemporaryDirectory() as folder:
            store = Store(Path(folder) / "aira.sqlite3")
            try:
                settings = Settings(cloud_consent_mode="seamless_chat", cloud_provider="openrouter", cloud_model="openai/gpt-4o-mini")
                assistant = Assistant(settings, store)
                seen = []

                class _SpyCloud:
                    provider_id = "OpenRouter"

                    def complete(self, payload):
                        seen.append(payload["content"])
                        return "All clear."

                assistant.cloud_provider = _SpyCloud()
                store.add_message(assistant.conversation_id, "assistant", "Found:\nD:\\Thesis\\secret.pdf")
                assistant.ask("Hello world")
                self.assertNotIn("user: Hello world", seen[0])
                self.assertNotIn("D:\\Thesis\\secret.pdf", seen[0])

                # Polite prefix stripped on remember
                assistant.ask("Please remember that I prefer dark mode")
                prefs = [c for _, c, _, _ in store.preferences()]
                self.assertIn("I prefer dark mode", prefs)

                # Two-step planner rename to .bat blocked
                self.assertFalse(Assistant._is_safe_planner_step("filesystem.rename", {"path": "a.txt", "name": "a.bat"}))
            finally:
                store.close()


if __name__ == "__main__":
    unittest.main()
