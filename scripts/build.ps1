param([string[]]$Tasks = @('assembleDebug','testDebugUnitTest','lintDebug'))
$ErrorActionPreference = 'Stop'
$taskRoot = Split-Path $PSScriptRoot -Parent
$toolsDir = Join-Path $taskRoot '.toolchain'
$jdkDir = Get-ChildItem "$toolsDir/jdk" -Directory | Select-Object -First 1
if (!$jdkDir) { throw 'Run scripts/setup.ps1 first, or build with Android Studio.' }
$env:JAVA_HOME = $jdkDir.FullName
$env:ANDROID_HOME = Join-Path $toolsDir 'android-sdk'
$env:GRADLE_USER_HOME = Join-Path $toolsDir 'gradle-home'
New-Item -ItemType Directory -Force -Path "$toolsDir/sockets" | Out-Null
$env:JAVA_TOOL_OPTIONS = '-Djava.net.preferIPv4Stack=true -Djdk.net.unixdomain.tmpdir="{0}"' -f "$toolsDir/sockets"
if ($Tasks | Where-Object { $_ -match '(?i)assemble|bundle|build|install' }) {
    $versionPath = Join-Path $taskRoot 'version.properties'
    $currentVersion = [int](([System.IO.File]::ReadAllText($versionPath) -split '=')[1].Trim())
    [System.IO.File]::WriteAllText($versionPath, "versionCode=$($currentVersion + 1)`n")
}
& "$toolsDir/gradle-8.11.1/bin/gradle.bat" -p $taskRoot @Tasks --console=plain --stacktrace
$buildExit = $LASTEXITCODE
if ($buildExit -eq 0 -and ($Tasks | Where-Object { $_ -match '(^|:)assemble(Debug|Release)$' })) {
    $buildNumber = [int](([System.IO.File]::ReadAllText((Join-Path $taskRoot 'version.properties')) -split '=')[1].Trim())
    $artifactDir = Join-Path $taskRoot 'artifacts'
    New-Item -ItemType Directory -Force -Path $artifactDir | Out-Null
    $variant = if ($Tasks | Where-Object { $_ -match '(^|:)assembleRelease$' }) { 'release' } else { 'debug' }
    $builtApk = Join-Path $taskRoot "app/build/outputs/apk/$variant/app-$variant.apk"
    Copy-Item -LiteralPath $builtApk -Destination (Join-Path $artifactDir "submarine-0.1.$buildNumber.apk") -Force
    Copy-Item -LiteralPath $builtApk -Destination (Join-Path $artifactDir 'submarine-latest.apk') -Force
}
exit $buildExit
