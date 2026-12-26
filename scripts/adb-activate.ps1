param(
    [string]$AdbPath = "adb",
    [string]$Serial = "",
    [switch]$EnableTcp5555
)

$ErrorActionPreference = "Stop"

$pkg = "com.waimaihub.app"
$comp = "$pkg/com.waimaihub.app.companion.WaimaiCompanionService"

function Invoke-Adb {
    param([string[]]$ArgsList)
    if ($Serial -ne "") {
        & $AdbPath -s $Serial @ArgsList
    } else {
        & $AdbPath @ArgsList
    }
}

Write-Host "[1/3] Checking connected ADB device..." -ForegroundColor Cyan
Invoke-Adb @("get-state") | Out-Null

Write-Host "[2/3] Granting WRITE_SECURE_SETTINGS to $pkg..." -ForegroundColor Cyan
Invoke-Adb @("shell", "pm grant $pkg android.permission.WRITE_SECURE_SETTINGS")

Write-Host "[3/3] Enabling WaimaiCompanionService (preserving existing accessibility services)..." -ForegroundColor Cyan
$cur = (Invoke-Adb @("shell", "settings get secure enabled_accessibility_services") | Out-String).Trim()
if ([string]::IsNullOrWhiteSpace($cur) -or $cur -eq "null") {
    $next = $comp
} elseif ((":${cur}:") -like "*:${comp}:*") {
    $next = $cur
} else {
    $next = "${cur}:${comp}"
}
Invoke-Adb @("shell", "settings put secure enabled_accessibility_services '$next'")
Invoke-Adb @("shell", "settings put secure accessibility_enabled 1")

if ($EnableTcp5555) {
    Write-Host "[Optional] Enabling local adbd TCP 5555..." -ForegroundColor Cyan
    Invoke-Adb @("tcpip", "5555")
}

Write-Host "Done! WaimaiHub WRITE_SECURE_SETTINGS and companion service are now active." -ForegroundColor Green
