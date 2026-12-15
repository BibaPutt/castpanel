# CastPanel test runner (WH016 B3) — Windows.
#   .\run_all.ps1                 fast suite (unit + lint + build + e2e fast)
#   .\run_all.ps1 -T21            + 10-minute lock test (needs live-capable phone)
#   .\run_all.ps1 -Soak           + soak (CASTPANEL_SOAK_SEC, default 7200)
#   .\run_all.ps1 -Emulator       + T-13 emulator smokes (API 29/26 if images present)
#   .\run_all.ps1 -Quick          harness quick mode
# JDK is pinned via org.gradle.java.home (gradle.properties) — never override here.
param(
    [switch]$T21,
    [switch]$Soak,
    [switch]$Emulator,
    [switch]$Quick,
    [string]$Serial = "",
    [int]$SoakSec = 7200
)
$ErrorActionPreference = "Stop"
# gradlew.bat needs a java to boot (org.gradle.java.home pins the daemon JVM
# to the same path); set JAVA_HOME to that pin only if unset.
if (-not $env:JAVA_HOME) { $env:JAVA_HOME = "C:\Program Files\Microsoft\jdk-21.0.12.101-hotspot" }
$Root = $PSScriptRoot            # tests\
$Android = Join-Path $Root "..\android"
$Apk = Join-Path $Android "app\build\outputs\apk\debug\app-debug.apk"

Push-Location $Android
try {
    & .\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug --console=plain
    if ($LASTEXITCODE -ne 0) { throw "gradle failed ($LASTEXITCODE)" }
} finally { Pop-Location }

if (Test-Path $Apk) {
    $adbArgs = @()
    if ($Serial) { $adbArgs += @("-s", $Serial) }
    & adb @adbArgs install -r $Apk
    & adb @adbArgs forward tcp:8790 tcp:8790 | Out-Null
}

$env:CASTPANEL_SERIAL = $Serial
if ($Quick)  { $env:CASTPANEL_QUICK = "1" }
if ($T21)    { $env:CASTPANEL_T21 = "1" }
if ($Soak)   { $env:CASTPANEL_SOAK = "1"; $env:CASTPANEL_SOAK_SEC = "$SoakSec" }

$Py = "python"
if (-not (Get-Command python -ErrorAction SilentlyContinue)) {
    $Py = "C:\Users\purpo\AppData\Local\Programs\Python\Python313\python.exe"
}
& $Py (Join-Path $Root "e2e\test_p0_e2e.py")
$HarnessExit = $LASTEXITCODE

if ($Emulator) {
    # T-13: boot headless AVDs when their system images are installed.
    $Sdk = "C:\Users\purpo\Documents\Anubis\project\android-sdk"
    $Emu = Join-Path $Sdk "emulator\emulator.exe"
    $AvdMgr = Join-Path $Sdk "cmdline-tools\latest\bin\avdmanager.bat"
    foreach ($Api in 29, 26) {
        $Img = Join-Path $Sdk "system-images\android-$Api\google_apis\x86_64"
        if (-not (Test-Path $Img)) {
            Write-Host "[T-13] API $Api image missing — BLOCKED (install via sdkmanager)"
            continue
        }
        $AvdName = "castpanel-api$Api"
        $AvdDir = Join-Path $env:USERPROFILE ".android\avd\$AvdName.avd"
        if (-not (Test-Path $AvdDir)) {
            "no" | & $AvdMgr create avd -n $AvdName -k "system-images;android-$Api;google_apis;x86_64" -d pixel_5 2>&1 | Out-Null
        }
        if (-not (Test-Path $AvdDir)) { Write-Host "[T-13] API $Api AVD create failed — BLOCKED"; continue }
        $Proc = Start-Process -FilePath $Emu -ArgumentList @("-avd", $AvdName, "-no-window", "-no-audio", "-gpu", "swiftshader_indirect") -PassThru -WindowStyle Hidden
        & adb wait-for-device
        $Boot = ""
        for ($i = 0; $i -lt 60; $i++) {
            $Boot = (& adb shell getprop sys.boot_completed 2>$null).Trim()
            if ($Boot -eq "1") { break }
            Start-Sleep -Seconds 3
        }
        $DevSerial = (& adb devices | Select-String "emulator-\d+\s+device" | ForEach-Object { ($_ -split "\s+")[0] } | Select-Object -First 1)
        if ($Boot -eq "1" -and $DevSerial) {
            $env:CASTPANEL_EMU_SERIAL = $DevSerial
            & $Py -c "import os,sys; sys.path.insert(0, r'$Root\e2e'); import test_p0_e2e as H; H.t13_emulator('')"
        } else {
            Write-Host "[T-13] API $Api emulator did not finish booting — BLOCKED"
        }
        if ($DevSerial) { & adb -s $DevSerial emu kill 2>$null | Out-Null }
        if ($Proc -and -not $Proc.HasExited) { Stop-Process -Id $Proc.Id -Force -ErrorAction SilentlyContinue }
    }
}

exit $HarnessExit
