import tempfile
import unittest
from pathlib import Path

from aira.voice.stt import FasterWhisperRecognizer


class FakeSegment:
    def __init__(self, text):
        self.text = text
        self.start = 0.0
        self.end = 1.0


class FakeModel:
    def transcribe(self, audio, **kwargs):
        self.audio = audio
        self.kwargs = kwargs
        return [FakeSegment("English text")], type("Info", (), {"language": "en", "language_probability": 0.98})()


class VoiceAdapterTests(unittest.TestCase):
    def test_local_stt_pins_english_even_if_caller_requests_other_language(self):
        with tempfile.TemporaryDirectory() as folder:
            model_dir = Path(folder) / "whisper-small"
            model_dir.mkdir()
            model = FakeModel()
            recognizer = FasterWhisperRecognizer(model_dir, model_factory=lambda *_args, **_kwargs: model)
            result = recognizer.transcribe([0.1, 0.2], language_hint="ml")
        self.assertEqual(result.text, "English text")
        self.assertEqual(result.detected_language, "en")
        self.assertEqual(result.engine_id, "faster-whisper")
        self.assertIsNone(result.confidence)
        self.assertEqual(model.kwargs["language"], "en")
        self.assertEqual(recognizer.supported_languages(), {"en"})

    def test_missing_local_model_never_triggers_a_download(self):
        with tempfile.TemporaryDirectory() as folder:
            recognizer = FasterWhisperRecognizer(Path(folder) / "missing")
            with self.assertRaisesRegex(FileNotFoundError, "local model directory"):
                recognizer.load()


if __name__ == "__main__":
    unittest.main()
