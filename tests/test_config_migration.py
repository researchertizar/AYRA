import json
import tempfile
import unittest
from pathlib import Path

from aira.config import Settings


class ConfigMigrationTests(unittest.TestCase):
    def test_old_bilingual_config_migrates_to_english_only(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "settings.json"
            path.write_text(json.dumps({
                "speech_language": "ml",
                "tts_model_malayalam": "old-model.onnx",
                "approved_roots": [folder],
            }), encoding="utf-8")
            settings = Settings.load(path)
            self.assertEqual(settings.schema_version, 3)
            self.assertEqual(settings.speech_language, "en")
            self.assertEqual(settings.approved_roots, [folder])
            self.assertEqual(settings.wake_model_manifest, "")
            settings.save(path)
            saved = json.loads(path.read_text(encoding="utf-8"))
            self.assertNotIn("tts_model_malayalam", saved)
            self.assertEqual(saved["speech_language"], "en")

    def test_wrong_json_field_types_coerce_safely_without_startup_crash(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "settings.json"
            path.write_text(json.dumps({
                "cloud_provider": None,
                "local_llm_url": 123,
                "custom_apps": [None, {"name": 42, "target": None}, {"name": "Calc", "target": "calc.exe"}],
                "wake_word_enabled": "yes",
                "microphone_device": True,
            }), encoding="utf-8")
            settings = Settings.load(path)
            self.assertEqual(settings.cloud_provider, "openrouter")
            self.assertEqual(settings.local_llm_url, "http://127.0.0.1:8080/v1/chat/completions")
            self.assertEqual(settings.custom_apps, [{"name": "Calc", "target": "calc.exe"}])
            self.assertIsInstance(settings.wake_word_enabled, bool)
            self.assertIsNone(settings.microphone_device)


if __name__ == "__main__":
    unittest.main()
