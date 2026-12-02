$ErrorActionPreference = 'Stop'
$projectRoot = (Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
$report = Join-Path $projectRoot 'build/reports/terrain-validation/runtime-classpath.txt'
& "$projectRoot/gradlew.bat" -p $projectRoot --offline --console=plain -I "$PSScriptRoot/classpath.init.gradle" writeTerrainProbeClasspath | Out-Host
if ($LASTEXITCODE -ne 0) { throw 'Gradle could not resolve the probe runtime classpath' }
(Get-Content -LiteralPath $report -Raw -Encoding utf8).Trim()
