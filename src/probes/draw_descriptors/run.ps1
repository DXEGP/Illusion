param(
    [string]$NativeArtifacts,
    [string]$RuntimeDirectory,
    [string]$ReportDirectory
)
$ErrorActionPreference = 'Stop'
$projectRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../../..')).Path
$nativeRoot = (Resolve-Path -LiteralPath (Join-Path $projectRoot '../MCDR')).Path
if (!$NativeArtifacts) { $NativeArtifacts = Join-Path $nativeRoot 'target/x64_Release' }
if (!$RuntimeDirectory) { $RuntimeDirectory = Join-Path $projectRoot 'run/dxrmc' }
if (!$ReportDirectory) {
    $ReportDirectory = Join-Path $projectRoot ('../../temp/draw-descriptors/' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff'))
}
New-Item -ItemType Directory -Path $ReportDirectory -Force | Out-Null
$ReportDirectory = (Resolve-Path -LiteralPath $ReportDirectory).Path
$nativeDll = Join-Path $NativeArtifacts 'MCDR.dll'
$importLibrary = Join-Path $NativeArtifacts 'MCDR.lib'
Copy-Item -LiteralPath $nativeDll -Destination $ReportDirectory
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'shaders') -Destination $ReportDirectory -Recurse
foreach ($name in @('D3D12Core.dll', 'dxcompiler.dll', 'dxil.dll')) {
    Copy-Item -LiteralPath (Join-Path $RuntimeDirectory $name) -Destination $ReportDirectory
}
(Get-FileHash -LiteralPath (Join-Path $ReportDirectory 'MCDR.dll')).Hash |
    Set-Content -LiteralPath (Join-Path $ReportDirectory 'MCDR.sha256')

$vswhere = Join-Path ([Environment]::GetFolderPath('ProgramFilesX86')) 'Microsoft Visual Studio/Installer/vswhere.exe'
$visualStudio = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
if (!$visualStudio) { throw 'Visual Studio x64 C++ tools are required' }
$vcvars = Join-Path $visualStudio 'VC/Auxiliary/Build/vcvars64.bat'
$source = Join-Path $PSScriptRoot 'main.cpp'
$include = Join-Path $nativeRoot 'include'
$object = Join-Path $ReportDirectory 'main.obj'
$exe = Join-Path $ReportDirectory 'draw-descriptors.exe'
$compile = 'call "{0}" >nul && cl /nologo /std:c++latest /EHsc /O2 /W4 /WX /I"{1}" "{2}" /Fo"{3}" /Fe"{4}" /link "{5}"' -f $vcvars, $include, $source, $object, $exe, $importLibrary
& cmd.exe /d /c $compile 2>&1 | Tee-Object -FilePath (Join-Path $ReportDirectory 'build.log')
if ($LASTEXITCODE -ne 0) { throw "Build failed. Reports in $ReportDirectory" }
Write-Output "ReportDirectory=$ReportDirectory"
Push-Location -LiteralPath $ReportDirectory
try {
    & $exe 2>&1 | Tee-Object -FilePath (Join-Path $ReportDirectory 'gpu.log')
    $probeExit = $LASTEXITCODE
} finally {
    Pop-Location
}
if ($probeExit -ne 0) { throw "GPU check exited with $probeExit. Reports in $ReportDirectory" }
