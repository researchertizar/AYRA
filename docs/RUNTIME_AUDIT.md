# AIRA runtime audit — historical snapshot

> Historical observation from 12 December 2026. This snapshot predates the PySide6 rebuild, local LLM, registered tools, English voice adapters, packaged profiles, and later tests. Use [IMPLEMENTATION_STATUS.md](IMPLEMENTATION_STATUS.md) for current implementation evidence. It is retained only as a record of the earlier prototype audit.

Date: 12 December 2026  
Target observed: this Windows desktop, using `C:\Users\Ahayas\AppData\Local\Programs\Python\Python314\python.exe`.

This audit records direct observations from the project folder, its configured local data folder, the installed Python environment, and the live AIRA window. It is intentionally separate from claims based on unit tests.

## Findings

### The application launches, but it is a text-command prototype

- A live window titled **AIRA · Local Assistant** was present as a Python process. It was minimized; it was restored from the Windows taskbar and inspected.
- The window displayed the Assistant, Applications, Files & documents, and Settings & privacy tabs. It showed **“Local only · tray integration unavailable.”**
- The chat displayed an earlier exchange where “open vlc” returned four ambiguous catalogue entries, including VLC normal and maintenance launch entries. The follow-up “just open it” was not resolved using conversation context; AIRA replied that it could not find that literal phrase in the catalogue.
- The Assistant implementation is a deterministic collection of string checks for phrases such as `open`, `find`, `read`, and `remember`. There is no local language model, general natural-language understanding, dialogue-state resolver, or multi-step autonomous planner in the active conversation path.
- The GUI is a basic Tkinter window. It is not the polished Jarvis-like interface described in the project vision.

### Models and optional runtime components

- No model-weight files (`.onnx`, `.bin`, `.gguf`, `.pt`, `.pth`, `.model`, `.tflite`) were present anywhere in the project folder.
- `%LOCALAPPDATA%\AIRA` contained `aira.sqlite3`; it did not contain `settings.json` or selected model paths.
- In the exact Python 3.14.5 interpreter used to launch AIRA, the following imports were unavailable: `faster_whisper`, `sounddevice`, `piper`, `openwakeword`, `onnxruntime`, `keyring`, and `pystray`.
- `tkinter`, `fitz` (PyMuPDF), and `pytesseract` were discoverable. However, `from docx import Document` fails: the interpreter has an obsolete `docx.py` package which imports the removed `exceptions` module, rather than a working `python-docx` install. `tesseract` is not on PATH. Thus DOCX extraction and OCR are not operational in this environment despite their code paths.
- Therefore live microphone capture, speech recognition, text-to-speech, continuous wake detection, OS credential storage, and tray operation are not operational in this environment. UI buttons and adapter code do not make these capabilities available without their dependencies and configured assets.

## Verification boundary

- The window launch and the text-command behavior above were observed directly.
- Automated backend tests previously reported 53 passed, 1 skipped. The skipped test required an optional DOCX dependency in the test environment. Those tests validate isolated code paths; they do not establish voice, model, desktop, UI-quality, or full-specification acceptance.
- No model inference, microphone recording, wake-word detection, speech playback, OCR against real scanned files, cloud request, installer, or target-laptop benchmark was verified.

## Conclusion

The current repository is not the AIRA personal assistant described in the specification. It is a small Tkinter prototype with a keyword-based text router and optional adapters that are not configured in the observed environment. The project must be treated as an incomplete rebuild, not a functioning Jarvis-like assistant.
