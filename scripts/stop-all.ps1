# ==============================================================================
# Script tat toan bo tien trinh Master, Workers, Supervisors va Web UI an toan
# ==============================================================================
param(
    [switch]$Quiet
)

$ProjectRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$RuntimeFile = Join-Path $ProjectRoot 'data\runtime-pids.json'
$ActiveWorkersDir = Join-Path $ProjectRoot 'data\active-workers'
$FrontendPathPattern = Join-Path $ProjectRoot 'frontend'

if (-not $Quiet) {
    Write-Host '>>> Dang tim va dung toan bo tien trinh Master, Workers va Web UI...' -ForegroundColor Yellow
}

$trackedIds = New-Object System.Collections.Generic.HashSet[int]
if (Test-Path -LiteralPath $RuntimeFile) {
    try {
        $meta = Get-Content -LiteralPath $RuntimeFile -Raw | ConvertFrom-Json
        foreach ($prop in @('masterSupervisor', 'workerSupervisor', 'ui')) {
            $val = $meta.pids.$prop
            if ($null -ne $val -and [int]$val -gt 0) {
                [void]$trackedIds.Add([int]$val)
            }
        }
    } catch { }
}

$allProcs = Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object {
    $cmd = $_.CommandLine
    if ($trackedIds.Contains([int]$_.ProcessId)) { return $true }
    if ([string]::IsNullOrWhiteSpace($cmd)) { return $false }
    return (
        $cmd -like '*com.pbl4.app.ProcessSupervisor*' -or
        $cmd -like '*com.pbl4.app.WorkerProcessSupervisor*' -or
        $cmd -like '*com.pbl4.app.MasterApp*' -or
        $cmd -like '*com.pbl4.app.WorkerApp*' -or
        $cmd -like '*com.pbl4.app.ClusterLauncher*' -or
        $cmd -like '*com.pbl4.app.WorkerClusterLauncher*' -or
        $cmd -like '*distributed-task-scheduling*' -or
        ($cmd -like '*vite*' -and ($cmd -like "*$FrontendPathPattern*" -or $cmd -like '*--port 5173*'))
    )
}

# Dung Supervisor truoc de chung khong tu khoi dong lai tien trinh con trong luc tat
$supervisors = @($allProcs | Where-Object {
    $_.CommandLine -like '*ProcessSupervisor*' -or $_.CommandLine -like '*WorkerProcessSupervisor*'
})
$others = @($allProcs | Where-Object {
    $_.CommandLine -notlike '*ProcessSupervisor*' -and $_.CommandLine -notlike '*WorkerProcessSupervisor*'
})

$stoppedCount = 0
foreach ($group in @($supervisors, $others)) {
    foreach ($p in $group) {
        if ($p.ProcessId -eq $PID) { continue }
        if (-not $Quiet) {
            Write-Host ("  |-- Dung tien trinh PID {0} ({1})" -f $p.ProcessId, $p.Name) -ForegroundColor Red
        }
        Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
        $stoppedCount++
    }
    if ($group.Count -gt 0) {
        Start-Sleep -Milliseconds 300
    }
}

if (Test-Path -LiteralPath $RuntimeFile) {
    Remove-Item -LiteralPath $RuntimeFile -Force -ErrorAction SilentlyContinue
}

# Don dep file active-workers cua cac PID da dung
if (Test-Path -LiteralPath $ActiveWorkersDir) {
    foreach ($file in (Get-ChildItem -LiteralPath $ActiveWorkersDir -Filter 'pid-*.json' -ErrorAction SilentlyContinue)) {
        try {
            $doc = Get-Content -LiteralPath $file.FullName -Raw | ConvertFrom-Json
            $alive = Get-Process -Id ([int]$doc.pid) -ErrorAction SilentlyContinue
            if (-not $alive) {
                Remove-Item -LiteralPath $file.FullName -Force -ErrorAction SilentlyContinue
            }
        } catch {
            Remove-Item -LiteralPath $file.FullName -Force -ErrorAction SilentlyContinue
        }
    }
}

if (-not $Quiet) {
    if ($stoppedCount -gt 0) {
        Write-Host ">>> Da dung an toan $stoppedCount tien trinh!" -ForegroundColor Green
    } else {
        Write-Host 'Khong tim thay tien trinh Master/Worker/UI nao dang chay.' -ForegroundColor Gray
    }
}
