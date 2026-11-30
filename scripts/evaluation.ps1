param(
  [Parameter(Mandatory=$true)][ValidateSet('create','inspect','execute','resume','retry-unknown','retry-failed','report','export-report')][string]$Command,
  [Parameter(Mandatory=$true)][string]$Owner,
  [ValidateSet('demo','full')][string]$Mode='demo',
  [string]$Directory='.data/quality', [string]$File='plans/evaluation.json',
  [string]$Run='', [string]$Unit='', [switch]$Live, [string]$DatabaseUrl='',
  [string]$Report='', [string]$RequestId='', [string]$ExpectedAttempt='', [string]$Reason=''
)
$ErrorActionPreference='Stop'
$projectRoot=Split-Path $PSScriptRoot
$qualityRoot=[IO.Path]::GetFullPath((Join-Path $projectRoot $Directory))
if(-not $qualityRoot.StartsWith($projectRoot+[IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)){throw '评测文件目录必须在本项目内'}
if($Live -and $Command -notin @('execute','resume')){throw 'Live 仅用于显式执行或续跑'}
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
$javaArgs=@('-jar',$jar,'--spring.main.web-application-type=none',"--spring.profiles.active=$Mode",
  "--blind.evaluation-command=$Command","--blind.evaluation-owner=$Owner","--blind.quality-dir=$qualityRoot",
  "--blind.evaluation-file=$File","--blind.evaluation-run=$Run","--blind.evaluation-unit=$Unit",
  "--blind.evaluation-live=$($Live.IsPresent.ToString().ToLowerInvariant())",
  "--blind.evaluation-report=$Report","--blind.evaluation-request=$RequestId","--blind.evaluation-expected-attempt=$ExpectedAttempt","--blind.evaluation-reason=$Reason")
if($DatabaseUrl){$javaArgs+="--spring.datasource.url=$DatabaseUrl"}
Push-Location (Join-Path $projectRoot 'server')
try { & $java @javaArgs; if($LASTEXITCODE -ne 0){throw "评测命令失败（$LASTEXITCODE）；先 inspect 查看数据库，不自动重发"} }
finally {Pop-Location}
