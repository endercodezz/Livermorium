# Fetches the three files of NVIDIA's DLSS SDK that the Windows build needs and checks them.
# Running it means that you accept NVIDIA's license: https://github.com/NVIDIA/DLSS/blob/v310.9.16/LICENSE.txt
param([string]$Folder = (Join-Path $PSScriptRoot '../.tmp/dlss-sdk'))
$ErrorActionPreference = 'Stop'

$commit = '9981c6350dc58c0ce21f024fd65e31e851c31689' # v310.9.16
$files = [ordered]@{
    'LICENSE.txt' = 'd4216e39ebef5f9b50a6712ebb37beeb5379862a67733a9999c651f21592aaf0'
    'lib/Windows_x86_64/rel/nvngx_dlss.dll' = 'd00b5b0ab29c3ca101b70c3a5ecb3a01b7ef33766a3383a28a18623083e6123e'
    'lib/Windows_x86_64/x64/nvsdk_ngx_d.lib' = 'bc43df9ec032004fde681d3e3afd01cde239e03a0125b822e88674c84287f99c'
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
    Git fetch --quiet --depth 1 --filter=blob:none https://github.com/NVIDIA/DLSS.git $commit
    Git checkout --quiet --force FETCH_HEAD
    if (!(Test-Files)) { throw 'The DLSS SDK does not match the expected hashes.' }
}
(Resolve-Path $Folder).Path
