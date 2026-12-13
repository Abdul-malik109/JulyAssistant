# Pull July Assistant diagnostic logs from the connected phone.
#
# Usage (from the repo root):
#   .\pull_july_logs.ps1
#   .\pull_july_logs.ps1 -Serial 192.168.1.50:5555
#
# Files are copied into .\debug_logs\ (gitignored) so they can be inspected or
# pasted directly into a bug-fix session. Nothing is uploaded anywhere.

param(
    [string]$Serial = "",
    [string]$Package = "com.july.assistant"
)

$ErrorActionPreference = "Stop"

function Resolve-Adb {
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $candidates = @()
    $props = Join-Path $PSScriptRoot "AndroidApp\local.properties"
    if (Test-Path $props) {
        $line = Get-Content $props | Where-Object { $_ -match '^sdk\.dir=' } | Select-Object -First 1
        if ($line) {
            $sdk = $line.Substring(8).Trim().Replace('\\', '\').Replace('\:', ':')
            $candidates += (Join-Path $sdk "platform-tools\adb.exe")
        }
    }
    $candidates += @(
        (Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"),
        "E:\Android\Sdk\platform-tools\adb.exe"
    )
    return ($candidates | Where-Object { Test-Path $_ } | Select-Object -First 1)
}

$adb = Resolve-Adb
if (-not $adb) {
    Write-Host "Could not find adb. Install Android platform-tools or add adb to PATH." -ForegroundColor Red
    exit 1
}

Write-Host "Checking for a connected device..." -ForegroundColor Cyan
$serials = & $adb devices |
    Select-Object -Skip 1 |
    Where-Object { $_ -match "\tdevice$" } |
    ForEach-Object { ($_ -split "\t")[0] }

if (-not $serials) {
    Write-Host "No authorized device found. Connect the phone, enable USB debugging and retry." -ForegroundColor Red
    exit 1
}

if ($Serial -eq "") {
    $Serial = $serials[0]
    if ($serials.Count -gt 1) {
        Write-Host "Several devices are connected; using $Serial. Override with -Serial." -ForegroundColor Yellow
    }
}

$adbArgs = @("-s", $Serial)
$remoteDir = "/sdcard/Android/data/$Package/files/logs"
$localDir = Join-Path $PSScriptRoot "debug_logs"

if (-not (Test-Path $localDir)) {
    New-Item -ItemType Directory -Path $localDir | Out-Null
}

$files = @(
    "july_flight_log.jsonl",
    "july_flight_log.1.jsonl",
    "last_failure_report.md",
    "manual_snapshot.md"
)

$pulled = 0
foreach ($file in $files) {
    $remote = "$remoteDir/$file"
    $isThere = & $adb @adbArgs shell "test -f '$remote' && echo yes || echo no"
    if ($isThere.Trim() -eq "yes") {
        Write-Host "Pulling $file ..." -ForegroundColor Green
        & $adb @adbArgs pull "$remote" (Join-Path $localDir $file) | Out-Null
        $pulled++
    } else {
        Write-Host "Skipping $file (not present yet)." -ForegroundColor DarkGray
    }
}

if ($pulled -eq 0) {
    Write-Host "No diagnostic files found on the phone yet. Use July once, then retry." -ForegroundColor Yellow
    exit 0
}

Write-Host ""
Write-Host "Done. $pulled file(s) copied to:" -ForegroundColor Cyan
Write-Host "  $localDir"
if (Test-Path (Join-Path $localDir "last_failure_report.md")) {
    Write-Host "Open last_failure_report.md to review the most recent failure." -ForegroundColor Cyan
}
