# ==============================================================================
# Dong bo file JAR tu may Master sang may nay (khac phuc lech phien ban JAR):
#   .\scripts\sync-jar.ps1 -FromMaster <IP_MAY_MASTER>
# ==============================================================================
param(
    [Parameter(Mandatory = $true, Position = 0)]
    [string]$FromMaster,
    [ValidateRange(1,65535)][int]$MasterHttpPort = 8080,
    [string]$JarPath = ''
)

$ErrorActionPreference = 'Stop'
$ProjectRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
if ([string]::IsNullOrWhiteSpace($JarPath)) {
    $JarPath = Join-Path $ProjectRoot 'target\distributed-task-scheduling-1.0.0.jar'
}

$masterHost = $FromMaster.Trim()
$statusUrl = "http://${masterHost}:${MasterHttpPort}/api/status"
$jarUrl = "http://${masterHost}:${MasterHttpPort}/api/cluster/jar"

Write-Host ">>> Kiem tra Master tai $statusUrl ..." -ForegroundColor Cyan
$status = Invoke-RestMethod -Uri $statusUrl -TimeoutSec 5 -ErrorAction Stop
$expectedSha = $status.jarSha256

Write-Host '>>> Dang dung tien trinh PBL4 cu tren may nay de giai phong khoa file JAR...' -ForegroundColor Yellow
& (Join-Path $PSScriptRoot 'stop-all.ps1') -Quiet
Start-Sleep -Milliseconds 500

$targetDir = Split-Path -Parent $JarPath
if (-not (Test-Path -LiteralPath $targetDir)) {
    New-Item -ItemType Directory -Force -Path $targetDir | Out-Null
}
$tempJar = "$JarPath.download"

Write-Host ">>> Dang tai file JAR chuan tu Master ($jarUrl)..." -ForegroundColor Cyan
Invoke-WebRequest -Uri $jarUrl -OutFile $tempJar -UseBasicParsing -TimeoutSec 60 -ErrorAction Stop

$actualSha = (Get-FileHash -LiteralPath $tempJar -Algorithm SHA256).Hash.ToLowerInvariant()
if ($expectedSha -and $actualSha -ne $expectedSha.ToLowerInvariant()) {
    Remove-Item -LiteralPath $tempJar -Force -ErrorAction SilentlyContinue
    throw "SHA256 khong khop! Expected=$expectedSha Actual=$actualSha"
}

Move-Item -LiteralPath $tempJar -Destination $JarPath -Force
Write-Host ">>> Dong bo JAR THANH CONG! SHA256: $actualSha" -ForegroundColor Green
Write-Host "    Buoc tiep theo: chay lai cum Worker va noi vao Master:" -ForegroundColor White
Write-Host "      .\scripts\run-all.ps1 -NoUI" -ForegroundColor Cyan
Write-Host "      .\scripts\connect-workers.ps1 -ToMaster $masterHost" -ForegroundColor Cyan
