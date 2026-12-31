# Run from the repository root with the build environment described in README.
param([ValidateSet("bench", "image", "life", "batches", "speed", "terrain", "features", "materials", "fade")][string[]]$World = @("image", "life", "batches", "bench"))
$ErrorActionPreference = "Stop"
$wrapper = if ($IsLinux) { "bash" } else { ".\gradlew.bat" }
foreach ($test in $World) {
    foreach ($variant in "base", "sodium") {
        $folder = ".tmp/gpu-run-$test-$variant/mods"
        New-Item -ItemType Directory -Force $folder | Out-Null
        $expected = if ($variant -eq "sodium") { @("fabric-api.jar", "sodium.jar") } else { @() }
        foreach ($file in Get-ChildItem $folder -Filter "*.jar") {
            if ($file.Name -notin $expected) { throw "Unexpected mod $file" }
        }
        foreach ($mod in $expected) {
            if (Test-Path "$folder/$mod") {
                if ((Get-FileHash "$folder/$mod").Hash -ne (Get-FileHash ".tmp/meta/$mod").Hash) {
                    throw "Different $mod already installed in $folder"
                }
            } else {
                Copy-Item -LiteralPath ".tmp/meta/$mod" -Destination $folder
            }
        }
        $arguments = @("--project-cache-dir", ".tmp/project", "runClient", "-PgpuTest",
            "-PworldTest=$test", "-PrunSuffix=$variant")
        if ($IsLinux) { $arguments = @("gradlew") + $arguments }
        $log = ".tmp/$test-$variant.log"
        & $wrapper @arguments | Tee-Object -FilePath $log
        if ($LASTEXITCODE -ne 0 -or !(Select-String -Quiet -SimpleMatch "WORLD $test passed" $log)) {
            throw "$test failed with $variant. See $log"
        }
    }
}
