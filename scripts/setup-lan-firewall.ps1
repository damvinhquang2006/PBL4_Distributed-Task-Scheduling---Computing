# ==============================================================================
# Mo quy tac Windows Firewall 2 chieu cho cum PBL4 (Radmin VPN / LAN).
# Chay 1 lan bang PowerShell Run as Administrator tren ca may A va may B.
# ==============================================================================
param(
    [string]$PeerAddress = '26.0.0.0/8',
    [string]$RuleName = 'PBL4 Distributed Cluster (Master, UI, Workers)'
)

$ErrorActionPreference = 'Stop'

$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$principal = [Security.Principal.WindowsPrincipal]::new($identity)
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    Write-Host '[CAN QUYEN ADMIN] Hay mo PowerShell bang "Run as Administrator" roi chay lai lenh nay:' -ForegroundColor Red
    Write-Host "  .\scripts\setup-lan-firewall.ps1 -PeerAddress '$PeerAddress'" -ForegroundColor Cyan
    exit 1
}

$existing = Get-NetFirewallRule -DisplayName $RuleName -ErrorAction SilentlyContinue
if ($existing) {
    Remove-NetFirewallRule -DisplayName $RuleName
}

New-NetFirewallRule `
    -DisplayName $RuleName `
    -Direction Inbound `
    -Action Allow `
    -Protocol TCP `
    -LocalPort @('5000', '8080', '5173', '5101-5264') `
    -RemoteAddress $PeerAddress `
    -Profile Any | Out-Null

Write-Host ">>> Da mo Windows Firewall TCP 5000, 8080, 5173, 5101-5264 cho '$PeerAddress'!" -ForegroundColor Green
Write-Host '    (Cho phep ket noi 2 chieu: Worker <-> Master, Master <-> Peer API, va Web UI chung)' -ForegroundColor Gray
