param(
  [switch]$Mock,
  [int]$Port = 3721
)

$ErrorActionPreference = "Stop"
Set-Location "$PSScriptRoot\pc-engine"

$env:WAIMAI_PORT = "$Port"
if ($Mock) {
  $env:WAIMAI_MOCK = "1"
  Write-Host "[WaimaiHub] Starting in MOCK demo mode on http://127.0.0.1:$Port ..." -ForegroundColor Yellow
} else {
  $env:WAIMAI_MOCK = "0"
  Write-Host "[WaimaiHub] Starting in LIVE mode on http://127.0.0.1:$Port ..." -ForegroundColor Green
}

cmd /c npm run start
