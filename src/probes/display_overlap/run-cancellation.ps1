[CmdletBinding()]
param(
    [string] $NativeDirectory,
    [string] $CoordinatorClasses,
    [ValidateSet('SYNCHRONOUS', 'ASYNCHRONOUS')]
    [string[]] $SubmissionMode = @('SYNCHRONOUS', 'ASYNCHRONOUS')
)

$ErrorActionPreference = 'Stop'
$projectRoot = (Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
if (!$NativeDirectory) { $NativeDirectory = Join-Path $projectRoot 'run/dxrmc' }

$output = Join-Path $projectRoot '../../temp/display-cancellation'
$classes = (New-Item -ItemType Directory -Force (Join-Path $output 'classes')).FullName
$staging = (New-Item -ItemType Directory -Force (Join-Path $output 'dxrmc')).FullName
foreach ($file in @('MCDR.dll', 'D3D12Core.dll', 'dxcompiler.dll', 'dxil.dll')) {
    Copy-Item -LiteralPath (Join-Path $NativeDirectory $file) -Destination $staging
}

$runtime = & "$PSScriptRoot/../terrain_validation/runtime-classpath.ps1"
$production = @((Join-Path $projectRoot 'build/classes/kotlin/main'),
    (Join-Path $projectRoot 'build/classes/java/main'), (Join-Path $projectRoot 'build/resources/main'), $runtime) -join ';'
$sources = @((Join-Path $PSScriptRoot 'DisplayCancellationProbe.java'))
$sources += Get-ChildItem (Join-Path $PSScriptRoot 'host') -Recurse -Filter '*.java' |
    Select-Object -ExpandProperty FullName
& javac --release 25 -encoding UTF-8 -classpath $production -d $classes @sources
if ($LASTEXITCODE -ne 0) { throw 'Display cancellation probe compilation failed' }

$classpath = @($classes, $production)
if ($CoordinatorClasses) {
    $classpath = @($classes, (Resolve-Path -LiteralPath $CoordinatorClasses).Path, $production)
}
$output = (Resolve-Path $output).Path
Push-Location $output
try {
    foreach ($mode in $SubmissionMode) {
        $logPath = Join-Path $output "result-$($mode.ToLowerInvariant()).log"
        & java --enable-native-access=ALL-UNNAMED -classpath ($classpath -join ';') DisplayCancellationProbe $mode *> $logPath
        if ($LASTEXITCODE -ne 0) {
            Get-Content -LiteralPath $logPath -Tail 18
            throw "Display cancellation probe failed ($mode, $LASTEXITCODE)"
        }
        Get-Content -LiteralPath $logPath | Select-String 'display fence=|^PASS'
    }
} finally {
    Pop-Location
}
