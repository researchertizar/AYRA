param(
    [switch]$SkipDownload,
    [switch]$SkipEnroll,
    [switch]$SkipTrain,
    [switch]$SkipRebuild
)

$ErrorActionPreference = "Stop"

$projectRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$trainVenv = Join-Path $projectRoot ".venv-wake-training"
$trainPython = Join-Path $trainVenv "Scripts\python.exe"

if (-not (Test-Path -LiteralPath $trainPython -PathType Leaf)) {
    Write-Output "Creating isolated CPU wake-training environment at $trainVenv..."
    $basePy312 = Join-Path $projectRoot ".venv312\Scripts\python.exe"
    if (Test-Path -LiteralPath $basePy312 -PathType Leaf) {
        & $basePy312 -m venv $trainVenv
    } else {
        py -3.12 -m venv $trainVenv
    }
    if ($LASTEXITCODE -ne 0) { throw "Failed to create $trainVenv." }
}

Write-Output "Ensuring CPU-only PyTorch and wake-training dependencies are installed..."
& $trainPython -c "import torch, onnx, sklearn, openwakeword, piper_tts, sounddevice, tqdm, torchmetrics, torchinfo" 2>$null
if ($LASTEXITCODE -ne 0) {
    & $trainPython -m pip install --upgrade pip
    if ($LASTEXITCODE -ne 0) { throw "pip upgrade failed in $trainVenv." }
    & $trainPython -m pip install --index-url https://download.pytorch.org/whl/cpu torch
    if ($LASTEXITCODE -ne 0) { throw "CPU PyTorch installation failed." }
    & $trainPython -m pip install numpy scipy scikit-learn onnx torchmetrics torchinfo tqdm piper-tts sounddevice openwakeword onnxruntime
    if ($LASTEXITCODE -ne 0) { throw "Wake-training dependency installation failed." }
}

$assetsDir = Join-Path $projectRoot ".models\wake-assets"
New-Item -ItemType Directory -Force -Path $assetsDir | Out-Null
$validationNpy = Join-Path $assetsDir "validation_set_features.npy"
$validationUrl = "https://huggingface.co/datasets/davidscripka/openwakeword_features/resolve/main/validation_set_features.npy"

if (-not $SkipDownload -and -not (Test-Path -LiteralPath $validationNpy -PathType Leaf)) {
    Write-Output "Downloading held-out negative validation features (~185 MB)..."
    $tmpPart = "$validationNpy.part"
    curl.exe -L --fail --retry 3 -o $tmpPart $validationUrl
    if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $tmpPart -PathType Leaf)) {
        Remove-Item -LiteralPath $tmpPart -ErrorAction SilentlyContinue
        throw "Failed to download $validationUrl"
    }
    Move-Item -LiteralPath $tmpPart -Destination $validationNpy -Force
}

$env:PYTHONPATH = $projectRoot
$trainerScript = Join-Path $projectRoot "packaging\personal_wake_trainer.py"
$bundleDir = Join-Path $env:LOCALAPPDATA "AIRA\wake_bundle"
$manifestPath = Join-Path $bundleDir "manifest.json"

if (-not $SkipEnroll) {
    & $trainPython $trainerScript --enroll-voice
    if ($LASTEXITCODE -ne 0) { throw "Owner voice enrollment failed." }
}

if (-not $SkipTrain) {
    if (-not (Test-Path -LiteralPath $validationNpy -PathType Leaf)) {
        throw "Missing $validationNpy. Run without -SkipDownload first."
    }
    & $trainPython $trainerScript --train --validation-npy $validationNpy --bundle-dir $bundleDir
    if ($LASTEXITCODE -ne 0) { throw "Personal wake model training failed." }
}

# Additive backup & update of %LOCALAPPDATA%\AIRA\settings.json
$airaData = Join-Path $env:LOCALAPPDATA "AIRA"
New-Item -ItemType Directory -Force -Path $airaData | Out-Null
$settingsFile = Join-Path $airaData "settings.json"
if (Test-Path -LiteralPath $settingsFile -PathType Leaf) {
    $stamp = Get-Date -Format "yyyyMMdd-HHmmss"
    Copy-Item -LiteralPath $settingsFile -Destination "$settingsFile.bak-$stamp" -Force
}

$piperVoice = (Join-Path $projectRoot ".models\piper-joe\en\en_US\joe\medium\en_US-joe-medium.onnx") -replace "\\", "/"
$manifestSetting = if (Test-Path -LiteralPath $manifestPath -PathType Leaf) { ($manifestPath -replace "\\", "/") } else { "" }
$runtimeExe = (Join-Path $projectRoot ".runtime\llama-b13159\llama-server.exe") -replace "\\", "/"
$llmFile = (Join-Path $projectRoot ".models\Qwen3.5-0.8B-Q4_0.gguf") -replace "\\", "/"
$sttDir = (Join-Path $projectRoot ".models\faster-whisper-tiny.en") -replace "\\", "/"

$venvPython = Join-Path $projectRoot ".venv\Scripts\python.exe"
$env:AIRA_SETUP_SETTINGS = $settingsFile
$env:AIRA_SETUP_PIPER = $piperVoice
$env:AIRA_SETUP_MANIFEST = $manifestSetting
$env:AIRA_SETUP_STT = $sttDir
$env:AIRA_SETUP_RUNTIME = $runtimeExe
$env:AIRA_SETUP_LLM = $llmFile
$pyUpdate = @'
import os
from pathlib import Path
from aira.config import Settings

path = Path(os.environ["AIRA_SETUP_SETTINGS"])
s = Settings.load(path) if path.is_file() else Settings()
s.microphone_device = None
s.tts_model_english = os.environ["AIRA_SETUP_PIPER"]
s.speak_responses = True
s.wake_word_enabled = True
s.start_with_windows = True
s.close_to_tray = True
s.stt_model_directory = os.environ["AIRA_SETUP_STT"]
s.llama_server_executable = os.environ["AIRA_SETUP_RUNTIME"]
s.local_model_file = os.environ["AIRA_SETUP_LLM"]
if os.environ.get("AIRA_SETUP_MANIFEST"):
    s.wake_model_manifest = os.environ["AIRA_SETUP_MANIFEST"]
s.save(path)
print("Updated settings:", path)
'@
$pyUpdate | & $venvPython -
if ($LASTEXITCODE -ne 0) { throw "Failed to update $settingsFile" }

if (-not $SkipRebuild) {
    & (Join-Path $projectRoot "packaging\build_windows.ps1") -Wake
    if ($LASTEXITCODE -ne 0) { throw "AIRA-Wake build failed." }
}

$wakeExe = Join-Path $projectRoot "dist\AIRA-Wake\AIRA-Wake.exe"
if (Test-Path -LiteralPath $wakeExe -PathType Leaf) {
    $env:AIRA_SETUP_WAKE_EXE = $wakeExe
    & $venvPython -c "import os; from pathlib import Path; from aira.lifecycle import WindowsStartupManager; exe = Path(os.environ['AIRA_SETUP_WAKE_EXE']); WindowsStartupManager().set_enabled(True, exe, exe, packaged=True)"
    Write-Output "Windows startup registered for: $wakeExe"
    & $wakeExe --self-test-wake-engine
    if ($LASTEXITCODE -ne 0) { throw "AIRA-Wake self-test failed." }
}

Write-Output "Personal AIRA setup complete."
