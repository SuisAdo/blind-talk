param(
  [Parameter(Mandatory=$true)][ValidateSet('export-feedback','import-reviews','publish','resume','verify','withdrawals')][string]$Command,
  [Parameter(Mandatory=$true)][string]$Owner,
  [ValidateSet('demo','full')][string]$Mode='demo',
  [string]$Directory='.data/quality', [string]$File='review-queue.json',
  [string]$Reviewer='', [string]$Release='', [string]$DatabaseUrl=''
)
$ErrorActionPreference='Stop'
$projectRoot=Split-Path $PSScriptRoot
$qualityRoot=[IO.Path]::GetFullPath((Join-Path $projectRoot $Directory))
if(-not $qualityRoot.StartsWith($projectRoot+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)){throw '质量数据目录必须在本项目内'}
if($Mode -eq 'full') {
  $envFile=Join-Path $projectRoot '.env'
  if(Test-Path -LiteralPath $envFile) {
    foreach($line in Get-Content -LiteralPath $envFile){if($line -match '^([A-Z][A-Z0-9_]*)=(.*)$'){[Environment]::SetEnvironmentVariable($Matches[1],$Matches[2],'Process')}}
  }
}
if(-not $env:JAVA_HOME) {
  $jdk=Get-ChildItem -LiteralPath (Join-Path $projectRoot '.data/p0') -Directory -Filter 'zulu21*' -ErrorAction SilentlyContinue | Select-Object -First 1
  if($jdk){$env:JAVA_HOME=$jdk.FullName}
}
$java=if($env:JAVA_HOME){Join-Path $env:JAVA_HOME 'bin/java.exe'}else{(Get-Command java -ErrorAction Stop).Source}
$jar=Join-Path $projectRoot 'server/target/blind-talk-0.1.0.jar'
if(-not(Test-Path -LiteralPath $jar)){throw '请先完成后端 package'}
$javaArgs=@('-jar',$jar,'--spring.main.web-application-type=none',"--spring.profiles.active=$Mode", "--blind.quality-command=$Command","--blind.quality-owner=$Owner","--blind.quality-dir=$qualityRoot","--blind.quality-file=$File","--blind.quality-reviewer=$Reviewer","--blind.quality-release=$Release")
if($DatabaseUrl){$javaArgs+="--spring.datasource.url=$DatabaseUrl"}
Push-Location (Join-Path $projectRoot 'server')
try { & $java @javaArgs; if($LASTEXITCODE -ne 0){throw "质量命令失败（$LASTEXITCODE），已有成功记录保留，可按原请求继续"} }
finally {Pop-Location}
