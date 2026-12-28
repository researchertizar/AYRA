# AIRA Personal Assistant — Implementation Plan and Checklist

> Execution plan for completing the product in `AIRA_Project_Development_Documentation.md`. Work in phases; mark an item complete only when its implementation, tests, documentation, and applicable acceptance evidence exist.

**Goal:** Deliver a reliable, local-first, English-language Windows personal assistant optimized for low CPU, RAM, and disk use on the target laptop.

**Architecture:** A desktop UI communicates with a lifecycle/orchestration core. Voice, storage, providers, Windows integration, and document processing sit behind replaceable interfaces. All computer actions pass through validated registered tools and a policy layer; cloud requests pass through per-request consent.

**Tech Stack:** Python 3.11+ (confirm exact supported target), desktop toolkit, SQLite, Windows APIs, pluggable speech/document/model adapters, pytest and Windows hardware-in-loop evaluation. Proposed libraries remain provisional until compatibility, licence, and target-machine checks are recorded.

**Spec:** `docs/AIRA_Project_Development_Documentation.md`

## Global constraints

- Windows 10 64-bit target, Intel i3-7100U / 8 GB RAM planning profile; measure on the actual device.
- Local-first defaults. Save conversation transcripts only; do not retain conversation audio.
- Cloud AI requires fresh explicit approval for every request, with provider and data categories disclosed; denial or timeout means no request.
- Tools are registered, typed, validated, permission checked, bounded, cancellable where applicable, and return structured evidence.
- Approved-root checks use canonical paths; permanent deletion requires explicit confirmation; no unrestricted model-generated code or shell execution.
- English is the sole supported language for AIRA v1. Wake phrases are “AYRA” and “Hey AYRA” (AY-rah); AIRA remains the visible product name.
- Do not claim a release gate passes without test output or target-machine evidence.

## Review focus

- Path traversal, junction/symlink changes, and roots disappearing during file operations must fail closed.
- Ambiguous app names, broken shortcuts, and a launched process that exits immediately must not be reported as verified success.
- Recognition uncertainty, microphone loss, and mute during capture must stop safely without saving audio.
- A dismissed, denied, or timed-out cloud approval must produce zero outbound requests.
- Malicious document/web instructions must not alter tool permissions or policy.

---

## Current audit

The project now has a PySide6 desktop interface, local llama.cpp integration, optional cloud adapters, registered local tools, transcript/preference storage, approved-root search/read/move/undo, PDF/DOCX extraction and indexing, OCR workflow, app discovery/registration/launch, manual voice adapters, and wake listener wiring. See `docs/IMPLEMENTATION_STATUS.md` for evidence and remaining release gates. Checkboxes remain unchecked until the requirement has complete acceptance evidence; backend unit tests alone do not satisfy a release gate.

## Phase 0 — Engineering foundation

- [ ] Confirm supported Windows versions, Python version and target machine baseline; document current Windows 10 support/ESU status.
- [ ] Choose and pin compatible dependencies; generate a reproducible lock file and licence inventory.
- [ ] Establish package layout, settings schema/versioning, structured logging, and diagnostics without transcript/audio leakage.
- [ ] Add CI/static checks and deterministic unit/integration test configuration.
- [ ] Define architecture decisions for UI toolkit, audio, wake/STT/TTS engines, OCR, provider policy, and installer.
- [ ] Add clean setup, developer, and recovery instructions.

## Phase 1 — Desktop foundation and memory

### Desktop lifecycle requirements

- [ ] **FR-APP-001** Launch as a Windows desktop app.
- [ ] **FR-APP-002** Minimise to system tray.
- [ ] **FR-APP-003** Explicit exit; configured and clearly explained close-to-tray behavior.
- [ ] **FR-APP-004** Single-instance behavior or clear multiple-instance handling.
- [ ] **FR-APP-005** User-controlled start-with-Windows setting.
- [ ] **FR-APP-006** Visible microphone, wake, processing, speaking, cloud approval, and error states.
- [ ] **FR-APP-007** Manual text input and manual voice activation fallback.

### Storage requirements

- [ ] **FR-MEM-001** Store user/assistant text transcripts locally.
- [ ] **FR-MEM-002** Never store conversation audio as history.
- [ ] **FR-MEM-003** Associate message IDs, conversation IDs, timestamps, language/engine metadata where available.
- [ ] **FR-MEM-004** Search, export, and delete transcripts.
- [ ] **FR-MEM-005** Preferences are reviewable/editable/deletable.
- [ ] **FR-MEM-006** Distinguish transcript, approved preference, document index, and task-history records.
- [ ] **FR-MEM-007** Database backup and restore.
- [ ] Add transactional migrations and crash/restart recovery for database writes.

## Phase 2 — English voice and conversation

- [ ] **FR-VCE-001** Recognize “AYRA” and “Hey AYRA” as separately evaluated wake targets within roughly one metre.
- [ ] **FR-VCE-002** Run wake detection locally while in standby.
- [ ] **FR-VCE-003** Keep conversation audio in bounded memory; document and clean any unavoidable temporary audio.
- [ ] **FR-VCE-004** Provide a visible, immediate microphone mute/stop control.
- [ ] **FR-VCE-005** Provide replaceable English STT engine.
- [x] **FR-VCE-006** Removed as out of scope by English-only v1 decision.
- [ ] **FR-VCE-007** Provide English speech output when a compatible local voice is installed.
- [ ] **FR-VCE-008** Let users correct transcripts before high-impact actions.
- [ ] **FR-VCE-009** Handle timeouts, disconnection, device changes, cancellation, and recovery.
- [ ] **FR-VCE-010** Ask for clarification on uncertain recognition; do not run risky interpretations.
- [ ] Implement documented voice state machine and adapter protocols for wake, capture, STT, and TTS.
- [x] Add isolated offline openWakeWord v0.6.0 training wrapper with phrase-specific configs, disk/AC preflight, and explicit offline confirmation. Tested in `tests/test_wake_training.py`; training and evaluation remain unchecked below.
- [ ] Train local wake phrase models using pinned synthetic assets and authorized local samples; delete raw samples after evaluation.
- [ ] Evaluate at least 200 positive attempts per phrase, miss rate below 5%, and false activations below 0.5/hour on representative negative audio.
- [ ] Evaluate English WER/task success, latency, CPU/RAM, and storage on target laptop.

## Phase 3 — Application discovery and launch

- [ ] **FR-APPD-001** Catalogue apps from multiple Windows sources.
- [ ] **FR-APPD-002** Discover Start Menu and desktop shortcuts, App Paths, installed-app registry entries, and supported packaged apps.
- [ ] **FR-APPD-003** Register custom/portable applications through a user-selected executable or shortcut.
- [ ] **FR-APPD-004** Refresh and incrementally update catalogue.
- [ ] **FR-APPD-005** Resolve ambiguous names by asking the user to choose.
- [ ] **FR-APPD-006** Launch via controlled Windows API; never accept a model-invented executable path.
- [ ] **FR-APPD-007** Verify launch where practical; label incomplete verification accurately.
- [ ] **FR-APPD-008** Detect stale/missing/moved targets; never silently substitute another app.
- [ ] Test registry, shortcut, packaged app, ambiguity, stale-path, permission, and launch-failure cases.

## Phase 4 — Safe file tools and Windows actions

- [ ] **FR-FILE-001** Configure approved root directories.
- [ ] **FR-FILE-002** Restrict search/read to approved roots unless one-time scoped access is granted.
- [ ] **FR-FILE-003** Validate create/rename/move paths and protect against overwrite.
- [ ] **FR-FILE-004** Require explicit confirmation before permanent deletion.
- [ ] **FR-FILE-005** Audit file operations and outcomes.
- [ ] **FR-FILE-006** Provide undo/rollback for reversible operations.
- [ ] Implement scoped Windows tools behind adapters and the same policy/verification layer.
- [ ] Add adversarial path, symlink/junction, collision, interrupted move, and rollback tests.

## Phase 5 — Documents and local research

- [ ] **FR-DOC-001** Extract digital PDF text.
- [ ] **FR-DOC-002** Extract DOCX paragraphs and tables.
- [ ] **FR-DOC-003** OCR scanned PDFs and images.
- [ ] **FR-DOC-004** Evaluate English OCR with the English language pack.
- [ ] **FR-DOC-005** Preserve page/section references when possible.
- [ ] **FR-DOC-006** Report unreadable pages, partial extraction, and confidence limitations.
- [ ] **FR-DOC-007** Make derived index rebuildable from original documents.
- [ ] Add bounded extraction, cancellation/progress, chunking, local FTS index, and citations.
- [ ] Add user-requested online research tool with source URLs and clear online-result labeling; no hidden browsing.

## Phase 6 — Agent, policy, and providers

- [ ] **FR-AGT-001** Convert multi-step requests into structured tasks before execution.
- [ ] **FR-AGT-002** Give planner a bounded registered-tool catalogue.
- [ ] **FR-AGT-003** Validate every tool argument independently of model output.
- [ ] **FR-AGT-004** Return structured success/failure plus evidence.
- [ ] **FR-AGT-005** Verify important postconditions.
- [ ] **FR-AGT-006** Distinguish completed, partial, failed, and unverified outcomes.
- [ ] **FR-AGT-007** Support cancellation/timeouts and recover interrupted tasks safely.
- [ ] **FR-AGT-008** Route high-impact operations through approval policy.
- [ ] **FR-AGT-009** Prevent arbitrary generated code execution.
- [ ] Implement intent resolution, planner, policy engine, executor, verifier, response composer, tool registry, and audit records.
- [ ] Treat document and web content as untrusted data; test prompt-injection attempts.
- [ ] **FR-CLD-001** Ask for consent before every cloud AI call.
- [ ] **FR-CLD-002** Identify provider and content/data categories in approval UI.
- [ ] **FR-CLD-003** Minimize submitted content.
- [ ] **FR-CLD-004** Exclude credentials and unrelated private files.
- [ ] **FR-CLD-005** Ensure denied/dismissed/timed-out approval causes zero network calls.
- [ ] **FR-CLD-006** Use replaceable provider adapters.
- [ ] **FR-CLD-007** Label online results and retain source URLs.
- [ ] **FR-CLD-008** Disclose changing terms/quotas; never promise anonymity or permanently free service.
- [ ] Store credentials in an OS-protected secret store; never log them.
- [ ] Validate local provider routing and graceful offline/cloud-denied behavior.

## Phase 7 — UX, performance, hardening, and release

- [ ] Keep UI responsive; move capture, recognition, TTS, OCR/indexing, and agent tasks off the UI thread.
- [ ] Keep standby resource use low; load heavy models on demand and unload where practical.
- [ ] Provide progress and cancellation for long work; handle missing model/device/database/provider errors explicitly.
- [ ] Ensure task retry does not duplicate non-idempotent actions after uncertain timeouts.
- [ ] Make controls keyboard accessible and expose text alternatives to speech.
- [ ] Add configuration migrations, backups, data export/delete, and crash recovery.
- [ ] Add sanitized structured logs and a diagnostics screen; never log secrets/audio/raw transcripts by default.
- [ ] Verify database, file, microphone, and cloud fail-closed behavior under restart and interruption.
- [ ] Measure CPU, RAM, latency, model disk/load size, and UI responsiveness on the target laptop; publish report.
- [ ] Target idle budget: no model loaded, standby CPU below 1% average and incremental AIRA RAM below 250 MB over a 10 minute sample; record actual measurements.
- [ ] Target active local assistant budget: smallest model only, peak incremental RAM below 2 GB and no persistent busy CPU while idle; document model disk use and request latency.
- [ ] Review all package, model, voice, OCR, and UI licences; maintain `LICENSES.md`.
- [ ] Package for Windows; verify clean install, startup setting, update/rollback, and uninstall.
- [ ] Verify all software on supported Python/Windows environments and test packaged build.
- [ ] Close critical/high defects; publish release notes, known limits, user manual, and recovery instructions.

## Cross-cutting gates from the specification

- [ ] **NFR Performance:** no UI blocking; measured baselines and bounded resource use on target hardware.
- [ ] **NFR Reliability:** isolated component failures, transactional storage, interruption recovery, safe retries.
- [ ] **NFR Security/privacy:** least privilege, secret separation, path canonicalization, untrusted-input isolation, visible mute, privacy-safe logs.
- [ ] **NFR Maintainability:** modular adapters, pinned dependencies, migrations, tests, licence records.
- [ ] **NFR Accessibility:** keyboard access, clear labels beyond color, text available when speech fails.
- [ ] Run unit, integration, hardware-in-loop, and security suites described in specification sections 19–20; run the English-only 90% held-out tool/argument selection gate.
- [ ] Complete user first-run, developer setup, and release checklists in specification section 27.
- [ ] Record decisions for all open questions in specification section 28; maintain ADRs for material changes.

## Completion rule

The project is complete only when every applicable item above is checked with evidence, all applicable requirements are linked to tests, the packaged application passes clean-machine validation, and the owner accepts the target-hardware voice/performance report. An item dependent on unavailable hardware, external credentials, model licensing, or provider decisions stays explicitly blocked; it is never marked done by assumption.
