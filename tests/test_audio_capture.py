import time
import unittest
from unittest.mock import Mock

from aira.voice.audio_capture import AudioRecorder


class AudioCaptureTests(unittest.TestCase):
    def test_rejects_unbounded_or_invalid_recording_configuration(self):
        with self.assertRaises(ValueError):
            AudioRecorder(sample_rate=0)
        with self.assertRaises(ValueError):
            AudioRecorder(max_seconds=0)

    def test_frame_buffer_is_bounded_in_memory(self):
        recorder = AudioRecorder(sample_rate=10, max_seconds=1)
        recorder._append_frame(b"\0" * 24, frame_count=6)
        recorder._append_frame(b"\0" * 24, frame_count=6)
        self.assertEqual(recorder._sample_count, 10)
        self.assertEqual(sum(len(frame) for frame in recorder._frames), 40)
        self.assertTrue(recorder._truncated)

    def test_wake_turn_capture_ends_after_speech_followed_by_silence(self):
        import array

        completed = Mock()
        recorder = AudioRecorder(sample_rate=16_000, max_seconds=15, stop_on_silence=True,
                                 silence_seconds=0.5, min_speech_seconds=0.2, on_silence=completed)
        voiced = array.array("f", [0.08] * 4000)  # 0.25s voiced
        silent = array.array("f", [0.0] * 1600)
        recorder._on_audio(voiced, len(voiced), None, None)
        recorder._last_voice = time.monotonic() - 1.0
        recorder._on_audio(silent, len(silent), None, None)
        completed.assert_called_once_with()
        self.assertTrue(recorder._completion_sent)

    def test_transient_click_does_not_trigger_silence_and_fan_noise_adapts(self):
        import array

        completed = Mock()
        no_speech = Mock()
        recorder = AudioRecorder(
            sample_rate=16_000,
            max_seconds=15,
            stop_on_silence=True,
            silence_seconds=0.5,
            min_speech_seconds=0.3,
            no_speech_seconds=1.0,
            on_silence=completed,
            on_no_speech=no_speech,
        )
        recorder._capture_started = time.monotonic() - 2.0
        # 20ms click spike (320 samples) must be discarded, not trigger end-of-speech
        click = array.array("f", [0.04] * 320)
        recorder._on_audio(click, len(click), None, None)
        recorder._last_voice = time.monotonic() - 0.6
        silent = array.array("f", [0.001] * 1600)
        recorder._on_audio(silent, len(silent), None, None)
        completed.assert_not_called()
        # Next silent frame triggers no_speech cleanly once transient click was cleared
        recorder._on_audio(silent, len(silent), None, None)
        no_speech.assert_called_once_with()

    def test_tts_abbreviation_and_list_splitting(self):
        from aira.voice.tts import split_speech_chunks

        chunks = split_speech_chunks("Dr. Smith opened 1. Notepad and e.g. Calc. Ready now!")
        self.assertEqual(chunks, ["Dr. Smith opened 1. Notepad and e.g. Calc.", "Ready now!"])


if __name__ == "__main__":
    unittest.main()
