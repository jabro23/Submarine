$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$taskRoot = Split-Path $PSScriptRoot -Parent
$toolsDir = Join-Path $taskRoot '.toolchain'
New-Item -ItemType Directory -Force -Path $toolsDir | Out-Null
function Fetch([string]$Url, [string]$Path, [long]$Size = 0) {
    if ((Test-Path -LiteralPath $Path) -and (($Size -eq 0 -and !($Path.EndsWith('.zip'))) -or ($Size -gt 0 -and (Get-Item -LiteralPath $Path).Length -eq $Size))) { return }
    & node "$PSScriptRoot/download.mjs" $Url $Path
    if ($LASTEXITCODE -ne 0) { throw "Download failed: $Url" }
}
function Verify([string]$Path, [string]$Expected, [string]$Algorithm = 'SHA256') {
    if ((Get-FileHash -LiteralPath $Path -Algorithm $Algorithm).Hash -ne $Expected.Trim()) { throw "Checksum mismatch: $Path" }
}
Fetch 'https://api.adoptium.net/v3/assets/latest/17/hotspot?architecture=x64&image_type=jdk&os=windows&vendor=eclipse' "$toolsDir/jdk-assets.json"
$jdkAsset = (Get-Content -Raw "$toolsDir/jdk-assets.json" | ConvertFrom-Json)[0]
Fetch $jdkAsset.binary.package.link "$toolsDir/jdk.zip" $jdkAsset.binary.package.size
Verify "$toolsDir/jdk.zip" $jdkAsset.binary.package.checksum
if (!(Test-Path "$toolsDir/jdk")) { Expand-Archive -LiteralPath "$toolsDir/jdk.zip" -DestinationPath "$toolsDir/jdk" }
$env:JAVA_HOME = (Get-ChildItem "$toolsDir/jdk" -Directory | Select-Object -First 1).FullName
New-Item -ItemType Directory -Force -Path "$toolsDir/sockets" | Out-Null
$env:JAVA_TOOL_OPTIONS = '-Djava.net.preferIPv4Stack=true -Djdk.net.unixdomain.tmpdir="{0}"' -f "$toolsDir/sockets"
Fetch 'https://services.gradle.org/distributions/gradle-8.11.1-bin.zip' "$toolsDir/gradle.zip" 136920070
Fetch 'https://services.gradle.org/distributions/gradle-8.11.1-bin.zip.sha256' "$toolsDir/gradle.sha256"
Verify "$toolsDir/gradle.zip" (Get-Content -Raw "$toolsDir/gradle.sha256")
if (!(Test-Path "$toolsDir/gradle-8.11.1")) { Expand-Archive -LiteralPath "$toolsDir/gradle.zip" -DestinationPath $toolsDir }
Fetch 'https://dl.google.com/android/repository/repository2-1.xml' "$toolsDir/android-repository.xml"
[xml]$repo = Get-Content -Raw "$toolsDir/android-repository.xml"
$package = $repo.SelectSingleNode("//*[local-name()='remotePackage' and @path='cmdline-tools;latest']")
$archive = $package.archives.archive | Where-Object { $_.'host-os' -eq 'windows' } | Select-Object -First 1
if (!$archive) { throw 'Android command-line tools archive not found' }
Fetch ("https://dl.google.com/android/repository/" + $archive.complete.url) "$toolsDir/android-tools.zip" ([long]$archive.complete.size)
Verify "$toolsDir/android-tools.zip" ([string]$archive.complete.checksum) 'SHA1'
$sdk = Join-Path $toolsDir 'android-sdk'
if (!(Test-Path "$sdk/cmdline-tools/latest")) {
    Expand-Archive -LiteralPath "$toolsDir/android-tools.zip" -DestinationPath "$toolsDir/android-unpacked" -Force
    New-Item -ItemType Directory -Force -Path "$sdk/cmdline-tools/latest" | Out-Null
    Copy-Item -Path "$toolsDir/android-unpacked/cmdline-tools/*" -Destination "$sdk/cmdline-tools/latest" -Recurse -Force
}
$env:ANDROID_HOME = $sdk
$env:GRADLE_USER_HOME = Join-Path $toolsDir 'gradle-home'
& "$sdk/cmdline-tools/latest/bin/android.exe" --no-metrics --sdk=$sdk sdk install 'platforms/android-35' 'build-tools/35.0.0' 'platform-tools'
if ($LASTEXITCODE -ne 0) { throw 'Android SDK setup failed' }
$sdkProperty = $sdk.Replace('\','/')
Set-Content -LiteralPath "$taskRoot/local.properties" -Value "sdk.dir=$sdkProperty" -Encoding utf8
$gradleSum = (Get-Content -Raw "$toolsDir/gradle.sha256").Trim()
& "$toolsDir/gradle-8.11.1/bin/gradle.bat" -p $taskRoot wrapper --gradle-version 8.11.1 --gradle-distribution-sha256-sum $gradleSum --network-timeout 120000
if ($LASTEXITCODE -ne 0) { throw 'Gradle wrapper generation failed' }
Write-Output 'Submarine toolchain ready.'
