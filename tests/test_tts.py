import json
import tempfile
import unittest
from pathlib import Path

from aira.voice.tts import PiperSynthesizer


class PiperTests(unittest.TestCase):
    def test_synthesizes_raw_audio_in_memory_from_selected_local_voice(self):
        with tempfile.TemporaryDirectory() as folder:
            model = Path(folder) / "voice.onnx"
            model.write_bytes(b"model")
            model.with_suffix(".onnx.json").write_text(json.dumps({"audio": {"sample_rate": 22050}}), encoding="utf-8")
            calls = []

            def runner(command, **kwargs):
                calls.append((command, kwargs))
                return type("Result", (), {"returncode": 0, "stdout": b"\x00\x00", "stderr": b""})()

            synth = PiperSynthesizer({"english": model}, executable="piper", runner=runner, piper_module=False)
            self.assertEqual(synth.supported_languages(), {"english"})
            audio = synth.synthesize("hello", "english")
        self.assertEqual(audio.sample_rate, 22050)
        self.assertEqual(audio.pcm, b"\x00\x00")
        self.assertTrue(calls[0][1]["input"].startswith(b"hello"))
        self.assertIn("--output-raw", calls[0][0])

    def test_frozen_path_synthesizes_in_process_without_relaunching_app(self):
        with tempfile.TemporaryDirectory() as folder:
            model = Path(folder) / "voice.onnx"
            model.write_bytes(b"model")
            model.with_suffix(".onnx.json").write_text(json.dumps({"audio": {"sample_rate": 22050}}), encoding="utf-8")

            class Chunk:
                audio_int16_bytes = b"\x00\x00\x01\x00"

            class Voice:
                config = type("Config", (), {"sample_rate": 22050})()
                def synthesize(self, text):
                    self.text = text
                    return [Chunk()]

            voices = []
            synth = PiperSynthesizer({"english": model}, piper_voice_factory=lambda path: voices.append(Voice()) or voices[-1])
            audio = synth.synthesize("hello AIRA", "english")

        self.assertEqual(audio.sample_rate, 22050)
        self.assertEqual(audio.pcm, b"\x00\x00\x01\x00")
        self.assertEqual(voices[0].text, "hello AIRA")

    def test_missing_voice_is_an_explicit_degraded_mode(self):
        synth = PiperSynthesizer({})
        with self.assertRaisesRegex(RuntimeError, "No local Piper voice"):
            synth.synthesize("hello", "english")

    def test_rejects_non_english_output(self):
        with self.assertRaisesRegex(ValueError, "English speech output only"):
            PiperSynthesizer({}).synthesize("hello", "malayalam")


if __name__ == "__main__":
    unittest.main()
