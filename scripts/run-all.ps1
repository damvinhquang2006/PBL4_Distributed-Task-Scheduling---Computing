# ==============================================================================
# Khoi dong toan bo he thong chi bang 1 lenh trong 1 PowerShell (hoat dong tren ca may A va may B):
#   1. Master Server (TCP 5000, REST API 8080, bind 0.0.0.0, che do nen headless)
#   2. Cum Worker cuc bo cua may nay (cong 5101.., bind 0.0.0.0, machineId duy nhat theo may)
#   3. Web UI ReactJS/Vite (cong 5173, bind 0.0.0.0) va tu dong mo trinh duyet localhost
# ==============================================================================
param(
    [ValidateRange(1,64)][int]$WorkerCount = 3,
    [ValidateRange(1,65535)][int]$MasterPort = 5000,
    [ValidateRange(1,65535)][int]$HttpPort = 8080,
    [ValidateRange(1,65535)][int]$UiPort = 5173,
    [ValidateRange(1,65535)][int]$StartWorkerPort = 5101,
    [string]$BindAddress = '0.0.0.0',
    [ValidateSet('RESOURCE_AWARE','ROUND_ROBIN','LEAST_LOADED')][string]$Policy = 'ROUND_ROBIN',
    [string]$MachineId = '',
    [string]$MachineName = [Environment]::MachineName,
    [ValidateRange(1,1024)][int]$HostParallelism = [Math]::Max(1, [Environment]::ProcessorCount - 1),
    [ValidateRange(1,4)][int]$Capacity = 1,
    [string]$ConnectToMaster = '',
    [ValidateRange(1,65535)][int]$RemoteMasterPort = 5000,
    [switch]$StartPaused,
    [switch]$NoUI,
    [switch]$NoBrowser,
    [switch]$Build,
    [switch]$Foreground,
    [switch]$KeepExisting,
    [switch]$WithUI, # Giữ tương thích ngược với cú pháp cũ (mặc định đã bật UI)
    [ValidateSet('dual','wal')][string]$StorageMode = 'dual',
    [string]$SqlitePath = '',
    [string]$JarPath = ''
)

$ErrorActionPreference = 'Stop'

function Quote-WinArg([string]$Arg) {
    if ($null -eq $Arg -or $Arg.Length -eq 0) { return '""' }
    if ($Arg -notmatch '[\s"&|<>^()]') { return $Arg }
    $escaped = $Arg -replace '(\\*)"', '$1$1\"'
    $escaped = $escaped -replace '(\\+)$', '$1$1'
    return '"' + $escaped + '"'
}

function Join-WinArgs([string[]]$ArgsList) {
    return (($ArgsList | ForEach-Object { Quote-WinArg $_ }) -join ' ')
}

function Get-DetectedNetworkInfo {
    $radmin = $null
    $lan = $null
    try {
        foreach ($nic in [Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()) {
            if ($nic.OperationalStatus -ne [Net.NetworkInformation.OperationalStatus]::Up) { continue }
            $label = ($nic.Name + ' ' + $nic.Description).ToLowerInvariant()
            $isVirtual = $label -match 'vmware|virtual|hyper-v|vethernet|wsl|docker|vbox'
            $isRadminName = $label -match 'radmin'
            foreach ($uni in $nic.GetIPProperties().UnicastAddresses) {
                if ($uni.Address.AddressFamily -ne [Net.Sockets.AddressFamily]::InterNetwork) { continue }
                $ip = $uni.Address.ToString()
                if ($ip -eq '127.0.0.1' -or $ip.StartsWith('169.254.')) { continue }
                if ($isRadminName -or $ip.StartsWith('26.')) {
                    if (-not $radmin) { $radmin = $ip }
                } elseif (-not $isVirtual) {
                    if (-not $lan) { $lan = $ip }
                }
            }
        }
    } catch { }
    return [ordered]@{ Radmin = $radmin; Lan = $lan }
}

function Resolve-RouteLocalIP([string]$TargetHost, [int]$TargetPort) {
    if ([string]::IsNullOrWhiteSpace($TargetHost) -or $TargetHost -eq '127.0.0.1' -or $TargetHost -eq 'localhost') {
        return '127.0.0.1'
    }
    $udp = $null
    try {
        $udp = [Net.Sockets.UdpClient]::new()
        $udp.Connect($TargetHost, $TargetPort)
        $localIp = ([Net.IPEndPoint]$udp.Client.LocalEndPoint).Address.ToString()
        if ($localIp -and $localIp -ne '0.0.0.0' -and $localIp -ne '127.0.0.1') {
            return $localIp
        }
    } catch {
    } finally {
        if ($udp) { $udp.Dispose() }
    }
    $net = Get-DetectedNetworkInfo
    if ($net.Radmin) { return $net.Radmin }
    if ($net.Lan) { return $net.Lan }
    return '127.0.0.1'
}

function Read-LogTail([string]$Path, [int]$Lines = 15) {
    if (Test-Path -LiteralPath $Path) {
        return (Get-Content -LiteralPath $Path -Tail $Lines -ErrorAction SilentlyContinue) -join "`n"
    }
    return ''
}

function Wait-HttpReady([string]$Url, [int]$TimeoutSeconds, [System.Diagnostics.Process]$WatchProc, [string]$OutLog, [string]$ErrLog) {
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if ($WatchProc -and $WatchProc.HasExited) {
            $errTail = Read-LogTail $ErrLog 20
            $outTail = Read-LogTail $OutLog 20
            throw "Tien trinh da thoat som (exit=$($WatchProc.ExitCode)).`n--- STDERR ---`n$errTail`n--- STDOUT ---`n$outTail"
        }
        try {
            $resp = Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec 2 -ErrorAction Stop
            if ($resp.StatusCode -ge 200 -and $resp.StatusCode -lt 500) {
                return $true
            }
        } catch { }
        Start-Sleep -Milliseconds 250
    }
    return $false
}

$ProjectRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
if ([string]::IsNullOrWhiteSpace($JarPath)) {
    $JarPath = Join-Path $ProjectRoot 'target\distributed-task-scheduling-1.0.0.jar'
}
if ($StartWorkerPort + $WorkerCount - 1 -gt 65535) {
    throw "Dai cong Worker ($StartWorkerPort..$($StartWorkerPort + $WorkerCount - 1)) vuot qua 65535."
}

if ([string]::IsNullOrWhiteSpace($MachineId)) {
    $sanitized = ($MachineName.ToLowerInvariant() -replace '[^a-z0-9._-]', '-').Trim('-')
    if ([string]::IsNullOrWhiteSpace($sanitized)) { $sanitized = 'pbl4-node' }
    if ($sanitized.Length -gt 48) { $sanitized = $sanitized.Substring(0, 48) }
    $MachineId = $sanitized
} elseif ($MachineId -notmatch '^[a-zA-Z0-9._-]{1,64}$') {
    throw 'MachineId chi duoc chua 1-64 ky tu [a-zA-Z0-9._-].'
}

$DataRoot = Join-Path $ProjectRoot 'data'
$MasterDataDir = Join-Path $DataRoot ("master-$MasterPort")
$ActiveWorkersDir = Join-Path $DataRoot 'active-workers'
$LogsDir = Join-Path $DataRoot 'logs'
$RuntimeFile = Join-Path $DataRoot 'runtime-pids.json'
New-Item -ItemType Directory -Force -Path $MasterDataDir, $ActiveWorkersDir, $LogsDir | Out-Null

Write-Host '==================================================================' -ForegroundColor Cyan
Write-Host "   KHOI DONG NHANH CUM PBL4 TRONG 1 POWERSHELL ($MachineName)" -ForegroundColor Cyan
Write-Host '==================================================================' -ForegroundColor Cyan

# 0. Dung tien trinh PBL4 cu neu khong bat -KeepExisting de tranh xung dot cong & khoa file JAR
if (-not $KeepExisting) {
    & (Join-Path $PSScriptRoot 'stop-all.ps1') -Quiet
}

# 1. Kiem tra / bien dich JAR
if ($Build -or -not (Test-Path -LiteralPath $JarPath)) {
    $mvnCmd = Get-Command mvn -ErrorAction SilentlyContinue
    if (-not $mvnCmd) {
        throw "Khong tim thay file JAR tai '$JarPath' va may nay chua cai Maven. Hay chep file JAR tu may build sang."
    }
    Write-Host '>>> Dang bien dich va dong goi JAR (mvn package -DskipTests=true)...' -ForegroundColor Yellow
    Push-Location $ProjectRoot
    try {
        & mvn package -DskipTests=true
        if ($LASTEXITCODE -ne 0) { throw 'Bien dich Maven that bai!' }
    } finally {
        Pop-Location
    }
}

$javaCmd = Get-Command java -ErrorAction SilentlyContinue
if (-not $javaCmd) { throw 'Khong tim thay Java (JDK 21+) trong PATH.' }
$JavaExe = $javaCmd.Source

$netInfo = Get-DetectedNetworkInfo
$startedPids = New-Object System.Collections.Generic.List[int]

try {
    # 2. Khoi dong Master Server (che do nen headless, bind 0.0.0.0)
    $masterOutLog = Join-Path $LogsDir "master-$MasterPort.out.log"
    $masterErrLog = Join-Path $LogsDir "master-$MasterPort.err.log"
    $masterLock = Join-Path $MasterDataDir 'master-supervisor.lock'

    $masterArgs = @(
        "-Dpbl4.activeWorkersDir=$ActiveWorkersDir",
        '-cp', $JarPath,
        'com.pbl4.app.ProcessSupervisor',
        '--restartLimit', '5',
        '--maxBackoffSeconds', '30',
        '--ownershipFile', $masterLock,
        '--',
        'com.pbl4.app.MasterApp',
        '--headless',
        '--port', "$MasterPort",
        '--httpPort', "$HttpPort",
        '--bindHost', $BindAddress,
        '--policy', $Policy,
        '--dataDir', $MasterDataDir,
        '--storage', $StorageMode
    )
    if (-not [string]::IsNullOrWhiteSpace($SqlitePath)) {
        $masterArgs += @('--sqlitePath', $SqlitePath)
    }

    Write-Host "[1/3] Khoi dong Master (TCP :$MasterPort | API :$HttpPort | Policy: $Policy)..." -ForegroundColor Green
    $masterProc = Start-Process -FilePath $JavaExe `
        -ArgumentList (Join-WinArgs $masterArgs) `
        -WorkingDirectory $ProjectRoot `
        -WindowStyle Hidden `
        -RedirectStandardOutput $masterOutLog `
        -RedirectStandardError $masterErrLog `
        -PassThru
    $startedPids.Add($masterProc.Id)

    $masterReady = Wait-HttpReady "http://127.0.0.1:$HttpPort/api/status" 60 $masterProc $masterOutLog $masterErrLog
    if (-not $masterReady) {
        throw "Master API (http://127.0.0.1:$HttpPort/api/status) khong phan hoi trong 60s. Xem log: $masterErrLog"
    }
    Write-Host "      -> Master SAN SANG (PID=$($masterProc.Id))" -ForegroundColor DarkGreen

    # 3. Khoi dong cum Workers cuc bo (bind 0.0.0.0 de san sang nhan ket noi ca localhost va LAN/Radmin)
    $targetMasterHost = if ([string]::IsNullOrWhiteSpace($ConnectToMaster)) { '127.0.0.1' } else { $ConnectToMaster.Trim() }
    $targetMasterPort = if ([string]::IsNullOrWhiteSpace($ConnectToMaster)) { $MasterPort } else { $RemoteMasterPort }
    $advertisedWorkerHost = Resolve-RouteLocalIP $targetMasterHost $targetMasterPort

    $workerOutLog = Join-Path $LogsDir "workers-$MachineId-$StartWorkerPort.out.log"
    $workerErrLog = Join-Path $LogsDir "workers-$MachineId-$StartWorkerPort.err.log"

    $workerArgs = @(
        "-Dpbl4.activeWorkersDir=$ActiveWorkersDir",
        '-cp', $JarPath,
        'com.pbl4.app.WorkerProcessSupervisor',
        '--count', "$WorkerCount",
        '--groups', '1',
        '--startPort', "$StartWorkerPort",
        '--host', $advertisedWorkerHost,
        '--bindHost', $BindAddress,
        '--masterHost', $targetMasterHost,
        '--masterPort', "$targetMasterPort",
        '--machineId', $MachineId,
        '--machineName', $MachineName,
        '--hostParallelism', "$HostParallelism",
        '--capacity', "$Capacity",
        '--restartLimit', '5',
        '--maxBackoffSeconds', '30'
    )
    if ($StartPaused) { $workerArgs += '--startPaused' }

    $endWorkerPort = $StartWorkerPort + $WorkerCount - 1
    Write-Host "[2/3] Khoi dong $WorkerCount Workers ($MachineId | ports $StartWorkerPort-$endWorkerPort -> Master ${targetMasterHost}:${targetMasterPort})..." -ForegroundColor Yellow
    $workerProc = Start-Process -FilePath $JavaExe `
        -ArgumentList (Join-WinArgs $workerArgs) `
        -WorkingDirectory $ProjectRoot `
        -WindowStyle Hidden `
        -RedirectStandardOutput $workerOutLog `
        -RedirectStandardError $workerErrLog `
        -PassThru
    $startedPids.Add($workerProc.Id)

    $registeredCount = 0
    if ($targetMasterHost -eq '127.0.0.1' -and $targetMasterPort -eq $MasterPort) {
        $regDeadline = (Get-Date).AddSeconds(20)
        while ((Get-Date) -lt $regDeadline) {
            if ($workerProc.HasExited) {
                $errTail = Read-LogTail $workerErrLog 20
                $outTail = Read-LogTail $workerOutLog 20
                throw "Tien trinh Worker da thoat som (exit=$($workerProc.ExitCode)).`n--- STDERR ---`n$errTail`n--- STDOUT ---`n$outTail"
            }
            try {
                $snap = Invoke-RestMethod -Uri "http://127.0.0.1:$HttpPort/api/cluster" -TimeoutSec 2 -ErrorAction Stop
                $onlineForMachine = @($snap.workers | Where-Object { $_.machineId -eq $MachineId -and $_.status -ne 'OFFLINE' })
                $registeredCount = $onlineForMachine.Count
                if ($registeredCount -ge $WorkerCount) { break }
            } catch { }
            Start-Sleep -Milliseconds 250
        }
        Write-Host "      -> Workers REGISTERED $registeredCount/$WorkerCount (PID=$($workerProc.Id))" -ForegroundColor DarkGreen
    } else {
        Start-Sleep -Seconds 2
        Write-Host "      -> Da khoi chay $WorkerCount Workers toi Master $targetMasterHost`:$targetMasterPort (PID=$($workerProc.Id))" -ForegroundColor DarkGreen
    }

    # 4. Khoi dong Web UI (ReactJS + Vite)
    $uiProc = $null
    $uiOutLog = Join-Path $LogsDir "ui-$UiPort.out.log"
    $uiErrLog = Join-Path $LogsDir "ui-$UiPort.err.log"
    $uiReady = $false

    if (-not $NoUI) {
        $FrontendDir = Join-Path $ProjectRoot 'frontend'
        $nodeCmd = Get-Command node -ErrorAction SilentlyContinue
        $npmCmd = Get-Command npm -ErrorAction SilentlyContinue

        if (-not $nodeCmd) {
            Write-Warning 'Khong tim thay Node.js tren may nay; bo qua khoi dong Vite Web UI cuc bo (Master + Workers van hoat dong binh thuong).'
        } else {
            if (-not (Test-Path -LiteralPath (Join-Path $FrontendDir 'node_modules'))) {
                if (-not $npmCmd) {
                    Write-Warning 'Thieu frontend/node_modules va khong co npm; bo qua khoi dong Web UI.'
                } else {
                    Write-Host '>>> Dang cai dat dependencies Frontend (npm install)...' -ForegroundColor Cyan
                    Push-Location $FrontendDir
                    try { & npm install } finally { Pop-Location }
                }
            }

            $viteBin = Join-Path $FrontendDir 'node_modules\vite\bin\vite.js'
            if (Test-Path -LiteralPath $viteBin) {
                Write-Host "[3/3] Khoi dong Web UI (Vite | http://localhost:$UiPort | bind $BindAddress)..." -ForegroundColor Cyan
                $viteArgs = @($viteBin, '--host', $BindAddress, '--port', "$UiPort", '--strictPort')
                $uiProc = Start-Process -FilePath $nodeCmd.Source `
                    -ArgumentList (Join-WinArgs $viteArgs) `
                    -WorkingDirectory $FrontendDir `
                    -WindowStyle Hidden `
                    -RedirectStandardOutput $uiOutLog `
                    -RedirectStandardError $uiErrLog `
                    -PassThru
                $startedPids.Add($uiProc.Id)

                $uiReady = Wait-HttpReady "http://127.0.0.1:$UiPort" 20 $uiProc $uiOutLog $uiErrLog
                if ($uiReady) {
                    Write-Host "      -> Web UI SAN SANG (PID=$($uiProc.Id))" -ForegroundColor DarkGreen
                } else {
                    Write-Warning "Web UI chua phan hoi trong 20s. Xem log: $uiErrLog"
                }
            } else {
                Write-Warning "Khong tim thay Vite tai '$viteBin'; bo qua khoi dong Web UI."
            }
        }
    }

    # 5. Luu thong tin tien trinh de stop-all.ps1 dung sach se
    $runtimeState = [ordered]@{
        startedAt = (Get-Date).ToString('o')
        machineId = $MachineId
        machineName = $MachineName
        masterPort = $MasterPort
        httpPort = $HttpPort
        uiPort = $UiPort
        workerCount = $WorkerCount
        startWorkerPort = $StartWorkerPort
        radminAddress = $netInfo.Radmin
        lanAddress = $netInfo.Lan
        pids = [ordered]@{
            masterSupervisor = $masterProc.Id
            workerSupervisor = $workerProc.Id
            ui = $(if ($uiProc) { $uiProc.Id } else { $null })
        }
        logs = [ordered]@{
            masterOut = $masterOutLog
            masterErr = $masterErrLog
            workerOut = $workerOutLog
            workerErr = $workerErrLog
            uiOut = $uiOutLog
            uiErr = $uiErrLog
        }
    }
    $runtimeState | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath $RuntimeFile -Encoding UTF8

    # 6. Mo thang trinh duyet vao trang Web Demo localhost
    $localUiUrl = "http://localhost:$UiPort"
    if ($uiReady -and -not $NoBrowser -and -not $NoUI) {
        Write-Host "`n>>> Dang mo trinh duyet tai $localUiUrl ..." -ForegroundColor Green
        Start-Process $localUiUrl
    }

    $shareIp = if ($netInfo.Radmin) { $netInfo.Radmin } elseif ($netInfo.Lan) { $netInfo.Lan } else { '<IP_MAY_NAY>' }

    Write-Host ''
    Write-Host '==================================================================' -ForegroundColor Cyan
    Write-Host '   HE THONG DA SAN SANG! (CHAY TRON GOI TRONG 1 POWERSHELL)' -ForegroundColor Green
    Write-Host '==================================================================' -ForegroundColor Cyan
    Write-Host "  May hien tai   : $MachineName (machineId: $MachineId)" -ForegroundColor White
    if ($netInfo.Radmin) {
        Write-Host "  IP Radmin VPN  : $($netInfo.Radmin)" -ForegroundColor Green
    }
    if ($netInfo.Lan) {
        Write-Host "  IP LAN / Wi-Fi : $($netInfo.Lan)" -ForegroundColor Gray
    }
    Write-Host "  Web UI Demo    : $localUiUrl" -ForegroundColor Green
    Write-Host "  Web UI qua mang: http://${shareIp}:$UiPort" -ForegroundColor Gray
    Write-Host "  Master API     : http://localhost:$HttpPort/api (TCP :$MasterPort)" -ForegroundColor Gray
    Write-Host "  Workers cuc bo : $WorkerCount Workers (ports $StartWorkerPort-$endWorkerPort)" -ForegroundColor Gray
    Write-Host "  Thu muc log    : $LogsDir" -ForegroundColor DarkGray
    Write-Host '------------------------------------------------------------------' -ForegroundColor DarkCyan
    Write-Host '  KET NOI 2 MAY CHI BANG 1 CAU LENH:' -ForegroundColor Yellow
    Write-Host '  1) Chieu B -> A (chay tren may B de noi toan bo Worker B vao Master A):' -ForegroundColor White
    Write-Host '     .\scripts\connect-workers.ps1 -ToMaster <IP_MAY_A>' -ForegroundColor Cyan
    Write-Host '  2) Chieu nguoc A -> B (chay tren may A de Master A keo toan bo Worker B):' -ForegroundColor White
    Write-Host '     .\scripts\connect-workers.ps1 -FromPeer <IP_MAY_B>' -ForegroundColor Cyan
    Write-Host '  3) Dua toan bo Worker cua may nay quay ve Master cuc bo:' -ForegroundColor White
    Write-Host '     .\scripts\connect-workers.ps1 -Local' -ForegroundColor Cyan
    Write-Host '  4) Tat toan bo Master, Workers & Web UI:' -ForegroundColor White
    Write-Host '     .\scripts\stop-all.ps1' -ForegroundColor Yellow
    Write-Host '==================================================================' -ForegroundColor Cyan

    if ($Foreground) {
        Write-Host "`nChe do Foreground dang bat. Nhan Ctrl+C de dung toan bo cum..." -ForegroundColor Yellow
        try {
            while ($true) { Start-Sleep -Seconds 2 }
        } finally {
            Write-Host "`nDang dung toan bo cum..." -ForegroundColor Yellow
            & (Join-Path $PSScriptRoot 'stop-all.ps1')
        }
    }
} catch {
    Write-Host "`n[LOI KHOI DONG] $($_.Exception.Message)" -ForegroundColor Red
    foreach ($procId in $startedPids) {
        Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue
    }
    exit 1
}
