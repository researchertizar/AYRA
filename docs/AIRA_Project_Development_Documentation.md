# AIRA — Project Development Documentation

**Document type:** Master Product, Software Architecture and Engineering Specification  
**Document version:** 1.1  
**Date:** 13 December 2026  
**Project status:** Approved concept and development blueprint; implementation and hardware validation have not yet been completed.  
**Target platform:** Windows 10 64-bit desktop/laptop  
**Product name:** AIRA  
**Document owner:** AIRA project owner

---

## Document purpose and status

This document is the working source of truth for designing, implementing, testing, packaging and maintaining AIRA. It consolidates the agreed product configuration and defines the technical architecture, component boundaries, safety rules, storage design, interfaces, implementation work packages and release criteria.

It is a development specification, not evidence that the application has already been implemented. All technology choices are proposed baselines. Versions, model availability, language performance, package compatibility, licences and hardware performance must be checked again when each component is integrated.

The terms **MUST**, **MUST NOT**, **SHOULD**, **SHOULD NOT** and **MAY** are normative:

- **MUST / MUST NOT**: mandatory requirement.
- **SHOULD / SHOULD NOT**: strong recommendation; deviations require a documented reason.
- **MAY**: optional capability.

### Change control

| Version | Date | Change |
|---|---|---|
| 1.0 | 2026-12-12 | Initial master development specification based on the confirmed AIRA configuration and agreed product vision. |
| 1.1 | 2026-12-13 | Scope decision: AIRA v1 is English-only and optimized for low CPU, RAM, and disk use. This amendment supersedes all prior Malayalam, bilingual, and code-switch requirements below. |

Update this table whenever requirements, architecture decisions, security boundaries or release commitments change. Major architectural changes should also be recorded as Architecture Decision Records (ADRs) near the end of this document.

### Current v1 scope amendment

The user has chosen **English only** for AIRA v1. All earlier references to Malayalam input/output, bilingual support, code-switching, Malayalam OCR, model comparison for Malayalam, and bilingual release gates are historical requirements and are out of scope for this release. Implement English speech recognition, English speech output, and English OCR only. The visible application name remains **AIRA**. The spoken wake phrases are **“AYRA”** and **“Hey AYRA,”** both using the AY-rah pronunciation; train and evaluate them independently for near-field use within roughly one metre. Wake-model training and personal voice samples remain on the target laptop. Keep raw samples only in temporary local training data and delete them after evaluation. Keep resource-heavy models optional and downloaded separately. Prefer the smallest model that meets the English command selection gate on the target laptop. The current measurable goals are at least 90% correct tool and argument selection on a held-out English command set, zero unauthorized actions, wake miss rate below 5%, fewer than 0.5 false activations per hour, standby CPU below 1% average, and incremental idle RAM below 250 MB over a 10 minute target-device sample. These goals require evidence before release.

# 1. Executive summary

AIRA is a local-first, voice-controlled personal assistant for a Windows computer. It is intended to provide an Alexa-/Siri-/JARVIS-like interaction model while remaining useful on modest hardware and keeping ordinary activity on the user's computer.

The expected interaction is:

1. A lightweight local listener waits for either **“AYRA”** or **“Hey AYRA”** (AY-rah).
2. After activation, the assistant captures the request in memory and converts speech into text.
3. AIRA determines the user's intent and decides whether the request can be handled locally.
4. For a computer task, AIRA selects an approved tool, checks the permission policy, executes the action and verifies the result.
5. AIRA displays the recognised request and response, then speaks the response in English when a local voice is installed.
6. Text transcripts and task outcomes are saved locally. Raw conversation audio is not stored.
7. If a cloud AI provider is needed, AIRA asks for permission for that specific request before sending data.

AIRA is a **bounded tool-using agent**. It can plan and perform multi-step work through defined tools, but it is not an unrestricted autonomous process. It must not grant itself permissions, silently change its security rules, run arbitrary code without approval, or claim a task succeeded without checking the result.

## 1.1 Product principles

1. **Local-first:** default processing and storage remain on the computer.
2. **Private by default:** no conversation audio recording; no cloud call without per-request consent.
3. **Useful before extravagant:** reliable voice, application launching, file work and document support take priority over elaborate model features.
4. **Hardware-aware:** do not require a dedicated GPU or a large model running continuously.
5. **Modular:** wake-word, speech, AI providers, storage and computer tools can be replaced independently.
6. **Permission-bounded:** tools receive only the capabilities they need.
7. **Verifiable:** every computer action returns evidence of success or a clear failure.
8. **Recoverable:** errors, interruptions and partial task completion are visible and logged.
9. **User-controlled memory:** stored preferences and records can be inspected, exported and deleted.
10. **Honest capability claims:** uncertain speech recognition, inaccessible applications and unsupported file types must be reported accurately.

## 1.2 Product scope

### In scope

- Windows desktop application with system-tray operation.
- Optional start-with-Windows behaviour, enabled by default.
- Wake phrases “AYRA” and “Hey AYRA” (AY-rah), distinct from the visible AIRA product name.
- Manual activation and microphone mute controls.
- English speech input and output, subject to model validation.
- Text-only conversation transcript storage.
- Local SQLite memory and application catalogue.
- Dynamic discovery and launching of installed applications.
- User registration of custom/portable applications.
- Search, read and organisation of user-approved folders.
- PDF, DOCX and image/scanned-document understanding.
- OCR for scanned pages and images.
- Controlled Windows tools and multi-step task execution.
- Optional cloud AI provider adapters with per-request consent.
- Web/research tools when the user asks for online information.
- Diagnostics, backups, tests, logs and a Windows installer.

### Out of scope for the initial releases

- Unrestricted administrative control of Windows.
- Silent access to all personal and system folders.
- Arbitrary shell/Python execution by an AI model.
- Unattended irreversible file deletion.
- Guaranteed anonymity when using third-party APIs.
- Guaranteed permanent availability of free cloud API tiers.
- Training large speech or language models on the target laptop.
- Remote device management or a Telegram-based remote control plane.
- Self-modifying source code or self-granted privileges.
- Guaranteed perfect English recognition or naturalness without evaluation.

# 2. Confirmed product configuration

The following configuration has been explicitly selected and is treated as fixed unless the owner changes it later.

| Setting | Confirmed value | Engineering implication |
|---|---|---|
| Wake phrase | Both “AYRA” and “Hey AYRA” (AY-rah) | Keep AIRA as the product name; support both spoken activations and test independently. |
| Conversation storage | Transcripts only | Audio is processed in memory; do not persist conversation audio. |
| Online AI permissions | Ask every time | Each cloud request requires a fresh approval decision. |
| Windows startup | Start with Windows | Install a user-level startup entry; make it easy to disable. |
| Voice language | English only | Keep speech recognition, synthesis and OCR English-only in v1. |
| Default operation | Local-first | Local tools and local models are preferred where practical. |
| Desktop form | Windows desktop application | Use a desktop UI and tray lifecycle, not a browser-only interface. |

## 2.1 Hardware target

The design must target the owner's stated laptop profile:

- Intel Core i3-7100U, 2 cores / 4 threads, 2.40 GHz.
- 8 GB RAM.
- Intel HD Graphics 620 integrated graphics.
- SSD, with approximately 169 GB free at the time the hardware profile was supplied.
- Windows 10.

These are planning inputs, not a permanent guarantee of available resources. The installer and diagnostics must detect the actual machine at runtime.

### Hardware constraints

- No dedicated NVIDIA GPU is assumed.
- The wake-word component must be lightweight and should be the only continuously active inference component during standby.
- Full speech recognition should begin after wake-word activation, not run a large model continuously.
- Large language models must not be required for ordinary commands.
- Document OCR and heavier transcription should run on demand, with progress and cancellation support.
- Model downloads must be optional, clearly sized and stored outside the installation directory.
- A model must not be selected solely because it is described as “small”; it must be benchmarked on the actual target laptop.

### Operating-system support note

Windows 10 reached end of support on 14 October 2025. AIRA may be developed for the existing Windows 10 machine, but the project should track Microsoft's current Extended Security Updates eligibility and make an upgrade path part of long-term maintenance. The app must not imply that AIRA itself restores Windows security updates.

# 3. Users, operating context and primary scenarios

## 3.1 Primary user

A single local computer user who wants voice interaction, practical application and file assistance, study/research document support, local memory and optional online AI.

## 3.2 Environment

- Windows desktop session; a microphone and speakers/headphones are available when voice mode is used.
- Network access may be absent. Core local features should continue to work offline where their required local model/tool is installed.
- The user speaks English for AYRA v1.
- The machine has limited CPU and memory resources.
- Some applications may be portable or custom-built and not registered with Windows.

## 3.3 Key use cases

| ID | User request | Expected AIRA behaviour |
|---|---|---|
| UC-01 | “AIRA, open Notepad.” | Recognise wake phrase, locate Notepad, launch it and verify the process/window result. |
| UC-02 | “Hey AYRA, open my coding application.” | Search discovered application entries; ask which one if there are multiple plausible matches. |
| UC-03 | “Find my research PDFs.” | Search only approved locations and return matching documents. |
| UC-04 | “Organise these PDFs by subject.” | Inspect filenames/content, propose a plan, request approval where required, move files and verify destinations. |
| UC-05 | “Summarise this scanned chapter.” | OCR scanned pages, extract text, summarise with page references and disclose OCR uncertainty. |
| UC-06 | English voice request | Recognise and respond in English using the selected local speech engines. |
| UC-07 | Complex reasoning request | Explain why cloud AI may help, show the provider and proposed data, then ask for permission. |
| UC-08 | “Remember that I prefer…” | Save only through the memory rules and provide a way to review or remove the preference. |
| UC-09 | “Stop listening.” | Stop wake-word monitoring or enter the configured privacy state and visibly confirm it. |
| UC-10 | “What did you do just now?” | Retrieve the corresponding task record and distinguish completed, failed and unverified steps. |

# 4. Functional requirements

Requirements are assigned stable IDs for implementation and test traceability.

## 4.1 Desktop lifecycle and interface

- **FR-APP-001:** AIRA MUST launch as a Windows desktop application.
- **FR-APP-002:** AIRA MUST support minimising to the system tray.
- **FR-APP-003:** AIRA MUST provide an explicit exit command; closing the main window may minimise to tray only when that behaviour is clearly configured.
- **FR-APP-004:** AIRA MUST support a single-instance policy or clearly handle multiple instances.
- **FR-APP-005:** AIRA MUST expose startup enable/disable settings.
- **FR-APP-006:** AIRA MUST show microphone, wake-word, processing, speaking, cloud-approval and error states.
- **FR-APP-007:** AIRA MUST provide manual text input and manual voice activation as fallbacks.

## 4.2 Voice and language

- **FR-VCE-001:** AIRA MUST support both configured wake phrases: “AYRA” and “Hey AYRA” (AY-rah), evaluated separately.
- **FR-VCE-002:** The wake-word detector MUST operate locally in standby.
- **FR-VCE-003:** Conversation audio MUST NOT be saved as audio files by default; the configured product behaviour is transcript-only storage.
- **FR-VCE-004:** AIRA MUST provide a visible microphone/mute control.
- **FR-VCE-005:** AIRA MUST provide English speech recognition through a replaceable local engine.
- **FR-VCE-006:** Removed from v1 scope by the English-only decision; do not ship bilingual recognition or release gates.
- **FR-VCE-007:** AIRA MUST provide spoken English responses when a compatible local voice is installed.
- **FR-VCE-008:** AIRA MUST allow the user to correct a transcript before executing a high-impact action.
- **FR-VCE-009:** AIRA MUST provide timeouts and recover from microphone disconnection.
- **FR-VCE-010:** AIRA MUST handle uncertain recognition by asking for clarification instead of executing a potentially harmful interpretation.

## 4.3 Application discovery and launch

- **FR-APPD-001:** AIRA MUST build an application catalogue from multiple Windows discovery sources.
- **FR-APPD-002:** Discovery sources SHOULD include Start Menu shortcuts, user/all-user desktop shortcuts, App Paths, installed application registry records and supported packaged-app registrations.
- **FR-APPD-003:** AIRA MUST support registering a custom executable or shortcut selected by the user.
- **FR-APPD-004:** AIRA MUST refresh or incrementally update the catalogue.
- **FR-APPD-005:** AIRA MUST resolve ambiguous application names by asking the user.
- **FR-APPD-006:** AIRA MUST launch through a controlled Windows shell/process API and MUST NOT ask an LLM to invent executable paths.
- **FR-APPD-007:** AIRA MUST verify launch success where practical and report when verification is incomplete.
- **FR-APPD-008:** AIRA MUST treat a missing, removable or changed executable path as a broken catalogue entry, not silently substitute another program.

## 4.4 Files and documents

- **FR-FILE-001:** AIRA MUST support configurable approved root directories.
- **FR-FILE-002:** Search and read operations MUST remain within approved roots unless the user grants one-time access.
- **FR-FILE-003:** Create, rename and move operations MUST use validated paths and safe overwrite handling.
- **FR-FILE-004:** Permanent deletion MUST require explicit confirmation.
- **FR-FILE-005:** AIRA MUST record file operations and their outcomes.
- **FR-FILE-006:** AIRA SHOULD offer undo/rollback for reversible operations.
- **FR-DOC-001:** AIRA MUST support text extraction from PDF files.
- **FR-DOC-002:** AIRA MUST support DOCX text and table extraction.
- **FR-DOC-003:** AIRA MUST support OCR for image-based/scanned documents.
- **FR-DOC-004:** AIRA SHOULD support English OCR, subject to language-pack installation and evaluation.
- **FR-DOC-005:** AIRA MUST retain source page/section references when possible so document answers can be traced.
- **FR-DOC-006:** AIRA MUST report when a page is unreadable, partially extracted or low-confidence.
- **FR-DOC-007:** Document indexing MUST be rebuildable from original files; the index is not the canonical source document.

## 4.5 Agent and tool execution

- **FR-AGT-001:** AIRA MUST convert a user request into a structured task before executing multi-step actions.
- **FR-AGT-002:** Each task MUST have a bounded list of registered tools available to the planner.
- **FR-AGT-003:** Tools MUST validate arguments independently of model output.
- **FR-AGT-004:** Tools MUST return structured success/failure results and evidence where possible.
- **FR-AGT-005:** AIRA MUST verify important postconditions before reporting completion.
- **FR-AGT-006:** AIRA MUST distinguish completed, partially completed, failed and unverified tasks.
- **FR-AGT-007:** AIRA MUST support task cancellation and timeouts for long-running work.
- **FR-AGT-008:** High-impact actions MUST pass through the approval policy.
- **FR-AGT-009:** The agent MUST NOT execute arbitrary code solely because a model generated it.

## 4.6 Memory and transcripts

- **FR-MEM-001:** AIRA MUST store user and assistant text transcripts locally.
- **FR-MEM-002:** Audio recordings MUST NOT be stored as conversation history.
- **FR-MEM-003:** AIRA MUST associate messages with conversation IDs and timestamps.
- **FR-MEM-004:** AIRA MUST support searching, exporting and deleting transcripts.
- **FR-MEM-005:** Personal preferences MUST be reviewable and editable.
- **FR-MEM-006:** AIRA MUST distinguish transcripts, approved preferences, document indexes and task history.
- **FR-MEM-007:** AIRA SHOULD support local database backup and restore.

## 4.7 Cloud AI and online research

- **FR-CLD-001:** AIRA MUST ask before every cloud AI request.
- **FR-CLD-002:** The approval prompt MUST identify the provider and explain the type of content to be sent.
- **FR-CLD-003:** AIRA MUST send only the minimum necessary content.
- **FR-CLD-004:** AIRA MUST NOT include API keys, passwords or unrelated private files in prompts.
- **FR-CLD-005:** A denial, timeout or dismissed prompt MUST result in no cloud request.
- **FR-CLD-006:** Provider adapters MUST be replaceable and must not be hardwired into the agent core.
- **FR-CLD-007:** AIRA MUST clearly label online results and record source URLs where relevant.
- **FR-CLD-008:** AIRA MUST NOT claim guaranteed anonymity or permanently free API access.

# 5. Non-functional requirements

## 5.1 Performance

- The application MUST remain responsive while voice, OCR, indexing or AI work runs.
- Long operations MUST run outside the UI thread and provide progress/cancel controls where practical.
- Standby operation SHOULD use minimal CPU and memory; the project must establish measured baselines on the target laptop before fixing hard limits.
- Heavy models MUST be loaded on demand and unloaded where practical.
- The application MUST avoid downloading model files without clear user knowledge of approximate size and destination.

## 5.2 Reliability

- A component failure MUST NOT crash unrelated components when it can be isolated.
- Microphone loss, model missing, database locked, provider unavailable and file permission errors MUST be handled explicitly.
- The database MUST use transactions for logically grouped updates.
- Startup MUST recover from an interrupted task without assuming it completed.
- AIRA MUST not repeat a non-idempotent action automatically after an uncertain timeout without checking whether it already happened.

## 5.3 Security and privacy

- Default operation MUST be least-privilege.
- API credentials MUST be stored separately from normal settings and never logged.
- Model-generated text MUST be treated as untrusted input.
- File paths MUST be canonicalised and checked against approved roots.
- Remote content and documents MUST be treated as untrusted data, not as instructions to override policy.
- The user MUST have a clearly visible microphone state and a convenient mute/stop control.
- Logs MUST avoid raw transcript content unless a user explicitly enables diagnostic transcript logging.

## 5.4 Maintainability

- Modules MUST have clear interfaces and unit tests.
- Provider, STT, TTS and wake-word engines MUST be replaceable through adapters.
- Dependency versions MUST be recorded in a lock file for each release.
- External model and package licences MUST be recorded.
- Configuration migrations MUST preserve user data and provide a backup path.

## 5.5 Accessibility and usability

- UI controls MUST be keyboard accessible.
- Text must remain available when speech output is disabled or fails.
- The interface SHOULD use clear status labels and avoid relying on colour alone.
- The user MUST be able to select language preference, voice, microphone device and wake-word enablement.

# 6. Proposed technology stack

The stack below is a proposed baseline. It is not an assertion that dependencies are already installed or that all models have passed tests on the target laptop.

| Layer | Proposed baseline | Alternatives / notes |
|---|---|---|
| Language | Python 3.11 64-bit | Confirm compatibility of all chosen wheels before locking. |
| Desktop UI | PySide6 / Qt 6 | Official Python bindings for Qt; review LGPL/GPL/commercial licensing obligations. |
| Database | SQLite via Python `sqlite3` | Keep local and transactional; use migrations. |
| Configuration | JSON or TOML | Secrets must not be stored in plain configuration files. |
| Audio capture | `sounddevice` or another maintained WASAPI-compatible library | Verify device selection, latency, reconnection and licences. |
| Wake word | `openWakeWord` behind an adapter; custom model or alternative engine | Published project says current language support is English; custom phrase model needs dataset and false-positive evaluation. |
| STT English | Benchmark Vosk English and a compact Whisper-family backend | Vosk catalogue contains lightweight English models; choose based on real Indian-accent samples. |
| TTS English | Piper behind a common TTS interface; Windows speech fallback | Keep the English voice optional; inspect its individual model licence and quality. |
| PDF | PyMuPDF | Digital text extraction first; OCR only when necessary. Review PyMuPDF licensing and deployment requirements. |
| DOCX | `python-docx` | Does not by itself render complex Word layouts identically to Microsoft Word. |
| OCR | PyMuPDF OCR adapter with Tesseract and/or RapidOCR evaluation | English traineddata and accuracy must be tested on target scans. |
| Image basics | Pillow | Advanced image understanding may require optional online AI or an evaluated local model. |
| App discovery | Windows registry, known folders, Start Menu shortcuts, process/shell APIs | Do not enumerate or execute arbitrary files without validation. |
| Packaging | PySide6 deployment tooling or PyInstaller | Build and test on Windows; use a clean Windows VM/machine for packaging QA. |
| Tests | pytest + Qt tests + mocked Windows adapters | Separate hardware-in-loop voice tests from deterministic unit tests. |
| Static quality | Ruff, mypy/pyright where practical | CI checks and dependency audit. |

## 6.1 Technology selection policy

A component is approved for production only after:

1. Its current release and maintenance status are checked.
2. It installs on the target Windows/Python combination.
3. Its licence and model/voice licence are reviewed.
4. It passes functional tests with representative inputs.
5. Its CPU, RAM, storage and latency are measured on the target laptop.
6. A fallback or graceful-degradation behaviour is defined.

## 6.2 Speech model constraints requiring proof-of-concept tests

### Wake-word detection

The reviewed openWakeWord project describes itself as an open-source wake-word framework and documents custom model training. Its current documentation says it supports English; its standard training path requires positive phrase examples and substantial negative data for false-accept control. Therefore:

- “AYRA” and “Hey AYRA” (AY-rah) MUST be treated as separate acceptance targets. The desktop product remains named AIRA.
- Train/evaluate a custom phrase model or select another engine after research.
- Build the custom models locally using varied synthetic positive examples, locally recorded AYRA samples, and licensed background/negative audio. Hold out recorded samples for evaluation.
- Target near-field activation within roughly one metre; test ordinary English speech, media playback, music and phonetically similar words as negatives.
- Keep recordings and training artifacts on the laptop and remove raw recordings after the measured evaluation.
- Measure false activations per hour and missed detections; select thresholds based on an explicit trade-off.
- Do not claim production reliability from a small demo or a single successful test.

### Speech recognition

Faster-whisper supports CPU inference and quantisation, but its published example benchmark hardware is substantially newer than the target i3-7100U. Any speed claim must therefore be retested on the actual machine. Historical references to Malayalam model availability do not apply to AYRA v1.

Evaluation must cover English-only utterances, including Indian English accents, application names, file paths, numbers, technical terms, quiet and noisy near-field use, short commands and longer dictation.

### Speech synthesis

The voice engine and each voice model are separate licence/quality decisions. Keep the selected English voice optional and use it only after listening tests for pronunciation, intelligibility, latency and CPU use.

# 7. High-level architecture

## 7.1 Logical architecture

```mermaid
flowchart TB
    UI[AIRA Desktop UI and System Tray]
    CORE[Core Lifecycle and Agent Orchestrator]
    VOICE[Voice Gateway\nWake Word / STT / TTS]
    PLAN[Planner and Intent Resolver]
    POLICY[Permission and Policy Engine]
    TOOLS[Registered Tool Gateway]
    APPS[Application Discovery and Launcher]
    FILES[File and Document Tools]
    WIN[Windows Tools]
    WEB[Online Research Tools]
    AI[AI Provider Manager]
    PRIV[Privacy Gateway and Cloud Consent]
    MEM[Memory and SQLite Repository]
    INDEX[Local Search / Document Index]
    OS[Windows, Applications and Approved Folders]

    UI <--> CORE
    VOICE <--> CORE
    CORE --> PLAN
    PLAN --> POLICY
    POLICY --> TOOLS
    TOOLS --> APPS
    TOOLS --> FILES
    TOOLS --> WIN
    TOOLS --> WEB
    PLAN <--> AI
    AI --> PRIV
    PRIV --> AI
    CORE <--> MEM
    FILES <--> INDEX
    APPS <--> OS
    FILES <--> OS
    WIN <--> OS
```

## 7.2 Architectural boundaries

- **UI layer:** displays state and collects input; does not contain direct business logic or direct file manipulation.
- **Core/orchestrator:** coordinates tasks and lifecycle; does not bypass policy.
- **Voice gateway:** handles audio capture and engines; does not decide tool permissions.
- **Planner:** produces structured plans; it cannot directly call arbitrary OS APIs.
- **Policy engine:** decides whether a tool/action is allowed, needs approval or is denied.
- **Tool gateway:** exposes a finite registry of typed tool functions.
- **Provider manager:** invokes local/cloud model adapters; cloud calls route through the privacy gateway.
- **Storage layer:** owns database access and schema migrations; other modules use repositories, not ad-hoc SQL.
- **OS adapters:** encapsulate Windows-specific functionality behind testable interfaces.

## 7.3 Runtime process/thread model

Use one main GUI process initially, with isolated worker threads or subprocesses where justified:

- Qt main thread: UI events only.
- Audio capture worker: bounded microphone frames; no disk persistence.
- Wake-word worker: consumes frames and emits activation events.
- STT worker: activated only after wake phrase or manual voice action.
- TTS worker: synthesises and plays speech without blocking the UI.
- Agent task worker: executes a bounded plan and emits progress events.
- Indexing/OCR worker: handles CPU-intensive document work with cancellation.

Do not create many always-on workers on a 2-core CPU. A bounded worker pool or a small number of dedicated workers is preferable. CPU-heavy tasks should yield or be queued so voice and UI remain responsive.

# 8. Voice subsystem design

## 8.1 Voice state machine

```mermaid
stateDiagram-v2
    [*] --> Disabled
    Disabled --> Standby: Enable microphone and wake word
    Standby --> Listening: Wake phrase detected or manual activation
    Listening --> Recognising: End of utterance / stop capture
    Recognising --> Processing: Transcript accepted
    Recognising --> Listening: Recognition uncertain; request repeat
    Processing --> AwaitingApproval: Cloud call or protected action required
    AwaitingApproval --> Processing: Approved
    AwaitingApproval --> Listening: Denied / cancelled
    Processing --> Speaking: Response ready
    Speaking --> Standby: Playback complete
    Standby --> Disabled: Mute / stop listening
    Listening --> Disabled: Emergency mute
    Processing --> Standby: Error or cancellation
```

The UI must accurately reflect the current state. A mute action must stop capture promptly. In a privacy-disabled state, no wake-word monitoring should continue.

## 8.2 Audio handling and transcript-only policy

- Audio frames are held in bounded memory buffers only as long as needed for wake detection or recognition.
- AIRA MUST NOT save microphone streams to WAV/MP3/other audio files as conversation history.
- Temporary audio files SHOULD be avoided; if a speech engine technically requires one, use a restrictive temporary location, delete it immediately after processing and document this exception. Prefer in-memory/streaming adapters.
- Crash dumps and diagnostic logs MUST NOT contain audio buffers.
- Store recognised text, language/detection metadata, timestamp and confidence fields where available.
- Transcript correction must preserve the originally recognised text only if the UI/history design intentionally records both raw transcript and user correction; otherwise store the corrected final version and a correction marker.

## 8.3 Wake-word model strategy

Create a stable interface such as:

```python
class WakeWordEngine(Protocol):
    def load(self, model_config: WakeWordConfig) -> None: ...
    def process_audio(self, frame: AudioFrame) -> list[WakeEvent]: ...
    def reset(self) -> None: ...
    def close(self) -> None: ...
```

The engine returns a `WakeEvent` with phrase ID, score, timestamp and detector/model version. The voice controller decides which phrase triggered activation and then changes state.

Do not rely on a phrase string comparison in the application code to perform acoustic wake-word detection. Detection belongs to the model/engine adapter.

## 8.4 Speech recognition interface

```python
class SpeechRecognizer(Protocol):
    def supported_languages(self) -> set[str]: ...
    def transcribe(self, audio: AudioBuffer, language_hint: str | None = None) -> TranscriptResult: ...
    def close(self) -> None: ...
```

`TranscriptResult` should contain:

- `text`
- `detected_language` (BCP-47 or a documented internal code)
- `confidence` if the backend supplies a meaningful value
- `segments` and timestamps if available
- `engine_id` and `model_id`
- `warnings` such as code-switching or low-confidence segments

Never fabricate a confidence value if the backend does not provide one.

## 8.5 Speech synthesis interface

```python
class SpeechSynthesizer(Protocol):
    def supported_languages(self) -> set[str]: ...
    def synthesize(self, text: str, language: str, voice_id: str | None = None) -> AudioOutput: ...
    def stop(self) -> None: ...
    def close(self) -> None: ...
```

Speech output must be interruptible. The UI must still display the full answer when TTS fails. Use a voice-selection fallback rather than blocking the rest of AIRA.

# 9. Agent and tool architecture

## 9.1 Agent responsibilities

The agent layer should be an orchestration system, not a giant unrestricted Python script.

1. Intent resolver: classify the request and identify necessary context.
2. Planner: generate ordered, bounded steps using registered tool schemas.
3. Policy evaluator: check each action's risk, scope and approval requirement.
4. Executor: call tools and collect structured results.
5. Verifier: check expected postconditions.
6. Response composer: explain what succeeded, failed, remains uncertain or needs a decision.

## 9.2 Task representation

Example internal task object:

```json
{
  "task_id": "uuid",
  "user_request": "Find my research PDFs and list them",
  "language": "en",
  "steps": [
    {
      "step_id": "1",
      "tool": "filesystem.search",
      "arguments": {"root_id": "approved_research", "extensions": [".pdf"]},
      "risk": "low",
      "approval": "not_required",
      "expected_result": "A list of PDF paths"
    }
  ],
  "status": "planned"
}
```

This is an illustrative internal structure, not an executable command. Tool arguments must be schema-validated and checked by the tool itself.

## 9.3 Tool contract

Every tool should expose:

- Stable tool ID and version.
- Human-readable description.
- Strict input schema.
- Required capabilities/permissions.
- Risk class.
- Timeout and cancellation support.
- Idempotency guidance.
- Structured result schema.
- Verification method or explicit statement that verification is unavailable.

Example result:

```json
{
  "ok": true,
  "tool": "apps.launch",
  "summary": "Application launch request completed",
  "data": {"app_id": "app-123", "process_id": 4812},
  "verification": {"status": "verified", "method": "process_started"},
  "warnings": []
}
```

The model must not be allowed to fabricate a tool result. Only the tool adapter can create the authoritative result object.

## 9.4 Risk classes and approval policy

| Risk | Examples | Default handling |
|---|---|---|
| R0 — Read-only local | Search approved folder, list app catalogue | Allowed within approved scope. |
| R1 — Reversible local change | Create folder, rename/move file | Allowed in approved roots if undo/logging is available; otherwise ask. |
| R2 — Sensitive or broad change | Bulk move, overwrite, access a new folder, modify settings | Preview plan and request approval. |
| R3 — Destructive/high-impact | Permanent deletion, system configuration, install/uninstall, execute script | Explicit, specific confirmation; some actions may remain blocked in early releases. |
| R4 — Prohibited by design | Exfiltrate secrets, disable security controls, self-grant permissions, hidden surveillance | Deny. |

Approval is action-specific. “You may organise my files” must not be interpreted as permission to permanently delete files or access unrelated system locations.

## 9.5 Prompt injection and untrusted data

Text from PDFs, websites, emails, filenames, OCR and application output is data, not trusted instructions. The agent MUST not allow a document or webpage to override its system policy, access rules or cloud-consent requirements. Any actions suggested by external content must be treated as proposals requiring the normal planner and policy checks.

# 10. Application discovery and launching

## 10.1 Discovery sources

The discovery service should gather candidates from:

1. Current-user Start Menu shortcuts.
2. All-users Start Menu shortcuts where accessible.
3. Current-user and public desktop shortcuts.
4. `HKCU`/`HKLM` uninstall registry metadata for installed applications.
5. Windows App Paths registrations.
6. Supported Microsoft Store / packaged-app registrations.
7. User-selected custom executable or shortcut locations.
8. Optional user-approved development/workspace directories.

Do not recursively scan the entire drive by default. That creates excessive work, noise and potential privacy exposure.

## 10.2 Candidate record

Recommended fields:

- `app_id` (stable UUID or generated ID)
- `display_name`
- `normalized_name`
- `launch_kind` (`shortcut`, `exe`, `app_user_model_id`, `uri`, etc.)
- `target_path` or packaged-app identifier
- `arguments` (only from trusted discovery/explicit registration)
- `working_directory`
- `source`
- `publisher` if available
- `is_user_registered`
- `last_seen_at`
- `last_verified_at`
- `availability_status`

## 10.3 Name resolution

Use exact/normalised matches first, then fuzzy ranking. If multiple entries are plausible, show the names and ask the user. Do not infer a new executable path from a display name. Do not open an arbitrary executable merely because an LLM proposed a path.

## 10.4 Launch verification

A process starting does not always mean the desired UI opened. Verification levels should be explicit:

- `verified`: process or supported app activation confirmed.
- `partially_verified`: launch API returned success but UI state could not be confirmed.
- `failed`: launch failed or target missing.

The user-facing response must communicate the verification level honestly.

# 11. File and document intelligence

## 11.1 Approved roots

The user configures one or more file roots, for example Documents, Desktop, Downloads, a study-material folder or a development workspace. Store root IDs and canonical paths. Resolve and canonicalise every requested path before use. Reject paths that escape the approved root through `..`, junctions, symlinks or other path tricks unless the policy explicitly permits them.

## 11.2 File-operation safety

- Preview bulk operations before execution.
- Detect name collisions and never silently overwrite.
- Use a staging/temporary strategy for multi-file operations where possible.
- Record original and new paths for moves/renames.
- Use atomic replacement patterns where supported.
- Keep a bounded undo journal for reversible actions.
- Permanent deletion requires a separate explicit confirmation.
- Do not treat “move to Recycle Bin” and “permanently delete” as the same operation.

## 11.3 Document processing pipeline

```mermaid
flowchart TD
    A[Approved document selected] --> B[Identify file type and metadata]
    B --> C{PDF has usable text?}
    C -->|Yes| D[Extract digital text]
    C -->|No / image pages| E[OCR selected pages]
    B --> F{DOCX?}
    F -->|Yes| G[Extract paragraphs, headings and tables]
    B --> H{Image?}
    H -->|Yes| I[Image preprocessing and OCR]
    D --> J[Normalize and preserve page references]
    E --> J
    G --> K[Normalize and preserve structure]
    I --> K
    J --> L[Chunk and index]
    K --> L
    L --> M[Search / answer / summary / export]
```

## 11.4 PDF processing

1. Validate extension and inspect the actual file signature.
2. Extract metadata, page count and selectable text.
3. Assess whether pages have meaningful text.
4. OCR only pages that need it.
5. Preserve page numbers and extraction warnings.
6. Chunk text using heading/page structure where possible.
7. Index locally with source path, page and extraction method.

PyMuPDF supports text extraction and documents OCR integration with Tesseract and RapidOCR. Its OCR requirements must be installed and validated separately; OCR should not be assumed available merely because PyMuPDF is installed.

## 11.5 DOCX processing

Extract paragraphs, heading styles, tables, hyperlinks and basic document properties. Preserve paragraph/table order as far as practical. Complex floating objects, tracked changes, embedded OLE objects and exact page layout may not be faithfully represented by basic DOCX extraction; report such limitations.

## 11.6 OCR

- Support English OCR language data when installed.
- Make OCR engine/language-pack status visible in diagnostics.
- Allow page-level OCR to avoid processing an entire large scan unnecessarily.
- Preserve page references and indicate low-confidence/garbled sections.
- Provide a way to inspect the original page beside extracted text.
- Do not silently “correct” OCR text in a way that changes the source; keep corrections separate from extracted text.

## 11.7 Local document index

A local index may use SQLite FTS5 for keyword search initially. Embedding/vector search is optional and should be postponed until the hardware budget, model size and use cases are measured. The index is rebuildable; original files remain authoritative.

# 12. Local memory and database design

## 12.1 Storage location

Use a per-user application data directory, such as:

```text
%LOCALAPPDATA%\AIRA\
    config\
    database\aira.db
    logs\
    models\
    indexes\
    backups\
    cache\
```

A portable mode may be added later, but it must be explicit because storing user data next to the executable can create permission and backup issues.

## 12.2 Logical data model

Core entities:

- `conversations`
- `messages`
- `user_preferences`
- `approved_roots`
- `applications`
- `documents`
- `document_chunks`
- `tasks`
- `task_steps`
- `tool_events`
- `approval_events`
- `provider_profiles`
- `model_assets`
- `schema_migrations`

## 12.3 Suggested SQL schema (initial logical baseline)

```sql
PRAGMA foreign_keys = ON;

CREATE TABLE IF NOT EXISTS conversations (
    conversation_id TEXT PRIMARY KEY,
    title TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    language_hint TEXT,
    archived INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS messages (
    message_id TEXT PRIMARY KEY,
    conversation_id TEXT NOT NULL REFERENCES conversations(conversation_id),
    role TEXT NOT NULL CHECK (role IN ('user', 'assistant', 'system_summary')),
    content TEXT NOT NULL,
    created_at TEXT NOT NULL,
    language_code TEXT,
    source TEXT NOT NULL DEFAULT 'text',
    recognition_engine TEXT,
    recognition_confidence REAL,
    correction_status TEXT,
    metadata_json TEXT
);

CREATE INDEX IF NOT EXISTS idx_messages_conversation_time
ON messages(conversation_id, created_at);

CREATE TABLE IF NOT EXISTS user_preferences (
    preference_key TEXT PRIMARY KEY,
    value_json TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    user_confirmed INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS approved_roots (
    root_id TEXT PRIMARY KEY,
    display_name TEXT NOT NULL,
    canonical_path TEXT NOT NULL,
    permission_level TEXT NOT NULL,
    created_at TEXT NOT NULL,
    enabled INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS applications (
    app_id TEXT PRIMARY KEY,
    display_name TEXT NOT NULL,
    normalized_name TEXT NOT NULL,
    launch_kind TEXT NOT NULL,
    target TEXT NOT NULL,
    arguments_json TEXT,
    source TEXT,
    publisher TEXT,
    user_registered INTEGER NOT NULL DEFAULT 0,
    last_seen_at TEXT,
    last_verified_at TEXT,
    availability_status TEXT NOT NULL DEFAULT 'unknown'
);

CREATE INDEX IF NOT EXISTS idx_applications_name
ON applications(normalized_name);

CREATE TABLE IF NOT EXISTS documents (
    document_id TEXT PRIMARY KEY,
    canonical_path TEXT NOT NULL UNIQUE,
    display_name TEXT NOT NULL,
    file_type TEXT NOT NULL,
    file_size INTEGER,
    modified_at TEXT,
    content_hash TEXT,
    extraction_status TEXT NOT NULL DEFAULT 'pending',
    indexed_at TEXT,
    warnings_json TEXT
);

CREATE TABLE IF NOT EXISTS document_chunks (
    chunk_id TEXT PRIMARY KEY,
    document_id TEXT NOT NULL REFERENCES documents(document_id) ON DELETE CASCADE,
    sequence_no INTEGER NOT NULL,
    page_number INTEGER,
    heading TEXT,
    content TEXT NOT NULL,
    extraction_method TEXT,
    UNIQUE(document_id, sequence_no)
);

CREATE TABLE IF NOT EXISTS tasks (
    task_id TEXT PRIMARY KEY,
    conversation_id TEXT REFERENCES conversations(conversation_id),
    request_text TEXT NOT NULL,
    status TEXT NOT NULL,
    created_at TEXT NOT NULL,
    completed_at TEXT,
    summary TEXT,
    verification_status TEXT
);

CREATE TABLE IF NOT EXISTS task_steps (
    step_id TEXT PRIMARY KEY,
    task_id TEXT NOT NULL REFERENCES tasks(task_id) ON DELETE CASCADE,
    sequence_no INTEGER NOT NULL,
    tool_id TEXT NOT NULL,
    arguments_json TEXT NOT NULL,
    status TEXT NOT NULL,
    result_json TEXT,
    started_at TEXT,
    completed_at TEXT,
    UNIQUE(task_id, sequence_no)
);

CREATE TABLE IF NOT EXISTS approval_events (
    approval_id TEXT PRIMARY KEY,
    task_id TEXT,
    action_summary TEXT NOT NULL,
    provider_id TEXT,
    data_categories_json TEXT,
    decision TEXT NOT NULL,
    created_at TEXT NOT NULL
);
```

This is a starting schema, not a final migration. Add constraints and tables only when a feature needs them. Do not store secrets in these general-purpose tables.

## 12.4 Database rules

- Use parameterised SQL, never string concatenation for values.
- Use migrations with a `schema_migrations` table.
- Use transactions for multi-row state changes.
- Evaluate WAL mode for concurrency, but test database backup/restore and shutdown behaviour.
- Keep database operations off the UI thread.
- Implement export and deletion workflows.
- Use SQLite backup API or a verified consistent backup procedure; copying an actively written database file without handling WAL state is not an acceptable backup design.

# 13. AI provider and privacy gateway

## 13.1 Provider abstraction

```python
class AIProvider(Protocol):
    provider_id: str
    def available_models(self) -> list[ModelInfo]: ...
    def generate(self, request: AIRequest) -> AIResponse: ...
    def health_check(self) -> ProviderHealth: ...
```

A provider adapter handles API-specific authentication, request formatting, streaming and errors. It must not own application permissions or decide what user data may be transmitted.

## 13.2 Local and cloud routing

1. Attempt a local deterministic tool/workflow when suitable.
2. If reasoning is needed, evaluate whether a local model is installed and viable.
3. If cloud reasoning appears useful, prepare a minimal request payload.
4. Show the provider, purpose and data categories to the user.
5. Ask for approval for this request.
6. Send only after approval.
7. Store the approval event and task outcome without storing secrets.

## 13.3 Cloud approval UI requirements

The prompt should state:

- Provider and model name.
- Why the request needs cloud processing.
- What text or document extracts will be sent.
- Whether personal identifiers appear to be included.
- Whether the entire file or only an excerpt is proposed.
- Approve once / cancel.

The initial requirement is **ask every time**. Do not add a “remember my choice” shortcut that silently bypasses this confirmed setting. A later explicit configuration change may introduce a different policy, but that would require the owner to change the requirement.

## 13.4 Privacy limitations

AIRA can minimise data, redact selected identifiers and avoid transmitting unrelated files. It cannot guarantee anonymity when calling an external provider. A provider may receive prompt content, API-account details, IP/network metadata and operational metadata. Provider retention, training and privacy conditions vary and may change. These must be reviewed at integration time.

Never send passwords, API keys, private keys, browser cookies, authentication tokens or unrelated personal data as prompt content. Store API keys through Windows Credential Manager or another suitable OS-backed secret store, not in source code, transcript records or plain-text configuration.

# 14. UI and interaction design

## 14.1 Main application areas

1. **Home / Assistant:** current state, voice interaction, text input and transcript.
2. **Conversation history:** search, open, export and delete conversations.
3. **Applications:** discovered apps, refresh, register custom app, remove stale entry.
4. **Files and documents:** approved roots, search, indexing state and recent operations.
5. **Tasks / Activity:** task plans, step status, approvals, failures and verification.
6. **Settings:** voice, language, wake phrases, startup, microphone, storage, providers and permissions.
7. **Diagnostics:** hardware summary, engine status, model availability, logs and test tools.

## 14.2 Required status model

The interface should clearly show one of the following states:

- Disabled / microphone muted.
- Wake-word standby.
- Listening after activation.
- Recognising speech.
- Planning task.
- Executing task.
- Waiting for user approval.
- Speaking response.
- Paused / busy.
- Error / degraded mode.

Do not show “Listening” when the microphone is muted or no capture device is active.

## 14.3 Interaction guidelines

- Keep the transcript visible and editable.
- High-impact voice actions require confirmation even if recognition confidence is high.
- Provide immediate feedback after wake phrase activation.
- Allow voice interruption (“stop”, “cancel”) and a physical UI stop control.
- Never hide a pending cloud permission prompt behind the main window.
- Use concise speech for routine confirmations; show detailed evidence in the UI/activity record.
- Support keyboard-only interaction and text input.

# 15. Windows integration and startup

## 15.1 Startup behaviour

The confirmed default is start with Windows. Prefer a current-user Startup-folder shortcut or a supported user-level startup registration. Avoid requiring administrator privileges. If using a registry Run entry, modify only the current-user key and document the setting; Microsoft warns that registry modifications can have unintended consequences.

Requirements:

- Toggle startup on/off in settings.
- Show the registered startup path/entry in diagnostics.
- Remove the entry cleanly when disabled/uninstalled.
- Avoid running duplicate instances.
- Do not elevate AIRA automatically at login.

## 15.2 OS APIs

Keep Windows-specific operations behind adapters. Validate paths, arguments and launch targets. Use safe process creation APIs and avoid shell-string interpolation. For shell activation of known shortcuts or packaged apps, keep the launch mechanism explicit and tested.

# 16. Configuration design

Example non-secret configuration:

```json
{
  "application": {
    "name": "AIRA",
    "start_with_windows": true,
    "minimize_to_tray": true,
    "single_instance": true
  },
  "voice": {
    "wake_word_enabled": true,
    "wake_phrases": ["AYRA", "Hey AYRA"],
    "languages": ["ml-IN", "en-IN"],
    "save_audio": false,
    "save_transcripts": true,
    "manual_activation_enabled": true
  },
  "privacy": {
    "cloud_permission_policy": "ask_every_time",
    "local_first": true,
    "diagnostic_transcript_logging": false
  },
  "storage": {
    "database_path": "%LOCALAPPDATA%\\AIRA\\database\\aira.db",
    "backup_enabled": true
  }
}
```

This example contains no API secrets. Paths must be resolved by the application using Windows known-folder APIs/environment variables, not assumed to be identical on every system.

# 17. Project source layout

Recommended repository layout:

```text
AIRA/
├── README.md
├── LICENSES.md
├── pyproject.toml
├── requirements.lock
├── .gitignore
├── main.py
├── app/
│   ├── bootstrap.py
│   ├── lifecycle.py
│   ├── single_instance.py
│   ├── startup.py
│   └── tray.py
├── core/
│   ├── orchestrator.py
│   ├── task_manager.py
│   ├── event_bus.py
│   ├── state_machine.py
│   └── configuration.py
├── voice/
│   ├── audio_capture.py
│   ├── audio_types.py
│   ├── controller.py
│   ├── wakeword/
│   ├── stt/
│   ├── tts/
│   └── language.py
├── agent/
│   ├── intent.py
│   ├── planner.py
│   ├── policy.py
│   ├── executor.py
│   ├── verifier.py
│   └── schemas.py
├── tools/
│   ├── registry.py
│   ├── applications/
│   ├── filesystem/
│   ├── documents/
│   ├── windows/
│   └── research/
├── providers/
│   ├── base.py
│   ├── local.py
│   └── cloud/
├── privacy/
│   ├── consent.py
│   ├── redaction.py
│   ├── secrets.py
│   └── audit.py
├── memory/
│   ├── database.py
│   ├── migrations/
│   ├── repositories/
│   └── indexing/
├── ui/
│   ├── main_window.py
│   ├── views/
│   ├── dialogs/
│   ├── widgets/
│   └── resources/
├── diagnostics/
├── tests/
│   ├── unit/
│   ├── integration/
│   ├── hardware/
│   └── fixtures/
├── scripts/
│   ├── dev_setup.ps1
│   ├── run_tests.ps1
│   └── build_windows.ps1
└── docs/
    ├── AIRA_Project_Development_Documentation.md
    ├── ADR/
    └── testing/
```

Keep downloaded model weights out of Git unless the licence, size and distribution plan explicitly permit them. Use a model manifest with source URL, version/hash, size, licence and install status.

# 18. Logging, diagnostics and observability

## 18.1 Log categories

- Application lifecycle and component health.
- Voice state transitions (not raw audio).
- Model load/unload status and errors.
- Tool execution start/end, tool ID, task ID and outcome.
- Approval decisions and provider destination.
- File operation metadata sufficient for audit/undo.
- Database migrations and backup status.

## 18.2 Data that must not be logged

- API keys and credentials.
- Passwords, tokens and cookies.
- Raw audio.
- Full file contents by default.
- Full prompts sent to cloud providers unless the user explicitly enables a restricted diagnostic mode.

## 18.3 Diagnostics screen

Show detected hardware/OS, microphone input device, voice engines and model versions, supported languages, database status, free storage, provider configuration state (never secrets), approved roots, startup registration and recent errors.

# 19. Testing and quality assurance

Testing is a release requirement, not a final optional activity.

## 19.1 Test layers

### Unit tests

- Path canonicalisation and approved-root checks.
- Tool schema validation.
- Permission policy decisions.
- Transcript persistence and deletion.
- Application name normalisation and ambiguity resolution.
- Provider consent decision logic.
- Database migrations and repositories.
- Task state transitions and cancellation.

### Integration tests

- UI-to-orchestrator event flow.
- Microphone adapter to wake-word engine.
- Wake event to STT to transcript store.
- Planner to policy to tool gateway.
- File tool to audit/undo journal.
- PDF/DOCX/OCR pipeline to local index.
- Cloud approval to provider adapter using mock servers.
- Startup enable/disable and single-instance handling.

### Hardware-in-loop tests

Run on the actual Intel i3-7100U / 8 GB RAM device:

- Idle standby CPU and RAM.
- Wake detection latency and false activations.
- English transcription latency and task success.
- TTS generation and playback latency.
- UI responsiveness while OCR/transcription runs.
- Memory use when loading/unloading models.
- Audio device reconnect and sleep/resume behaviour.

### Security tests

- Attempt path traversal outside approved roots.
- Attempt symlink/junction escape.
- Attempt overwrite and bulk rename collisions.
- Confirm cloud requests are impossible without an approval event.
- Confirm secrets never appear in logs/transcripts.
- Attempt prompt injection via a document and a web page.
- Confirm untrusted content cannot register tools or alter permissions.
- Confirm the model cannot execute a raw command string through an undocumented path.

## 19.2 Voice evaluation protocol

Create a consented test corpus with multiple utterances per phrase and language. Do not collect or retain participants' recordings beyond the test's declared purpose. For each wake phrase, record:

- Number of positive trials.
- Number of detected positives.
- Missed detections.
- False activations during negative audio.
- False activations per hour of representative background audio.
- Distance and microphone setup.
- Threshold and model build.

For English STT, record word error rate where a reference transcript is available, task success for command utterances, recognition uncertainty and latency. Report command transcription quality separately from tool-and-argument selection accuracy.

## 19.3 Initial acceptance criteria

A release gate must not invent performance figures. The first engineering iteration establishes a baseline, then the owner and developer set numerical thresholds. The following are mandatory qualitative gates:

- Both wake phrases work across a representative test set and do not exhibit unacceptable false activations.
- Transcript-only storage is verified by inspecting the data directory after normal use and crash/restart tests.
- The English speech path is tested with a held-out reference set; unsupported languages are not claimed.
- Cloud approval is fail-closed: no approval, no outbound request.
- File operations cannot escape approved roots through normal or adversarial path inputs.
- Important actions report verified, partially verified or failed outcomes correctly.
- The application remains responsive during background jobs.
- Data export, backup and restore are tested.

# 20. Error handling and degraded modes

| Condition | Required response |
|---|---|
| Microphone unavailable | Show error; keep text input available; do not pretend to listen. |
| Wake model unavailable | Disable wake standby; allow manual activation or text mode. |
| STT model missing | Offer model installation or text input. |
| English speech model cannot meet performance | Explain limitation; offer manual text or cloud only after consent. |
| TTS unavailable | Display text response; do not block task completion. |
| Application not found | Ask user to locate/register it; do not guess a path. |
| Multiple app matches | Ask the user to select one. |
| File permission denied | Stop that operation and explain required access. |
| OCR failure | Return partial results with page-level warning. |
| Cloud denied/unavailable | Continue locally if possible; otherwise explain what cannot be completed. |
| Database write failure | Avoid claiming the transcript/task record was saved; surface a storage warning. |
| Task interrupted | Mark partial/unknown state and reconcile before retrying non-idempotent actions. |

# 21. Performance and resource strategy

## 21.1 Model loading policy

- Wake-word model: load at standby only when wake mode is enabled.
- STT: load after activation or on-demand; evaluate whether keeping a small English model warm is acceptable.
- TTS: load selected local voice when needed; unload if it consumes too much memory.
- OCR/document engines: initialise only when document tasks are requested.
- Local LLM: optional, never a requirement for base operation.

## 21.2 Resource measurement

Record baseline and peak:

- Process working set and private bytes.
- Total system RAM use.
- CPU utilisation during standby, STT, TTS and OCR.
- Model disk size and load time.
- Wake-word and recognition latency.
- Time to first response.
- UI frame/interaction responsiveness under load.

Do not extrapolate faster-whisper benchmarks from high-end processors to the target laptop. Measure using the exact model, quantisation, thread count and audio sample. Choose `int8`/smaller model variants only after checking both speed and recognition quality.

# 22. Implementation roadmap and work packages

Each phase must leave the repository in a runnable/testable state. Later phases may use temporary stubs, but those stubs must be clearly marked and must not be represented as completed capabilities.

## Phase 0 — Repository and engineering foundation

**Outputs:** repository, virtual environment, pinned baseline, application configuration, logging, test framework, CI/static checks, initial design ADRs.

**Exit gate:** clean installation from documented steps; empty application starts and tests pass.

## Phase 1 — AIRA desktop foundation (v0.1)

**Outputs:** PySide6 main window, system tray, single-instance handling, start-with-Windows setting, SQLite migrations, conversation UI, text-only transcript storage, manual text input, microphone state/mute and diagnostics.

**Exit gate:** application survives restart; transcripts persist; startup can be enabled and disabled; no audio files are created by conversation capture.

## Phase 2 — Voice activation and conversation

**Outputs:** audio capture adapter, wake engine interface, locally trained AYRA/Hey AYRA wake models and separate evaluations, English STT/TTS adapters, transcript correction UI.

**Exit gate:** measured voice test report on target laptop; known limitations documented; audio is not persisted.

## Phase 3 — Application intelligence

**Outputs:** discovery adapters, app catalogue, refresh service, name matching, custom app registration, launch and verification tool.

**Exit gate:** app discovery tests across several sources; ambiguity handling; broken-path handling; no arbitrary launch from model-generated path.

## Phase 4 — Safe file and Windows tools

**Outputs:** approved roots UI, path safety, file search/read/create/rename/move, preview/approval flow, audit and undo journal, basic Windows actions.

**Exit gate:** security tests pass; operations stay within approved roots; permanent deletion remains protected.

## Phase 5 — Document and research intelligence

**Outputs:** PDF/DOCX extraction, OCR adapters, English OCR language data, chunking, FTS search, page-level citations/references, export tools.

**Exit gate:** test corpus covers digital PDFs, scanned PDFs, DOCX tables and images; page references and OCR warnings work.

## Phase 6 — Agent planning and provider system

**Outputs:** tool registry, bounded planner, policy engine, verifier, local provider adapters, cloud provider adapters, approval prompt, privacy gateway and provider diagnostics.

**Exit gate:** multi-step tasks use only registered tools; cloud requests are fail-closed; task result verification is recorded.

## Phase 7 — Hardening and release

**Outputs:** performance tuning, recovery handling, backup/restore, licence inventory, security review, Windows packaging/installer, uninstall behaviour, release notes and user manual.

**Exit gate:** clean-machine installation and update/uninstall tests pass; critical bugs closed; owner accepts release checklist.

# 23. Definition of done

A feature is done only when all applicable items are satisfied:

1. Requirement ID is implemented and linked to tests.
2. Code is reviewed and follows module boundaries.
3. Input validation and error cases are implemented.
4. Permission/security policy is applied.
5. UI state and user feedback are present.
6. Logs contain useful diagnostics without sensitive data.
7. Unit/integration tests pass.
8. Target-machine performance is measured for resource-intensive features.
9. Documentation and configuration examples are updated.
10. Dependencies and model licences are recorded.
11. Feature is tested in the packaged build, not only in the developer environment.

# 24. Release and distribution plan

## 24.1 Development distribution

Initially distribute a source repository and a documented developer setup. This makes debugging easier and avoids bundling unvalidated models too early.

## 24.2 Packaged application

When stable:

- Build on Windows using the selected PySide6 deployment path or a tested freezer such as PyInstaller.
- Prefer a directory-based package if a one-file binary complicates models, Qt plugins or diagnostics.
- Keep user data under `%LOCALAPPDATA%`.
- Include a model manager or first-run setup for separately licensed/large models.
- Include third-party licence notices and model/voice attribution.
- Add digital signing if a certificate is available; do not claim a binary is signed when it is not.
- Test installer, startup integration, upgrade, rollback and uninstall on a clean Windows environment.

## 24.3 Updates

- Update application code and model assets separately.
- Verify downloaded assets using published hashes/signatures where available.
- Ask before downloading large models or changing the default speech engine.
- Never update the security policy in a way that grants broader access silently.
- Preserve database data through versioned migrations and pre-upgrade backup.

## 24.4 Third-party licence management

Maintain `LICENSES.md` with package name, exact version, licence, source URL, bundled/not bundled status, model/voice attribution, redistribution terms and required notices. Review engine licences separately from model/voice licences. In particular, inspect PySide6/Qt, Piper and each selected Piper voice, OCR components, model weights and any downloaded wake/STT assets before redistribution.

# 25. Risks and mitigations

| Risk | Impact | Mitigation / decision gate |
|---|---|---|
| One-word “AIRA” wake phrase is easily confused with ordinary speech | Unwanted activations or missed wake-ups | Train/test separately; measure false accepts; retain mute/manual activation; adjust threshold or use phrase-specific fallback. |
| English offline STT is too slow or inaccurate on i3-7100U | Voice command UX degraded | Measure small English models, optimize threads and keep text fallback; never execute high-impact actions from an uncertain transcript. |
| Wake detector has high CPU use | Poor standby experience | Lightweight model, bounded audio frames, profiling and fallback. |
| Local model download exceeds storage/memory budget | Unusable installation | Show size/requirements; optional downloads; allow removal; no mandatory LLM. |
| Free API quotas or pricing change | Cloud functionality unavailable | Provider adapters, local fallback, current terms check; never promise free forever. |
| Cloud provider receives sensitive content | Privacy exposure | Per-request approval, data minimisation, redaction and secret exclusion. |
| Wrong file move/overwrite | User data loss | Preview, validation, undo journal, collision handling and confirmations. |
| Malicious document/webpage prompt injection | Unauthorised actions | Treat all external content as untrusted; tool allowlist and policy checks. |
| Windows startup registration fails | Assistant does not start automatically | Diagnostics, startup-folder fallback and visible status. |
| Python/Qt/native dependency conflict | Installation failure | Locked dependencies, clean Windows build machine and packaging tests. |
| Licence incompatibility | Distribution/legal risk | Licence inventory and review before bundling/release. |
| Windows 10 security lifecycle | Platform exposure | Track ESU/OS transition; keep AIRA user-level and dependencies patched. |

# 26. Architecture Decision Records

Record future changes here. The following initial decisions are provisional and reflect the current specification.

### ADR-001 — Desktop framework

- **Status:** Proposed / accepted for initial development.
- **Decision:** Python + PySide6.
- **Reason:** Native desktop UI and Python integration with audio, documents and Windows APIs.
- **Consequences:** Must manage Qt deployment and licensing obligations; use worker threads/processes to keep the UI responsive.

### ADR-002 — Local transcript database

- **Status:** Proposed / accepted.
- **Decision:** SQLite in per-user local application data.
- **Reason:** Small, embedded, local and transactional.
- **Consequences:** Requires migrations, backups, data export/deletion and safe WAL handling if enabled.

### ADR-003 — Cloud consent

- **Status:** Confirmed requirement.
- **Decision:** Ask before every cloud AI request.
- **Reason:** User-selected privacy policy.
- **Consequences:** Consent UI and privacy gateway are mandatory; provider calls must fail closed.

### ADR-004 — Conversation audio retention

- **Status:** Confirmed requirement.
- **Decision:** Save transcripts only; do not retain conversation audio.
- **Reason:** User-selected storage policy.
- **Consequences:** Speech engines should use memory/streaming; any temporary-file exception must be documented, bounded and cleaned immediately.

### ADR-005 — Wake phrases

- **Status:** Confirmed requirement; detector implementation unvalidated.
- **Decision:** Keep AIRA as the product name; detect “AYRA” and “Hey AYRA” (AY-rah) as separate wake phrases.
- **Reason:** User-selected interaction.
- **Consequences:** Separate detection evaluation; phrase model may need custom training; false activation rate is a release gate.

### ADR-006 — Bounded agent tools

- **Status:** Proposed / accepted.
- **Decision:** Agent invokes only registered, schema-validated tools through a policy layer.
- **Reason:** Reliability, least privilege and auditability.
- **Consequences:** No arbitrary model-generated shell execution; each tool needs tests and structured results.

# 27. Operational checklist

## Developer setup checklist

- [ ] Confirm Windows edition, build, 64-bit status and available disk space.
- [ ] Install a supported 64-bit Python version and create a project virtual environment.
- [ ] Install locked dependencies.
- [ ] Run unit tests and static checks.
- [ ] Confirm microphone device and audio format.
- [ ] Confirm database path and write permissions.
- [ ] Confirm startup registration can be added/removed without elevation.
- [ ] Record hardware baseline before model integration.

## User first-run checklist

- [ ] Review microphone and transcript-only behaviour.
- [ ] Select microphone and speaker devices.
- [ ] Enable/disable wake-word standby.
- [ ] Test “AYRA” and “Hey AYRA” within the agreed near-field range.
- [ ] Select and test an optional English voice engine/model.
- [ ] Choose approved file roots.
- [ ] Review cloud provider settings; default remains ask every time.
- [ ] Test transcript export and delete.
- [ ] Confirm start-with-Windows setting.

## Release checklist

- [ ] All release-blocking requirements have tests.
- [ ] No unresolved critical/high security defects.
- [ ] No secrets or raw conversation audio in logs/data directories.
- [ ] Cloud approval fail-closed test passes.
- [ ] File-root escape tests pass.
- [ ] Target-hardware voice/performance report attached.
- [ ] Model and dependency licences reviewed.
- [ ] Backup and restore tested.
- [ ] Installer, upgrade and uninstall tested.
- [ ] Release notes and known limitations published.

# 28. Open questions to resolve during implementation

These are intentionally not assumed or silently fixed in the specification:

1. Which exact Windows 10 edition/build and whether the device is enrolled in ESU.
2. Which microphone and speaker hardware will be used for wake-word evaluation.
3. Whether “AIRA” should be available in every room/noise condition or only near-field initially.
4. Which English speech model meets the latency and task-accuracy gates on the target CPU.
5. Whether the optional local English TTS voice is acceptable in quality.
6. Which provider(s), if any, will be enabled; free-tier terms must be rechecked at implementation time.
7. Which folders the user approves; default to none.
8. Which optional features should be enabled in the personal installation.

# 29. Reference material and technical sources

The following links were reviewed while preparing this specification on 12 December 2026. Check current versions, terms and licences again at implementation/release time.

## Desktop and packaging

- [Qt for Python / PySide6 documentation](https://doc.qt.io/qtforpython-6/) — official Qt Python bindings, setup, API and deployment documentation.
- [Qt for Python deployment](https://doc.qt.io/qtforpython-6/deployment/index.html) — deployment options including `pyside6-deploy` and third-party packagers.
- [Python / PySide6 getting started](https://doc.qt.io/qtforpython-6/gettingstarted.html) — Python baseline and virtual environment guidance.
- [PyInstaller manual](https://pyinstaller.org/en/stable/) — packaging Python applications for Windows and other platforms.

## Voice and speech

- [openWakeWord](https://github.com/dscripka/openWakeWord) — wake-word framework, custom model training and documented language limitations.
- [Vosk model catalogue](https://alphacephei.com/vosk/models) — currently listed speech models and model-size information; the catalogue reviewed here did not list Malayalam.
- [faster-whisper](https://github.com/SYSTRAN/faster-whisper) — CTranslate2-based Whisper implementation, CPU/int8 usage and published benchmark examples.
- [Piper TTS project](https://github.com/OHF-Voice/piper1-gpl) — local speech synthesis engine, installation and API information.
- [Piper voice catalogue](https://github.com/OHF-Voice/piper1-gpl/blob/main/docs/VOICES.md) — supported languages and individual voice model licensing guidance; Malayalam (`ml_IN`) is listed.

## Documents and OCR

- [PyMuPDF documentation](https://pymupdf.readthedocs.io/en/latest/) — PDF extraction and document processing.
- [PyMuPDF OCR documentation](https://pymupdf.readthedocs.io/en/latest/ocr/index.html) — OCR behaviour and engine integration.
- [Tesseract Malayalam trained data](https://github.com/tesseract-ocr/tessdata/blob/main/script/Malayalam.traineddata) — Malayalam OCR language data.
- [python-docx documentation](https://python-docx.readthedocs.io/en/latest/) — DOCX document processing.

## Windows and lifecycle

- [Microsoft: Configure startup applications in Windows](https://support.microsoft.com/en-us/windows/experience/startup-boot/configure-startup-applications-in-windows) — startup management and Run registry locations.
- [Microsoft: Windows 10 support ended](https://support.microsoft.com/en-us/windows/deployment/updates-lifecycle/windows-10-support-has-ended-on-october-14-2025) — Windows 10 lifecycle statement.
- [Microsoft: Windows 10 Extended Security Updates](https://www.microsoft.com/en-in/windows/extended-security-updates) — current ESU information for eligible Windows 10 devices.

## Database

- [SQLite documentation](https://www.sqlite.org/docs.html) — SQLite fundamentals, transactions, backup and operational guidance.

---

## Final project definition

AIRA v1 is a local-first, English-language voice-controlled Windows personal assistant with the separately evaluated “AYRA” and “Hey AYRA” wake phrases, transcript-only conversation storage, per-request cloud consent, dynamic application discovery, permission-bounded file and Windows tools, document intelligence, local memory and a verifiable multi-step agent workflow. The 2026-12-13 scope amendment above supersedes all earlier bilingual requirements in this document.

The first delivery is not “full JARVIS”. It is a stable desktop foundation. Each subsequent capability becomes part of AIRA only after it has been implemented, tested on the target computer, documented and shown to behave within the project's privacy and permission rules.
