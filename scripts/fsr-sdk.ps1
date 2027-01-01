# Fetches the three files of AMD's FSR SDK that FSR 3.1 needs and checks them.
# AMD's license: https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK/blob/v2.4.0/Kits/FidelityFX/docs/license.md
param([string]$Folder = (Join-Path $PSScriptRoot '../.tmp/fsr-sdk'))
$ErrorActionPreference = 'Stop'

$commit = '7539ae8b6568ad29ed78a753404351daf3b5cca7' # v2.4.0
$files = [ordered]@{
    'Kits/FidelityFX/docs/license.md' = '32357259b965d6a8001e9e508ba60eda6034027c5923a7d226ffbaff813c2bfb'
    'Kits/FidelityFX/signedbin/amd_fidelityfx_loader_vk.dll' = '38a56a01fb3565c0757d9f5c1e4e69de4b65e5f2e5769b323b200dc1f142bab9'
    'Kits/FidelityFX/signedbin/amd_fidelityfx_upscaler_vk.dll' = '4a7e895af6e0b615d40a84d59eb8c2b1054ad91cdd0c739567940270d51bdab7'
}

function Git { & git.exe -C $Folder @args; if ($LASTEXITCODE) { throw "git $($args[0]) failed" } }
function Test-Files {
    foreach ($name in $files.Keys) {
        $path = Join-Path $Folder $name
        if (!(Test-Path $path) -or (Get-FileHash $path -Algorithm SHA256).Hash -ne $files[$name]) { return $false }
    }
    return $true
}

if (!(Test-Files)) {
    if ((Test-Path $Folder) -and (Get-ChildItem $Folder -Force) -and !(Test-Path (Join-Path $Folder '.git'))) {
        throw "$Folder holds other files. Choose an empty folder."
    }
    New-Item -ItemType Directory -Force $Folder | Out-Null
    Git init --quiet
    # Exact bytes, whatever the user's own settings say.
    Git config core.autocrlf false
    Git config core.sparseCheckout true
    Git config core.sparseCheckoutCone false
    [IO.File]::WriteAllLines((Join-Path (Resolve-Path $Folder) '.git/info/sparse-checkout'), [string[]]($files.Keys | ForEach-Object { "/$_" }))
    # Only these files are downloaded, not the whole repository.
    Git fetch --quiet --depth 1 --filter=blob:none https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK.git $commit
    Git checkout --quiet --force FETCH_HEAD
    if (!(Test-Files)) { throw 'The FSR SDK does not match the expected hashes.' }
}
(Resolve-Path (Join-Path $Folder 'Kits/FidelityFX/signedbin')).Path
