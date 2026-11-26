# ==============================================================================
# Ket noi 1 luot toan bo Worker dang hoat dong giua 2 may (A <-> B) bang 1 lenh:
#   - Chieu B -> A (chay tren may B):
#       .\scripts\connect-workers.ps1 -ToMaster <IP_MAY_A>
#   - Chieu nguoc lai A -> B (chay tren may A de Master A keo toan bo Worker B):
#       .\scripts\connect-workers.ps1 -FromPeer <IP_MAY_B>
#   - Dua toan bo Worker may nay ve Master cuc bo (localhost):
#       .\scripts\connect-workers.ps1 -Local
# ==============================================================================
[CmdletBinding(DefaultParameterSetName = 'PushToMaster')]
param(
    [Parameter(ParameterSetName = 'PushToMaster', Mandatory = $true, Position = 0)]
    [Alias('MasterAddress')]
    [string]$ToMaster,

    [Parameter(ParameterSetName = 'PullFromPeer', Mandatory = $true)]
    [Alias('PeerAddress')]
    [string]$FromPeer,

    [Parameter(ParameterSetName = 'ReconnectLocal', Mandatory = $true)]
    [switch]$Local,

    [ValidateRange(1,65535)][int]$MasterPort = 5000,
    [ValidateRange(1,65535)][int]$MasterHttpPort = 8080,
    [ValidateRange(1,65535)][int]$LocalHttpPort = 8080,
    [ValidateRange(1,65535)][int]$PeerHttpPort = 8080,
    [string]$WorkerAddress = 'auto',
    [string]$MasterHost = 'auto',
    [string]$Ports = '',
    [ValidateRange(2,60)][int]$WaitSeconds = 10,
    [switch]$OpenUI,
    [switch]$Json,
    [string]$JarPath = ''
)

$ErrorActionPreference = 'Stop'

$ProjectRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
if ([string]::IsNullOrWhiteSpace($JarPath)) {
    $JarPath = Join-Path $ProjectRoot 'target\distributed-task-scheduling-1.0.0.jar'
}
if (-not (Test-Path -LiteralPath $JarPath)) {
    throw "Khong tim thay file JAR tai '$JarPath'. Hay chay mvn package hoac .\scripts\run-all.ps1 truoc."
}

$ActiveWorkersDir = Join-Path $ProjectRoot 'data\active-workers'
$cliArgs = @(
    "-Dpbl4.activeWorkersDir=$ActiveWorkersDir",
    '-cp', $JarPath,
    'com.pbl4.app.ClusterConnectorCli',
    '--masterPort', "$MasterPort",
    '--masterHttpPort', "$MasterHttpPort",
    '--localHttpPort', "$LocalHttpPort",
    '--peerHttpPort', "$PeerHttpPort",
    '--waitSeconds', "$WaitSeconds",
    '--workerHost', $WorkerAddress,
    '--masterHost', $MasterHost
)

if (-not [string]::IsNullOrWhiteSpace($Ports)) {
    $cliArgs += @('--ports', $Ports)
}
if ($Json) {
    $cliArgs += '--json'
}

switch ($PSCmdlet.ParameterSetName) {
    'PushToMaster' {
        $cliArgs += @('--to-master', $ToMaster.Trim())
    }
    'PullFromPeer' {
        $cliArgs += @('--from-peer', $FromPeer.Trim())
    }
    'ReconnectLocal' {
        $cliArgs += '--local'
    }
}

Push-Location $ProjectRoot
try {
    & java @cliArgs
    $code = $LASTEXITCODE
} finally {
    Pop-Location
}

if ($code -eq 0 -and $OpenUI -and $PSCmdlet.ParameterSetName -eq 'PushToMaster') {
    $remoteUiUrl = "http://$($ToMaster.Trim()):5173"
    Write-Host ">>> Dang mo Web UI chung cua Master tai $remoteUiUrl ..." -ForegroundColor Green
    Start-Process $remoteUiUrl
}

if ($code -ne 0 -and -not $Json) {
    Write-Host ''
    Write-Host 'Meo khac phuc nhanh Firewall 2 chieu (chay PowerShell Admin tren ca 2 may):' -ForegroundColor Yellow
    Write-Host '  .\scripts\setup-lan-firewall.ps1 -PeerAddress <IP_MAY_DOI_TAC>' -ForegroundColor Cyan
}

exit $code
