param([switch]$Voice, [switch]$Wake)

$ErrorActionPreference = "Stop"

$projectRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$python = Join-Path $projectRoot ".venv\Scripts\python.exe"
if (-not (Test-Path -LiteralPath $python -PathType Leaf)) {
    throw "Create .venv and install the pinned development requirements before packaging."
}

$pyInstallerVersion = & $python -c "from importlib.metadata import version; print(version('pyinstaller'))"
if ($LASTEXITCODE -ne 0 -or $pyInstallerVersion.Trim() -ne "6.17.0") {
    throw "Packaging requires PyInstaller 6.17.0; found '$pyInstallerVersion'."
}

$productName = if ($Wake) { "AIRA-Wake" } elseif ($Voice) { "AIRA-Voice" } else { "AIRA" }
$iconPath = Join-Path $projectRoot "aira\assets\aira.ico"
$assetsDir = Join-Path $projectRoot "aira\assets"
$arguments = @(
    "-m", "PyInstaller", "--noconfirm", "--clean", "--onedir", "--windowed",
    "--name", $productName, "--distpath", (Join-Path $projectRoot "dist"),
    "--workpath", (Join-Path $projectRoot "build-$productName"),
    "--icon", $iconPath,
    "--add-data", "${assetsDir};aira/assets",
    "--hidden-import", "keyring",
    "--hidden-import", "keyring.backends.Windows",
    "--exclude-module", "PySide6.Qt3DAnimation",
    "--exclude-module", "PySide6.Qt3DCore",
    "--exclude-module", "PySide6.Qt3DExtras",
    "--exclude-module", "PySide6.Qt3DInput",
    "--exclude-module", "PySide6.Qt3DLogic",
    "--exclude-module", "PySide6.Qt3DRender",
    "--exclude-module", "PySide6.QtQuick",
    "--exclude-module", "PySide6.QtQml",
    "--exclude-module", "PySide6.QtPdf",
    "--exclude-module", "PySide6.QtOpenGL",
    "--exclude-module", "PySide6.QtNetwork",
    "--exclude-module", "PySide6.QtVirtualKeyboard",
    "--exclude-module", "hf_xet",
    "--exclude-module", "torch"
)

if ($Voice -or $Wake) {
    $arguments = $arguments + @(
        "--hidden-import", "numpy",
        "--hidden-import", "sounddevice",
        "--hidden-import", "onnxruntime",
        "--hidden-import", "faster_whisper",
        "--hidden-import", "piper_tts",
        "--hidden-import", "piper_tts.voice",
        "--collect-all", "faster_whisper",
        "--collect-all", "ctranslate2",
        "--collect-all", "av",
        "--collect-data", "piper_tts"
    )
    if (-not $Wake) {
        $arguments += @("--exclude-module", "openwakeword", "--exclude-module", "scipy", "--exclude-module", "sklearn", "--exclude-module", "torch")
    } else {
        $arguments += @(
            "--hidden-import", "openwakeword",
            "--hidden-import", "openwakeword.model",
            "--hidden-import", "openwakeword.utils",
            "--hidden-import", "scipy._external.array_api_compat.numpy.fft",
            "--collect-data", "openwakeword"
        )
    }
    $arguments += (Join-Path $projectRoot "main.py")
} else {
    $arguments = $arguments + @(
        "--exclude-module", "onnxruntime",
        "--exclude-module", "openwakeword",
        "--exclude-module", "numpy",
        "--exclude-module", "scipy",
        "--exclude-module", "sklearn",
        "--exclude-module", "torch",
        "--exclude-module", "faster_whisper",
        "--exclude-module", "sounddevice",
        "--exclude-module", "piper_tts",
        "--exclude-module", "piper",
        "--exclude-module", "av",
        "--exclude-module", "tokenizers",
        "--exclude-module", "huggingface_hub",
        (Join-Path $projectRoot "main.py")
    )
}

Push-Location $projectRoot
try {
    & $python @arguments
    if ($LASTEXITCODE -ne 0) { throw "PyInstaller failed with exit code $LASTEXITCODE." }
} finally {
    Pop-Location
}

$application = Join-Path $projectRoot "dist\$productName\$productName.exe"
if (-not (Test-Path -LiteralPath $application -PathType Leaf)) {
    throw "PyInstaller finished without producing dist\$productName\$productName.exe."
}
Copy-Item -LiteralPath (Join-Path $projectRoot "LICENSES.md") -Destination (Join-Path $projectRoot "dist\$productName\LICENSES.md") -Force

# Prune dead non-English TTS data and software OpenGL (~45 MB saved; never prune av.libs DLLs linked by avcodec)
$internalDir = Join-Path $projectRoot "dist\$productName\_internal"
$prunePaths = @(
    (Join-Path $internalDir "piper_tts\hebrew"),
    (Join-Path $internalDir "piper_tts\tashkeel"),
    (Join-Path $internalDir "piper_tts\lithuanian"),
    (Join-Path $internalDir "piper_tts\espeak-ng-data\ru_dict"),
    (Join-Path $internalDir "PySide6\opengl32sw.dll")
)
foreach ($p in $prunePaths) {
    if (Test-Path -LiteralPath $p) {
        Remove-Item -LiteralPath $p -Recurse -Force -ErrorAction SilentlyContinue
    }
}

if ($Wake) {
    $featureSource = Join-Path $projectRoot ".models\openwakeword-feature"
    $featureTarget = Join-Path $projectRoot "dist\$productName\_internal\openwakeword\resources\models"
    $pinnedAssets = @{
        "melspectrogram.onnx" = "BA2B0E0F8B7B875369A2C89CB13360FF53BAC436F2895CCED9F479FA65EB176F"
        "embedding_model.onnx" = "70D164290C1D095D1D4EE149BC5E00543250A7316B59F31D056CFF7BD3075C1F"
    }
    New-Item -ItemType Directory -Force -Path $featureTarget | Out-Null
    foreach ($asset in $pinnedAssets.GetEnumerator()) {
        $source = Join-Path $featureSource $asset.Key
        if (-not (Test-Path -LiteralPath $source -PathType Leaf)) { throw "Missing pinned wake feature asset: $source" }
        $actualHash = (Get-FileHash -LiteralPath $source -Algorithm SHA256).Hash
        if ($actualHash -ne $asset.Value) { throw "Wake feature asset checksum mismatch: $($asset.Key)" }
        Copy-Item -LiteralPath $source -Destination (Join-Path $featureTarget $asset.Key) -Force
    }
}
Write-Output "Built $application"
