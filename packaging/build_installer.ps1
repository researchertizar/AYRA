param([ValidateSet("Core", "Voice", "Wake")][string]$Profile = "Core")

$ErrorActionPreference = "Stop"
$projectRoot = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$compilerCandidates = @(
    (Join-Path ${env:ProgramFiles(x86)} "Inno Setup 6\ISCC.exe"),
    (Join-Path $env:ProgramFiles "Inno Setup 6\ISCC.exe"),
    (Join-Path $env:LOCALAPPDATA "Programs\Inno Setup 6\ISCC.exe")
)
$compiler = $compilerCandidates | Where-Object { Test-Path -LiteralPath $_ -PathType Leaf } | Select-Object -First 1
if (-not $compiler) {
    $found = Get-Command ISCC.exe -ErrorAction SilentlyContinue
    if ($found) { $compiler = $found.Source }
}
if (-not $compiler -or -not (Test-Path -LiteralPath $compiler -PathType Leaf)) {
    throw "Install Inno Setup 6 to compile the Windows installer."
}

$package = switch ($Profile) {
    "Core" { "AIRA" }
    "Voice" { "AIRA-Voice" }
    "Wake" { "AIRA-Wake" }
}
$buildDirectory = Join-Path $projectRoot "dist\$package"
$exeName = "$package.exe"
if (-not (Test-Path -LiteralPath (Join-Path $buildDirectory $exeName) -PathType Leaf)) {
    throw "Build the $Profile package first with packaging/build_windows.ps1."
}

$defines = "/DAiraBuildDir=..\dist\$package", "/DAiraExeName=$exeName", "/DAiraOutputName=$package-Setup"
Push-Location $projectRoot
try {
    & $compiler @defines (Join-Path $PSScriptRoot "AIRA.iss")
    if ($LASTEXITCODE -ne 0) { throw "Inno Setup failed with exit code $LASTEXITCODE." }
} finally {
    Pop-Location
}
