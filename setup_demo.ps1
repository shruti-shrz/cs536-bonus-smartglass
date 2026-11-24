# EcoLens demo setup: run from the SmartGlassStream folder with the glasses and phone plugged in over USB
# (USB debugging on, "Allow" tapped on both). Usage:  powershell -ExecutionPolicy Bypass -File setup_demo.ps1
$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
$adb  = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$apk  = "$root\app\build\outputs\apk\debug\app-debug.apk"
$pkg  = "com.cs536.smartglassstream"
$sw   = [Diagnostics.Stopwatch]::StartNew()
function Step($msg) { Write-Host ("[{0,5:N0}s] {1}" -f $sw.Elapsed.TotalSeconds, $msg) -ForegroundColor Cyan }

if (-not (Test-Path $apk)) { throw "APK not found at $apk - build it first (gradlew assembleDebug)." }

Step "Finding devices"
$serials = & $adb devices | Select-Object -Skip 1 | Where-Object { $_ -match "\sdevice$" } | ForEach-Object { ($_ -split "\s+")[0] }
$unauth  = & $adb devices | Where-Object { $_ -match "unauthorized" }
if ($unauth) { throw "A device is unauthorized - unlock it and tap 'Allow' on the USB debugging popup, then rerun." }
$glasses = $null; $phone = $null
foreach ($s in $serials) {
    $model = (& $adb -s $s shell getprop ro.product.model).Trim()
    $w = 0; if ((& $adb -s $s shell wm size) -match "(\d+)x(\d+)") { $w = [int]$Matches[1] }
    Write-Host "  $s  model=$model"
    # The glasses have a small landscape display; a phone is portrait and much wider than 640 px.
    if ($model -match "Air|INMO|glass" -or ($w -gt 0 -and $w -le 720 -and -not $glasses)) { $glasses = $s } else { $phone = $s }
}
if (-not $glasses) { throw "Glasses not found. Check the USB cable and that USB debugging is on." }
Write-Host "  glasses = $glasses   phone = $(if ($phone) { $phone } else { 'not connected (optional)' })"

Step "Installing app on glasses (can take a few minutes)"
& $adb -s $glasses install -r $apk
& $adb -s $glasses shell pm grant $pkg android.permission.CAMERA
if ($phone) {
    Step "Installing app on phone"
    & $adb -s $phone install -r $apk
}

Step "Connecting devices to the laptop over USB"
& $adb -s $glasses reverse tcp:5000 tcp:5000 | Out-Null
if ($phone) { & $adb -s $phone reverse tcp:5000 tcp:5000 | Out-Null }

Step "Starting laptop server (new window)"
Start-Process powershell -ArgumentList "-NoExit", "-Command", "cd '$root\server'; python -u ecolens_server.py"
$ready = $false
for ($i = 0; $i -lt 90 -and -not $ready; $i++) {
    Start-Sleep -Seconds 1
    try { Invoke-WebRequest -UseBasicParsing -TimeoutSec 2 http://127.0.0.1:5000/detections | Out-Null; $ready = $true } catch {}
}
if (-not $ready) { throw "Server did not start - check the server window for errors." }
Start-Sleep -Seconds 12   # YOLO finishes loading a few seconds after the web server is up

Step "Opening apps"
& $adb -s $glasses shell input keyevent KEYCODE_WAKEUP
& $adb -s $glasses shell am start -n "$pkg/.StreamerActivity" --es server 127.0.0.1 | Out-Null
if ($phone) {
    & $adb -s $phone shell input keyevent KEYCODE_WAKEUP
    & $adb -s $phone shell am start -n "$pkg/.ViewerActivity" --es server 127.0.0.1 | Out-Null
}
Step "Ready. Close the server window to stop the demo."
