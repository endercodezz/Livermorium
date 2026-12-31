# Run from the repository root in the README build environment.
# Keep full client logs private. Export only benchmark counters and numeric traces.
param([switch]$Repeat, [switch]$Sodium, [switch]$GridOnly)
$ErrorActionPreference = "Stop"
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$out = ".tmp/weak-$stamp"
New-Item -ItemType Directory $out | Out-Null
$wrapper = if ($IsLinux) { "bash" } else { ".\gradlew.bat" }
$revision = git rev-parse HEAD
if ($LASTEXITCODE) { throw "Cannot identify the tested commit" }
"revision=$revision", "minecraft=26.4.1" | Set-Content "$out/system.txt"
if ([Environment]::OSVersion.Platform -eq [PlatformID]::Win32NT) {
    try {
        Get-CimInstance Win32_Processor | Select-Object Name,NumberOfLogicalProcessors |
            ConvertTo-Json | Add-Content "$out/system.txt"
        Get-CimInstance Win32_VideoController | Select-Object Name,DriverVersion |
            ConvertTo-Json | Add-Content "$out/system.txt"
        Get-CimInstance Win32_OperatingSystem | Select-Object Caption,Version,TotalVisibleMemorySize |
            ConvertTo-Json | Add-Content "$out/system.txt"
    } catch {
        Write-Warning "Hardware inventory unavailable. Supply CPU, GPU, driver, RAM and OS separately."
    }
} else {
    Write-Warning "Include CPU, GPU, driver, RAM and OS with the report."
}
$variants = if ($GridOnly) { @("grid", "local") } else { @("base", "budget", "local", "grid") }
if ($Sodium) {
    if (!(Test-Path .tmp/meta/sodium.jar)) { throw "Provide a compatible .tmp/meta/sodium.jar" }
    $variants += "sodium"
}
if ($Repeat) {
    $reverse = $variants.Clone()
    [array]::Reverse($reverse)
    $variants += $reverse
}
$index = 0
foreach ($variant in $variants) {
    $index++
    $suffix = "weak-$stamp-$index-$variant"
    $folder = ".tmp/gpu-run-bench-$suffix"
    if (Test-Path $folder) { throw "Use a fresh directory for $suffix" }
    $argsList = @("--project-cache-dir", ".tmp/project", "runClient", "-PgpuTest",
        "-PworldTest=bench", "-PstallProfile", "-PrunSuffix=$suffix")
    if ($IsLinux) { $argsList = @("gradlew") + $argsList }
    if ($variant -in "budget", "local", "grid") { $argsList += "-PchunkBudget" }
    if ($variant -in "local", "grid") { $argsList += "-PlocalChunks" }
    if ($variant -eq "grid") { $argsList += "-PsectionGrid" }
    if ($variant -eq "sodium") {
        New-Item -ItemType Directory -Force "$folder/mods" | Out-Null
        Copy-Item .tmp/meta/sodium.jar "$folder/mods/sodium.jar"
        if (Test-Path .tmp/meta/fabric-api.jar) { Copy-Item .tmp/meta/fabric-api.jar "$folder/mods/fabric-api.jar" }
    }
    $log = ".tmp/$suffix.log"
    Write-Host "Running $suffix"
    & $wrapper @argsList *> $log
    if ($LASTEXITCODE -ne 0 -or !(Select-String -Quiet -SimpleMatch "WORLD bench passed" $log)) {
        throw "Failed $suffix. Inspect $log locally."
    }
    $target = "$out/$index-$variant"
    New-Item -ItemType Directory $target | Out-Null
    Select-String -Path $log -Pattern 'WORLD (bench|delivery|grid|tracker|coverage|chunks|stalls|overlap|load-|flight-|view-).*' |
        ForEach-Object { $_.Matches[0].Value } | Set-Content "$target/counters.txt"
    foreach ($scene in "crowd", "wall", "load-16", "view-16", "flight-16", "load-32", "view-32", "flight-32") {
        Copy-Item "$folder/$scene.csv" "$target/$scene.csv"
    }
}
Compress-Archive -Path "$out/*" -DestinationPath "$out.zip"
Write-Host "Review $out.zip before sharing."
