<#
.SYNOPSIS
  Lets your phone reach Pear Lite's remote-control server through Windows Firewall.
.DESCRIPTION
  Adds private-network inbound rules for the phone remote (TCP 8765 + UDP discovery 8766).
  Run this once in an Administrator PowerShell. Requires nothing else; harmless to re-run.
  Remove them with:  .\allow-firewall.ps1 -Remove
.EXAMPLE
  Start-Process powershell -Verb RunAs -ArgumentList '-ExecutionPolicy Bypass -File "C:\path\to\allow-firewall.ps1"'
#>
param([switch]$Remove)

$ErrorActionPreference = 'Stop'

$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
    throw 'Run this from an Administrator PowerShell (right-click the Start button, then "Terminal (Admin)").'
}

$rules = @(
    @{ Name = 'Pear Lite phone remote (TCP)'; Protocol = 'TCP'; Port = 8765 },
    @{ Name = 'Pear Lite phone remote (UDP discovery)'; Protocol = 'UDP'; Port = 8766 }
)

foreach ($r in $rules) {
    if ($Remove) {
        $existing = Get-NetFirewallRule -DisplayName $r.Name -ErrorAction SilentlyContinue
        if ($existing) { Remove-NetFirewallRule -DisplayName $r.Name; Write-Host "Removed: $($r.Name)" }
        else { Write-Host "Not present: $($r.Name)" }
    } else {
        $existing = Get-NetFirewallRule -DisplayName $r.Name -ErrorAction SilentlyContinue
        if ($existing) {
            Write-Host "Already allowed: $($r.Name)"
        } else {
            New-NetFirewallRule -DisplayName $r.Name -Direction Inbound -Action Allow -Protocol $r.Protocol `
                -LocalPort $r.Port -Profile Private -Description 'Pear Lite — control music from the Pear Lite Remote Android app on your phone.' | Out-Null
            Write-Host "Allowed: $($r.Name) ($($r.Protocol)/$($r.Port), private networks)"
        }
    }
}

if (-not $Remove) {
    Write-Host ''
    Write-Host 'Done. The phone must be on the same Wi-Fi as this PC.' -ForegroundColor Green
    Write-Host 'If Windows showed a firewall prompt when Pear Lite first started, "Allow" does the same thing.'
}
