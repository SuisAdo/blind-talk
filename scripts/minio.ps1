param([ValidateSet('build','run')][string]$Mode='run')
$ErrorActionPreference='Stop'
$projectRoot=Split-Path $PSScriptRoot
$tools=Join-Path $projectRoot '.data/recovery/tools'
$tag='RELEASE.2025-09-07T16-13-09Z'
$sourceHash='91ff05ab9a16274ae07b364eb0f4e27a1bc904d4f45d7386d9910cbe8635875d'
$goFile='go1.27.4.windows-amd64.zip'
$goHash='178ab98950ac69ab25069307dc6ade79f3816e414cce95b4da166a115cde1e7e'
function VerifiedDownload($url,$path,$hash) {
    if(-not(Test-Path -LiteralPath $path)){Invoke-WebRequest $url -OutFile $path -TimeoutSec 180}
    if((Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLower() -ne $hash){throw "Checksum mismatch: $path"}
}
if($Mode -eq 'build') {
    New-Item -ItemType Directory -Force $tools | Out-Null
    VerifiedDownload "https://go.dev/dl/$goFile" (Join-Path $tools 'go.zip') $goHash
    VerifiedDownload "https://codeload.github.com/minio/minio/zip/refs/tags/$tag" (Join-Path $tools 'minio-source.zip') $sourceHash
    if(-not(Test-Path "$tools/go/bin/go.exe")){Expand-Archive -LiteralPath "$tools/go.zip" -DestinationPath $tools}
    if(-not(Test-Path "$tools/minio-$tag/go.mod")){Expand-Archive -LiteralPath "$tools/minio-source.zip" -DestinationPath $tools}
    $env:GOPATH=Join-Path $tools 'gopath';$env:GOCACHE=Join-Path $tools 'gocache';$env:CGO_ENABLED='0'
    $proxy=[System.Net.WebRequest]::GetSystemWebProxy().GetProxy([uri]'https://proxy.golang.org')
    if($proxy.Host -ne 'proxy.golang.org'){$env:HTTPS_PROXY=$proxy.AbsoluteUri;$env:HTTP_PROXY=$proxy.AbsoluteUri}
    Push-Location "$tools/minio-$tag"
    try { & "$tools/go/bin/go.exe" build -trimpath -o "$tools/minio.exe" .; if($LASTEXITCODE -ne 0){throw 'MinIO build failed'} }
    finally { Pop-Location }
    @{sourceTag=$tag;sourceZipSha256=$sourceHash;goArchive=$goFile;goArchiveSha256=$goHash;binarySha256=(Get-FileHash "$tools/minio.exe" -Algorithm SHA256).Hash} | ConvertTo-Json | Set-Content "$tools/minio-provenance.json"
    return
}
if(-not(Test-Path "$tools/minio.exe")){throw 'Run scripts/minio.ps1 -Mode build first'}
$envFile=Join-Path $projectRoot '.env'
if(Test-Path -LiteralPath $envFile) {
    foreach($line in Get-Content -LiteralPath $envFile) {
        if($line -match '^MINIO_USER=(.*)$'){$env:MINIO_ROOT_USER=$Matches[1]}
        if($line -match '^MINIO_PASSWORD=(.*)$'){$env:MINIO_ROOT_PASSWORD=$Matches[1]}
    }
}
if(-not $env:MINIO_ROOT_USER){$env:MINIO_ROOT_USER='blindtalk'}
if(-not $env:MINIO_ROOT_PASSWORD){$env:MINIO_ROOT_PASSWORD='blindtalk-local-storage'}
# Loopback development service, built from upstream source; not a vendor release binary.
& "$tools/minio.exe" server (Join-Path $projectRoot '.data/minio') --address 127.0.0.1:9018 --console-address 127.0.0.1:9019
exit $LASTEXITCODE
