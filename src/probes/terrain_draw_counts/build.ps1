param(
    [Parameter(Mandatory)] [string]$Jdk,
    [Parameter(Mandatory)] [string]$OutputDirectory
)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$root = (Resolve-Path "$PSScriptRoot/../../..").Path
$cache = Join-Path ([Environment]::GetFolderPath('UserProfile')) '.gradle/caches/modules-2/files-2.1'
$asm = (Get-ChildItem "$cache/org.ow2.asm/asm/9.11" -Recurse -Filter 'asm-9.11.jar').FullName
$commons = (Get-ChildItem "$cache/org.ow2.asm/asm-commons/9.11" -Recurse -Filter 'asm-commons-9.11.jar').FullName
$minecraft = (Get-Item "$root/build/moddev/artifacts/minecraft-patched-26.3.0.95-merged.jar").FullName
$distMarkers = (Get-ChildItem "$cache/net.neoforged/mergetool/2.0.7" -Recurse -Filter '*-api.jar').FullName
$out = (New-Item -ItemType Directory -Force -Path $OutputDirectory).FullName
$marks = (New-Item -ItemType Directory -Force -Path "$out/marks-classes").FullName
$agent = (New-Item -ItemType Directory -Force -Path "$out/agent-classes").FullName
$hostRun = (New-Item -ItemType Directory -Force -Path "$out/host").FullName

& "$Jdk/bin/javac.exe" --release 25 -d $marks "$PSScriptRoot/TerrainDrawCounts.java"
& "$Jdk/bin/jar.exe" --create --file "$out/marks.jar" -C $marks probe
& "$Jdk/bin/javac.exe" --release 25 -cp "$marks;$asm;$commons" -d $agent "$PSScriptRoot/TerrainDrawCountsAgent.java"
Set-Content -LiteralPath "$out/manifest.mf" -Value 'Premain-Class: probe.TerrainDrawCountsAgent' -Encoding ascii
Push-Location $agent
try {
    & "$Jdk/bin/jar.exe" -xf $asm org
    & "$Jdk/bin/jar.exe" -xf $commons org
    & "$Jdk/bin/jar.exe" --create --file "$out/counts.jar" --manifest "$out/manifest.mf" org probe
} finally {
    Pop-Location
}

Copy-Item -LiteralPath "$out/marks.jar" -Destination "$hostRun/marks.jar" -Force
& "$Jdk/bin/javac.exe" --release 25 -cp "$marks;$minecraft;$distMarkers" -d $hostRun "$PSScriptRoot/TerrainDrawCountsHost.java"
& "$Jdk/bin/java.exe" "-javaagent:$out/counts.jar=$hostRun" -cp "$hostRun;$minecraft" probe.TerrainDrawCountsHost
$rows = @(Import-Csv "$hostRun/terrain-draw-counts.csv" | Select-Object -Property layer,accepted,indexed,bytes,acceptedIndexed,acceptedBytes |
    ConvertTo-Csv | Select-Object -Skip 1)
$expected = @(
    '"SOLID","1","0","0","0","0"'
    '"TRANSLUCENT","0","1","20","0","0"'
    '"SOLID","1","1","20","1","20"'
    '"TRANSLUCENT","0","0","0","0","0"'
    '"SOLID","0","0","0","0","0"'
    '"UNATTRIBUTED","1","0","20","0","0"'
    '"SOLID","1","0","0","0","0"'
    '"SOLID","1","2","40","1","20"'
    '"TRANSLUCENT","0","1","20","0","0"'
)
if ($rows.Count -ne $expected.Count -or ($rows -join '|') -cne ($expected -join '|')) {
    throw "Unexpected vanilla indexed draw counts: $($rows -join '; ')"
}
"-javaagent:$out/counts.jar=$out"
