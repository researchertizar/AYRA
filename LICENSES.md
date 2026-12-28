# AIRA dependency and model notices

This is a summary of the main components used by the source build and optional packaged profiles. The PyInstaller and voice-enabled output folders also retain many dependency `dist-info/licenses` files. Review the exact notices with each package before redistribution.

## Application and build

- AIRA project source: **personal use only on this local Windows laptop**; no public redistribution is authorized until a project-wide license is selected and `PyMuPDF` (`AGPL-3.0-or-later`) / `piper-tts` (`GPL-3.0-or-later`) terms are resolved.
- PyInstaller 6.17.0 (build tool): GPLv2-or-later with the bootloader exception; see the installed PyInstaller license notice.
- Inno Setup 6.7.3 (installer build tool): the current installation is for non-commercial use; commercial use requires a purchased license. It is not included in the AIRA installer.

## Core runtime

| Component | Version | License / review |
| --- | --- | --- |
| PySide6-Essentials | 6.12.1 | LGPL-3.0-only or GPL-2.0-only/GPL-3.0-only; follow Qt for Python notices and dynamic-linking obligations. |
| PyMuPDF | 1.28.2 | AGPL-3.0-or-later or Artifex commercial license. Resolve this before distributing AIRA beyond personal use. |
| python-docx | 1.2.0 | MIT |
| llama.cpp runtime | b13159 | MIT; bundled separately by the user. |
| Qwen3.5 0.8B model | pinned GGUF | Apache-2.0; see the model card and retain its license with the weights. |

## Optional voice profiles

| Component | Version | License / review |
| --- | --- | --- |
| faster-whisper | 1.2.1 | MIT |
| Whisper tiny.en weights | pinned Systran conversion of OpenAI Whisper | Model card declares Apache-2.0. |
| CTranslate2 | 4.9.3 | MIT |
| PyAV | 19.1.0 | BSD-3-Clause |
| NumPy | 2.5.5 | BSD-3-Clause, 0BSD, MIT, Zlib, and CC0 components; preserve upstream notices. |
| ONNX Runtime | 1.32.0 | MIT |
| sounddevice | 0.5.6 | MIT |
| piper-tts | 1.9.1 | GPL-3.0-or-later. AIRA's source license is not yet assigned; resolve compatibility before redistribution. |
| Piper en_US-joe-medium voice | pinned model hash in AIRA | Its downloaded `MODEL_CARD` identifies the training dataset as CC0; this is the dataset license, not a separate license grant by Piper. |
| openWakeWord (Wake profile) | 0.6.0 | Apache-2.0 |
| SciPy / scikit-learn (Wake profile) | pinned environment | BSD licenses; preserve upstream notices. |

The Wake profile also bundles the two upstream openWakeWord ONNX feature models from release v0.5.1: `melspectrogram.onnx` (SHA-256 `BA2B0E0F8B7B875369A2C89CB13360FF53BAC436F2895CCED9F479FA65EB176F`) and `embedding_model.onnx` (SHA-256 `70D164290C1D095D1D4EE149BC5E00543250A7316B59F31D056CFF7BD3075C1F`). No AIRA wake phrase weights are bundled.

## Required notices

- [Qt for Python licensing](https://doc.qt.io/qtforpython-6/commercial/index.html)
- [PyMuPDF licensing](https://pymupdf.io/licensing)
- [Piper engine and voice licensing](https://github.com/OHF-Voice/piper1-gpl/blob/main/docs/LICENSING.md)
- [Qwen3.5 0.8B model card](https://huggingface.co/Qwen/Qwen3.5-0.8B)
- [Whisper tiny.en model card](https://huggingface.co/openai/whisper-tiny.en)
- [openWakeWord license](https://github.com/dscripka/openWakeWord/blob/main/LICENSE)
- [openWakeWord v0.5.1 release assets](https://github.com/dscripka/openWakeWord/releases/tag/v0.5.1)
- [llama.cpp license](https://github.com/ggml-org/llama.cpp/blob/master/LICENSE)

Do not redistribute a profile until all bundled notices are present, source and license obligations are reviewed, and the project's own license is chosen.
