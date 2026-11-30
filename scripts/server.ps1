param([ValidateSet('demo','full')][string]$Mode='demo', [switch]$Test)
$ErrorActionPreference='Stop'
$projectRoot=Split-Path $PSScriptRoot
if (-not $env:JAVA_HOME) {
    $jdk=Get-ChildItem 'C:/Program Files/Java' -Directory -Filter 'jdk-*' -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1
    if ($jdk) { $env:JAVA_HOME=$jdk.FullName }
}
$env:MAVEN_USER_HOME=Join-Path $projectRoot '.maven'
$repository=Join-Path $projectRoot '.maven/repository'
$envFile=Join-Path $projectRoot '.env'
if (Test-Path -LiteralPath $envFile) {
    foreach($line in Get-Content -LiteralPath $envFile) {
        if($line -match '^([A-Z][A-Z0-9_]*)=(.*)$') { [Environment]::SetEnvironmentVariable($Matches[1],$Matches[2],'Process') }
    }
}
Push-Location (Join-Path $projectRoot 'server')
try {
    if($Test) { & ./mvnw.cmd "-Dmaven.repo.local=$repository" test }
    else { & ./mvnw.cmd "-Dmaven.repo.local=$repository" spring-boot:run "-Dspring-boot.run.profiles=$Mode" }
    if($LASTEXITCODE -ne 0) { throw "Maven exited with $LASTEXITCODE" }
} finally { Pop-Location }
