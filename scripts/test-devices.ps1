param([string[]]$Serial)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$sdk = Join-Path $root '.toolchain/android-sdk'
if (!(Test-Path -LiteralPath $sdk) -and $env:ANDROID_HOME) { $sdk = $env:ANDROID_HOME }
$adb = Join-Path $sdk 'platform-tools/adb.exe'
$aapt = Join-Path $sdk 'build-tools/35.0.0/aapt.exe'
$app = Join-Path $root 'app/build/outputs/apk/debug/app-debug.apk'
$test = Join-Path $root 'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'
$appInfo = @(& $aapt dump badging $app)
$testInfo = @(& $aapt dump badging $test)
$manifest = @(& $aapt dump xmltree $test AndroidManifest.xml)
if (!($appInfo -match "^package: name='app\.submarine\.audit'") -or
    !($testInfo -match "^package: name='app\.submarine\.audit\.test'") -or
    !($manifest -match 'android:targetPackage\([^)]*\)="app\.submarine\.audit"') -or
    !($appInfo -match "^native-code: 'arm64-v8a'\s*$")) { throw 'Build the isolated ARM64 package with scripts/device-check.init.gradle first.' }
if (!$Serial) {
    $Serial = @(& $adb devices | ForEach-Object { if ($_ -match '^([\w.:-]+)\s+device$') { $Matches[1] } })
}
if (!$Serial) { throw 'No USB-debugging devices are available.' }
$classes = @(
    'ContactIntroductionTest','ConversationToolsUiTest','CloudCryptoTest','HistoryStoreTest',
    'RepositoryFeatureTest','SettingsPersistenceTest','DeviceSecurityTest','GroupExchangeTest','VideoAttachmentPlayerTest'
) | ForEach-Object { "app.submarine.$_" }
$logs = Join-Path $root 'artifacts'
New-Item -ItemType Directory -Force -Path $logs | Out-Null
$failed = @()
foreach ($phone in $Serial) {
    if ($phone -notmatch '^[\w.:-]+$') { throw 'Invalid ADB device serial.' }
    $label = $phone -replace ':','_'
    $log = Join-Path $logs "conversation-tests-$label.log"
    try {
        & $adb -s $phone install -r -t $app
        if ($LASTEXITCODE -ne 0) { throw 'Could not install audit APK.' }
        & $adb -s $phone install -r -t $test
        if ($LASTEXITCODE -ne 0) { throw 'Could not install audit instrumentation.' }
        & $adb -s $phone shell am instrument -w -e class ($classes -join ',') app.submarine.audit.test/androidx.test.runner.AndroidJUnitRunner |
            Tee-Object -FilePath $log
        if ($LASTEXITCODE -ne 0 -or !(Select-String -Quiet -LiteralPath $log -Pattern '^OK \(\d+ tests?\)')) { throw 'Instrumented tests failed.' }
    } catch {
        Write-Warning "$phone $($_.Exception.Message)"
        $failed += $phone
    }
}
if ($failed) { throw "Checks failed on $($failed -join ', ')" }
