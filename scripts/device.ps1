param([ValidateSet('info','install','launch','capture','instrument','diagnose','smoke')][string]$Action = 'info', [string]$DeviceSerial = '')
$ErrorActionPreference = 'Stop'
$taskRoot = Split-Path $PSScriptRoot -Parent
$adb = Join-Path $taskRoot '.toolchain/android-sdk/platform-tools/adb.exe'
$artifacts = Join-Path $taskRoot 'artifacts'
New-Item -ItemType Directory -Force -Path $artifacts | Out-Null
$connected = @(& $adb devices | Select-Object -Skip 1 | ForEach-Object { if ($_ -match '^(\S+)\s+device$' -and $Matches[1] -notlike 'emulator-*') { $Matches[1] } })
if ($Action -eq 'install' -and !$DeviceSerial) {
    if (!$connected.Count) { throw 'No authorized phones connected.' }
    $apk = Join-Path $taskRoot 'artifacts/submarine-latest.apk'
    if (!(Test-Path -LiteralPath $apk)) { throw 'Build the APK first.' }
    foreach ($phone in $connected) {
        $phoneUser = (& $adb -s $phone shell am get-current-user).Trim()
        if ($phoneUser -notmatch '^\d+$') { throw "Cannot determine user on $phone" }
        Write-Output "Installing on $phone"
        & $adb -s $phone install --user $phoneUser -r $apk
        if ($LASTEXITCODE -ne 0) { throw "Installation failed on $phone. Existing data has not been removed." }
    }
    return
}
if (!$DeviceSerial) {
    if ($connected.Count -ne 1) { throw 'For this action with multiple phones, specify -DeviceSerial.' }
    $DeviceSerial = $connected[0]
}
$deviceTarget = @('-s',$DeviceSerial)
$deviceUser = (& $adb @deviceTarget shell am get-current-user).Trim()
if ($deviceUser -notmatch '^\d+$') { throw 'Cannot determine the current Android user.' }
function Read-SubmarineLayout {
    $focus = (& $adb @deviceTarget shell dumpsys window | Select-String 'mCurrentFocus=') -join "`n"
    if ($focus -notmatch 'app.submarine') { throw 'Submarine must be visible before UI testing.' }
    & $adb @deviceTarget shell uiautomator dump /data/local/tmp/submarine-layout.xml | Out-Null
    & $adb @deviceTarget pull /data/local/tmp/submarine-layout.xml "$artifacts/layout.xml" 2>$null | Out-Null
    [xml](Get-Content -Raw -Encoding utf8 "$artifacts/layout.xml")
}
function Tap-Node($Node) {
    if (!$Node) { throw 'Expected UI element is missing.' }
    $bounds = [regex]::Matches($Node.bounds,'\d+') | ForEach-Object { [int]$_.Value }
    if ($bounds.Count -ne 4) { throw 'Invalid UI bounds.' }
    $x = [int](($bounds[0]+$bounds[2])/2); $y = [int](($bounds[1]+$bounds[3])/2)
    & $adb @deviceTarget shell input tap $x $y
}
switch ($Action) {
    'info' {
        & $adb devices -l
        & $adb @deviceTarget shell getprop ro.build.version.release
        & $adb @deviceTarget shell am get-current-user
        & $adb @deviceTarget shell pm list packages --user current app.submarine
    }
    'install' {
        $apk = Join-Path $taskRoot 'artifacts/submarine-latest.apk'
        if (!(Test-Path -LiteralPath $apk)) { throw 'Build the APK first.' }
        & $adb @deviceTarget install --user $deviceUser -r $apk
        if ($LASTEXITCODE -ne 0) { throw 'APK installation failed. Existing app data has not been removed.' }
    }
    'launch' { & $adb @deviceTarget shell am start --user $deviceUser -n app.submarine/.MainActivity }
    'capture' {
        $focus = (& $adb @deviceTarget shell dumpsys window | Select-String 'mCurrentFocus=') -join "`n"
        if ($focus -notmatch 'app.submarine') { throw 'Submarine must be visible before capturing its screen.' }
        & $adb @deviceTarget shell uiautomator dump /data/local/tmp/submarine-layout.xml
        & $adb @deviceTarget pull /data/local/tmp/submarine-layout.xml "$artifacts/layout.xml"
        & $adb @deviceTarget shell screencap -p /data/local/tmp/submarine-screen.png
        & $adb @deviceTarget pull /data/local/tmp/submarine-screen.png "$artifacts/screen.png"
    }
    'instrument' {
        $apk = Join-Path $taskRoot 'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'
        if (!(Test-Path -LiteralPath $apk)) { throw 'Build assembleDebugAndroidTest first.' }
        & $adb @deviceTarget install --user $deviceUser -r -t $apk
        if ($LASTEXITCODE -ne 0) { throw 'Test APK installation failed.' }
        $result = & $adb @deviceTarget shell am instrument --user $deviceUser -w -e timeout_msec 30000 app.submarine.test/androidx.test.runner.AndroidJUnitRunner 2>&1
        $result | Tee-Object -FilePath "$artifacts/instrumentation.txt"
        if (($result -join "`n") -notmatch 'OK \(\d+ tests?\)') { throw 'Device tests failed. See artifacts/instrumentation.txt.' }
    }
    'diagnose' {
        & $adb @deviceTarget shell pidof app.submarine
        & $adb @deviceTarget shell dumpsys window | Select-String 'mCurrentFocus=|mFocusedApp='
        & $adb @deviceTarget logcat -d -s AndroidRuntime:E | Select-String 'Process: app.submarine,' -Context 0,35
    }
    'smoke' {
        $layout = Read-SubmarineLayout
        Tap-Node ($layout.SelectSingleNode("//node[@text='Сохранённое']"))
        $layout = Read-SubmarineLayout
        Tap-Node ($layout.SelectSingleNode("//node[@class='android.widget.EditText']"))
        & $adb @deviceTarget shell input text Submarine_test
        $layout = Read-SubmarineLayout
        Tap-Node ($layout.SelectSingleNode("//node[@content-desc='Отправить']"))
        $layout = Read-SubmarineLayout
        if (!$layout.SelectSingleNode("//node[@text='Submarine_test']")) { throw 'Test message was not displayed.' }
        & $adb @deviceTarget shell am force-stop --user $deviceUser app.submarine
        & $adb @deviceTarget shell am start --user $deviceUser -n app.submarine/.MainActivity | Out-Null
        Start-Sleep -Seconds 3
        $layout = Read-SubmarineLayout
        Tap-Node ($layout.SelectSingleNode("//node[@text='Сохранённое']"))
        $layout = Read-SubmarineLayout
        if (!$layout.SelectSingleNode("//node[@text='Submarine_test']")) { throw 'Test message did not survive process restart.' }
        Write-Output 'PASS: local message persisted across process restart.'
    }
}
