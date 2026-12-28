# AIRA Personal Assistant

AIRA is a local-first Windows desktop assistant. Its desktop app is built with PySide6; validated app, file, and document actions remain local and use registered tools. General local conversation requires the optional llama.cpp runtime and a GGUF model. Cloud chat is optional and asks before each request.

## Install and run

Use 64-bit Python 3.12 on Windows 10/11. From PowerShell in this folder:

```powershell
py -3.12 -m venv .venv
.\.venv\Scripts\Activate.ps1
python -m pip install --upgrade pip
python -m pip install -e .
python main.py
```

The base install uses Qt Essentials rather than the full PySide6 bundle, PyMuPDF, and python-docx. It avoids Qt WebEngine/PDF add-ons and speech runtimes. Install optional features only when needed:

```powershell
python -m pip install -e ".[voice,secrets]"  # English speech and credential store
python -m pip install -e ".[wake]"          # optional wake inference runtime
```

If Python 3.12 is not installed, install it from [python.org](https://www.python.org/downloads/windows/) and retry. The project also imports under Python 3.14, but native voice package support should be checked before choosing that runtime. `requirements-core-win.lock` lists minimal runtime versions; `requirements-win.lock` captures the larger development and voice environment used for verification.

## Set up the local language model

1. In **Settings**, choose **Download Qwen 0.8B** (about 563 MB). AIRA asks before downloading and verifies the pinned SHA-256 before keeping the GGUF under `%LOCALAPPDATA%\AIRA\models`.
2. Download the Windows CPU build of `llama-server.exe` from the [official llama.cpp releases](https://github.com/ggml-org/llama.cpp/releases). Extract it somewhere stable and select it in Settings.
3. Select the downloaded GGUF and ask AIRA a question that needs local language-model reasoning. AIRA starts the server on demand, bound to `127.0.0.1`, with two CPU threads. It keeps the model warm for five idle minutes, then unloads it. The **Start local model** control remains available for manual warmup.
4. Common app, approved-file, document, preference, and simple Windows requests use the fast local tools without loading the language model. If the model is missing or cannot start, AIRA says so and does not claim a canned answer came from an LLM.

The 0.8B model is the only offered local model because it has the lowest disk and memory cost. It is a small assistant model, so answers can be limited. A brief English file-search probe worked; the 90% held-out English command gate and target-laptop performance gate have not been run. Model weights are licensed separately; review the [Qwen 0.8B model card](https://huggingface.co/Qwen/Qwen3.5-0.8B) before redistributing.

## Voice setup

- Install the `voice` extra above for developer runs. For standalone builds, `.\packaging\build_windows.ps1 -Voice` includes the English Whisper, Piper, and audio runtimes while keeping model files outside the application. `-Wake` additionally bundles openWakeWord inference dependencies; that option is larger and still needs compatible, validated local wake models.
- Select/download the English faster-whisper tiny.en model in **Settings** for manual voice input (about 75 MB). The transcript is editable before it is sent. Audio is held in memory and discarded, not stored as a recording.
- For wake standby, provide local ONNX models trained/configured for **both** “AYRA” and “Hey AYRA” (AY-rah); enable standby. AIRA shows the microphone state and the mute control stays visible. No custom phrase model ships with this source tree, so wake standby remains muted/setup-needed until both models are selected and validated. The wake engine's ONNX feature models are bundled in the optional Wake profile.
- For spoken answers, choose a local English Piper ONNX voice and enable speech. Voice/model licences are separate from the Piper engine; review them before redistribution.

## App, files, and documents

Refresh or register applications from the **Applications** page. File search, reads, empty-file creation, rename, moves, and undo stay inside folders explicitly approved in **Settings**. A direct user instruction authorizes reversible create, rename, and move operations; they are journaled and can be undone. Deletion moves files to the Windows Recycle Bin after a separate confirmation. Lock, sleep, restart, and shutdown also need a separate confirmation. PDF and DOCX text extraction is included; scanned-page OCR additionally needs the Tesseract executable and English language data installed on Windows.

## Optional cloud providers

Choose OpenRouter, NVIDIA NIM, Gemini, or a loopback-only self-hosted FreeLLMAPI endpoint in Settings. Enter the provider model ID and store its API key in the Windows credential store. FreeLLMAPI must run on this computer (`http://127.0.0.1:<port>/v1`); the provider that serves a routed request may vary. Use `ask cloud …` in the chat. Before sending, AIRA shows the selected provider, request text, and asks for approval. Declining sends no request. Provider terms, data handling, quotas, and charges apply and may change.

## Verify

```powershell
python -m unittest discover -s tests -v
```

The tests cover the backend policies and adapters. They do not establish model quality, wake-word false-activation rates, microphone performance, installer behavior, or release stability on the target laptop. AIRA v1 supports English only. Use **Settings → Diagnostics** to inspect installed dependencies, model paths, OCR, and local database integrity.

## Build a Windows app folder

Install the pinned development requirements, then run `.\packaging\build_windows.ps1` from PowerShell. This produces the core folder `dist\AIRA\AIRA.exe`. Add `-Voice` for an optional speech-enabled package or `-Wake` for speech plus wake inference engines. Keep each full folder together. Language, wake-phrase and voice weights remain external. Build a user-level installer with Inno Setup 6 using `.\packaging\build_installer.ps1 -Profile Core`, `Voice`, or `Wake`. Installer user data stays in `%LOCALAPPDATA%\AIRA` after uninstall. No AYRA/Hey AYRA phrase models ship; wake activation remains unavailable until locally trained models are installed and validated.

The packaged app includes [LICENSES.md](LICENSES.md). In particular, the current PDF extraction library is AGPL or commercial, and Piper TTS is GPL-3.0-or-later; the AIRA source license still needs a choice before redistribution.
