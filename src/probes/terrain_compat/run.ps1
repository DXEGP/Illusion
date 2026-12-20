param(
    [Parameter(Mandatory)][string]$ClientArgs,
    [Parameter(Mandatory)][string]$SeedGame,
    [Parameter(Mandatory)][string]$ResultsRoot,
    [Parameter(Mandatory)][string]$Java,
    [switch]$OitReadback,
    [switch]$CompileOnly
)

$ErrorActionPreference = 'Stop'
$project = (Resolve-Path "$PSScriptRoot/../../..").Path
$javaPath = (Resolve-Path -LiteralPath $Java).Path
$javac = Join-Path (Split-Path $javaPath) 'javac.exe'
$sourceArgs = @(Get-Content -LiteralPath $ClientArgs)
$classpathIndex = [array]::IndexOf($sourceArgs, '"-classpath"') + 1
if ($classpathIndex -eq 0) { throw 'Missing development client classpath' }
$classpath = $sourceArgs[$classpathIndex].Trim('"').Replace('\\', '\')
$modFolders = $sourceArgs | Where-Object { $_.StartsWith('"-Dfml.modFolders=') }
if (!$modFolders) { throw 'Missing development mod folders' }

$stamp = Get-Date -Format 'yyyyMMdd-HHmmss-fff'
$null = New-Item -ItemType Directory -Path $ResultsRoot -Force
$results = (New-Item -ItemType Directory -Path "$ResultsRoot/terrain-compat-$stamp").FullName
$classes = (New-Item -ItemType Directory -Path "$results/classes").FullName
$source = if ($OitReadback) { 'OitReadbackProbe.java' } else { 'TerrainCompatibilityProbe.java' }
& $javac -proc:none -cp $classpath -d $classes (Join-Path $PSScriptRoot $source)
if ($LASTEXITCODE -ne 0) { throw "Terrain compatibility probe did not compile ($results)" }
if ($CompileOnly) {
    "Compiled $classes"
    return
}

$mutex = [Threading.Mutex]::new($false, 'Local\DXRMC_TerrainSectionBuildRoute')
try {
    try { $null = $mutex.WaitOne() } catch [Threading.AbandonedMutexException] {}
    $clients = Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'" | Where-Object {
        $_.CommandLine -match 'DXRMC' -and $_.CommandLine -match 'net\.neoforged\.devlaunch\.Main|gradle-wrapper.jar.*runClient|terrain.*\.args'
    }
    if ($clients) { throw 'Project client is active' }

    $game = (New-Item -ItemType Directory "$results/game").FullName
    Copy-Item -LiteralPath "$SeedGame/config", "$SeedGame/saves", "$SeedGame/options.txt", "$SeedGame/dxrmc" -Destination $game -Recurse
    $options = Get-Content -LiteralPath "$game/options.txt" -Raw
    $settings = [ordered]@{
        preferredGraphicsBackend = '"d3d12"'
        improvedTransparency = 'false'
        graphicsPreset = '"custom"'
        inactivityFpsLimit = '"never"'
        dxrMcDlss = 'false'
        dxrMcFrameGeneration = '0'
        dxrMcSrBackend = 'NONE'
        dxrMcReflex = 'off'
        dxrMcAaMode = '0'
    }
    foreach ($setting in $settings.GetEnumerator()) {
        $options = $options -replace ('(?m)^' + $setting.Key + ':[^\r\n]*\r?\n?'), ''
        $options = $options.TrimEnd() + [Environment]::NewLine + $setting.Key + ':' + $setting.Value
    }
    $config = Get-Content -LiteralPath "$game/config/dxr_mc-client.toml" -Raw
    $config = $config -replace '(?m)^(\s*frameGeneration\s*=\s*)"[^"]+"', '${1}"OFF"'
    $config = $config -replace '(?m)^(\s*backend\s*=\s*)"[^"]+"', '${1}"NONE"'
    $config = $config -replace '(?m)^(\s*(?:temporalJitter|temporalChain|pixCapture|pixTimingCapture)\s*=\s*)true', '${1}false'
    Set-Content -LiteralPath "$game/config/dxr_mc-client.toml" -Encoding utf8NoBOM -NoNewline -Value $config
    Set-Content -LiteralPath "$game/options.txt" -Encoding utf8NoBOM -NoNewline -Value $options
    $stagedNative = Join-Path $project 'build/generated/native/MCDR.dll'
    $loadedNative = Join-Path $game 'dxrmc/MCDR.dll'
    $stagedHash = (Get-FileHash -LiteralPath $stagedNative).Hash
    Copy-Item -LiteralPath $stagedNative -Destination $loadedNative -Force

    $argsPath = "$results/client.args"
    $javaArgs = for ($index = 0; $index -lt $sourceArgs.Count; $index++) {
        $line = $sourceArgs[$index]
        if ($line -match '^"?-javaagent:|^"?-Dmeasure\.|^"?-XX:StartFlightRecording') { continue }
        if ($line -eq $modFolders) {
            $line.TrimEnd('"') + ';dxr_mc%%' + $classes.Replace('\', '\\') + '"'
        } elseif ($index -eq $classpathIndex) {
            '"' + ($classpath + ';' + $classes).Replace('\', '\\') + '"'
        } else {
            $line
        }
    }
    Set-Content -LiteralPath $argsPath -Encoding utf8NoBOM -Value $javaArgs
    "Terrain compatibility results $results"
    $launch = @{
        FilePath = $javaPath
        ArgumentList = ('"@' + $argsPath + '"')
        WorkingDirectory = $game
        PassThru = $true
        WindowStyle = 'Hidden'
        RedirectStandardOutput = "$results/stdout.log"
        RedirectStandardError = "$results/stderr.log"
    }
    $process = Start-Process @launch
    if (!$process.WaitForExit(180000)) {
        if (!$process.CloseMainWindow() -or !$process.WaitForExit(16000)) { throw "Test client failed to close ($results)" }
        throw "Terrain compatibility check timed out ($results)"
    }

    $native = Get-FileHash -LiteralPath $loadedNative
    $native | ConvertTo-Json | Set-Content -LiteralPath "$results/native.json"
    if ($native.Hash -ne $stagedHash) { throw "Loaded DLL differs from copyNative output ($results)" }
    $log = "$game/logs/latest.log"
    $backend = @(Select-String -LiteralPath $log -Pattern 'Using graphics backend Direct3D 12')
    if ($OitReadback) {
        $events = @(Select-String -LiteralPath $log -Pattern 'oit-check/.*OIT (sample|readback passed)')
        @($backend; $events).Line | Set-Content -LiteralPath "$results/events.log"
        if ($process.ExitCode -ne 0 -or $backend.Count -eq 0 -or $events.Count -ne 7 -or
                $events[-1].Line -notmatch 'OIT readback passed') {
            throw "OIT pixel readback failed ($results)"
        }
        return
    }
    $events = @(Select-String -LiteralPath $log -Pattern 'terrain-compat/.*(Frame \d+ stage |Mixed section |Terrain compatibility passed)')
    @($backend; $events).Line | Set-Content -LiteralPath "$results/events.log"
    $stages = @($events | Where-Object Line -Match 'Frame \d+ stage ')
    $mixed = @($events | Where-Object Line -Match 'Mixed section ')
    $passed = @($events | Where-Object Line -Match 'Terrain compatibility passed \(12 frames, 12 custom, 48 direct\)')
    if ($process.ExitCode -ne 0 -or $backend.Count -ne 1 -or $stages.Count -ne 60 -or $mixed.Count -ne 2 -or $passed.Count -ne 1) {
        throw "Terrain compatibility check failed, exit $($process.ExitCode) ($results)"
    }
    @($backend; $mixed; $passed).Line
} finally {
    $mutex.ReleaseMutex()
    $mutex.Dispose()
}
