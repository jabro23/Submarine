param([string[]]$Tasks = @('assembleDebug','testDebugUnitTest','lintDebug'))
$ErrorActionPreference = 'Stop'
$taskRoot = Split-Path $PSScriptRoot -Parent
$releaseBuild = $Tasks | Where-Object { $_ -match '(^|:)assembleRelease$' }
function Get-SubmarineVersionName([hashtable]$VersionData, [int]$BuildCode) {
    $series = if ($VersionData.versionSeries) { $VersionData.versionSeries } else { '0.1' }
    $base02 = if ($VersionData.version02Base) { [int]$VersionData.version02Base } else { 407 }
    $offset = switch ($series) {
        '0.1' { 0 }
        '0.2' { $base02 }
        '0.3' { $base02 + 1000 }
        default { throw 'Unsupported Submarine version series.' }
    }
    if ($BuildCode -lt $offset -or ($BuildCode -eq $offset -and $series -ne '0.3')) {
        throw 'Invalid Android version code for the version series.'
    }
    return "$series.$($BuildCode - $offset)"
}
function Assert-ReleaseTree([string]$ExpectedCommit) {
    $currentCommit = git -C $taskRoot rev-parse --verify HEAD
    if ($LASTEXITCODE -ne 0 -or !$currentCommit) { throw 'Commit the release sources and version.properties before building.' }
    if ($ExpectedCommit -and $currentCommit -ne $ExpectedCommit) { throw 'The source commit changed during the release build.' }
    $changes = @(git --no-optional-locks -C $taskRoot status --porcelain --untracked-files=all)
    if ($LASTEXITCODE -ne 0 -or $changes.Count -gt 0) { throw 'The release checkout must match its commit. Inspect git status first.' }
    return $currentCommit
}
if ($releaseBuild) {
    if ($Tasks | Where-Object { $_ -match 'submarineVersionCode' }) { throw 'Set the release version in version.properties and commit it.' }
    if ($env:ORG_GRADLE_PROJECT_submarineVersionCode) { throw 'Remove the version override for the release build.' }
    $releaseCommit = Assert-ReleaseTree
    $releaseVersionLines = git -C $taskRoot show "${releaseCommit}:version.properties"
    if ($LASTEXITCODE -ne 0) { throw 'Missing version.properties in the release commit.' }
    $releaseVersions = ConvertFrom-StringData ($releaseVersionLines -join "`n")
    if ($releaseVersions.versionCode -notmatch '^\d+$') { throw 'Invalid version.properties in the release commit.' }
    $releaseVersionCode = [int]$releaseVersions.versionCode
    $releaseVersion = Get-SubmarineVersionName $releaseVersions $releaseVersionCode
    $releaseSigner = git -C $taskRoot show "${releaseCommit}:release-signing.sha256"
    if ($LASTEXITCODE -ne 0 -or $releaseSigner -notmatch '^[0-9a-f]{64}$') { throw 'Expected a certificate fingerprint in release-signing.sha256.' }
    $releaseDir = Join-Path (Join-Path $taskRoot 'artifacts') "verified-$releaseVersion-$($releaseCommit.Substring(0,12))"
    if (Test-Path -LiteralPath $releaseDir) { throw "Release artifacts already exist at $releaseDir" }
}
$toolsDir = if ($env:SUBMARINE_TOOLCHAIN) {
    (Resolve-Path -LiteralPath $env:SUBMARINE_TOOLCHAIN).Path
} else {
    Join-Path $taskRoot '.toolchain'
}
$jdkDir = Get-ChildItem "$toolsDir/jdk" -Directory | Select-Object -First 1
if (!$jdkDir) { throw 'Run scripts/setup.ps1 first, or build with Android Studio.' }
$env:JAVA_HOME = $jdkDir.FullName
$env:ANDROID_HOME = Join-Path $toolsDir 'android-sdk'
$env:GRADLE_USER_HOME = Join-Path $toolsDir 'gradle-home'
New-Item -ItemType Directory -Force -Path "$toolsDir/sockets" | Out-Null
$env:JAVA_TOOL_OPTIONS = '-Djava.net.preferIPv4Stack=true -Djdk.net.unixdomain.tmpdir="{0}"' -f "$toolsDir/sockets"
if (!$releaseBuild -and ($Tasks | Where-Object { $_ -match '(?i)assemble|bundle|build|install' })) {
    $versionPath = Join-Path $taskRoot 'version.properties'
    $versionContents = [System.IO.File]::ReadAllText($versionPath)
    $versionData = ConvertFrom-StringData $versionContents
    $debugVersionCode = [int]$versionData.versionCode + 1
    $debugVersion = Get-SubmarineVersionName $versionData $debugVersionCode
    [System.IO.File]::WriteAllText($versionPath, ($versionContents -replace '(?m)^versionCode=\d+', "versionCode=$debugVersionCode"))
}
& "$toolsDir/gradle-8.11.1/bin/gradle.bat" -p $taskRoot @Tasks --console=plain --stacktrace
$buildExit = $LASTEXITCODE
if ($buildExit -eq 0 -and $releaseBuild) {
    $null = Assert-ReleaseTree $releaseCommit
    $apkSigner = Join-Path $env:ANDROID_HOME 'build-tools/35.0.0/apksigner.bat'
    $metadataPath = Join-Path $taskRoot 'app/build/outputs/apk/release/output-metadata.json'
    $output = Get-Content -Raw -LiteralPath $metadataPath | ConvertFrom-Json
    $apkPaths = @{}
    foreach ($entry in $output.elements) {
        if ($entry.versionName -ne $releaseVersion -or $entry.versionCode -ne $releaseVersionCode -or
            [IO.Path]::GetFileName($entry.outputFile) -ne $entry.outputFile) {
            throw 'APK metadata does not match the release version.'
        }
        $abi = 'universal'
        if ($entry.filters.Count -gt 0) {
            if ($entry.filters.Count -ne 1 -or $entry.filters[0].filterType -ne 'ABI' -or
                $entry.filters[0].value -notin @('arm64-v8a','armeabi-v7a','x86','x86_64')) { throw 'Unexpected APK filter.' }
            $abi = $entry.filters[0].value
        }
        $apkName = "submarine-$releaseVersion-$abi.apk"
        $builtApk = Join-Path (Split-Path $metadataPath) $entry.outputFile
        if (!(Test-Path -LiteralPath $builtApk -PathType Leaf)) { throw "Gradle did not produce $apkName." }
        $certificates = @(& $apkSigner verify --print-certs $builtApk)
        if ($LASTEXITCODE -ne 0) { throw "Could not verify the signature of $apkName." }
        $certificateHashes = @($certificates | ForEach-Object {
            if ($_ -match '^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]{64})$') { $Matches[1] }
        })
        if ($certificateHashes.Count -ne 1 -or $certificateHashes[0] -ne $releaseSigner) {
            throw "$apkName uses a different signing certificate from the published release."
        }
        $apkPaths.Add($apkName, $builtApk)
    }
    if (!$apkPaths.ContainsKey("submarine-$releaseVersion-universal.apk") -or $apkPaths.Count -notin @(1, 5)) {
        throw 'Expected the universal APK or the universal APK plus all four ABIs.'
    }
    $sourceName = "submarine-$releaseVersion-source.zip"
    $macroPackageName = "submarine-$releaseVersion-macros.zip"
    $stagingDir = "$releaseDir.partial-$([guid]::NewGuid().ToString('N'))"
    New-Item -ItemType Directory -Path $stagingDir | Out-Null
    $sourceZip = Join-Path $stagingDir $sourceName
    git -c core.autocrlf=false -C $taskRoot archive "--output=$sourceZip" --format=zip "--prefix=Submarine-$releaseVersion/" $releaseCommit
    if ($LASTEXITCODE -ne 0) { throw 'Could not archive the release commit.' }
    $macroZip = Join-Path $stagingDir $macroPackageName
    git -c core.autocrlf=false -C $taskRoot archive "--output=$macroZip" --format=zip "--prefix=Submarine-$releaseVersion/" $releaseCommit -- docs/MACROS.md scripts/macros app/src/test/resources/macros app/src/test/resources/aqwa
    if ($LASTEXITCODE -ne 0) { throw 'Could not archive the macro tools and examples.' }
    foreach ($apkName in $apkPaths.Keys) {
        Copy-Item -LiteralPath $apkPaths[$apkName] -Destination (Join-Path $stagingDir $apkName)
    }
    $hashes = foreach ($name in (@($sourceName,$macroPackageName) + @($apkPaths.Keys | Sort-Object))) {
        $hash = (Get-FileHash -LiteralPath (Join-Path $stagingDir $name) -Algorithm SHA256).Hash.ToLowerInvariant()
        "$hash  $name"
    }
    @("# Git commit $releaseCommit", "# APK certificate SHA-256 $releaseSigner") + $hashes | Set-Content -Encoding ascii -LiteralPath (Join-Path $stagingDir 'SHA256SUMS.txt')
    [IO.Directory]::Move($stagingDir, $releaseDir)
    Write-Output "Release assets: $releaseDir"
} elseif ($buildExit -eq 0 -and ($Tasks | Where-Object { $_ -match '(^|:)assembleDebug$' })) {
    $artifactDir = Join-Path $taskRoot 'artifacts'
    New-Item -ItemType Directory -Force -Path $artifactDir | Out-Null
    $builtApk = Join-Path $taskRoot 'app/build/outputs/apk/debug/app-debug.apk'
    Copy-Item -LiteralPath $builtApk -Destination (Join-Path $artifactDir "submarine-$debugVersion.apk") -Force
    Copy-Item -LiteralPath $builtApk -Destination (Join-Path $artifactDir 'submarine-latest.apk') -Force
}
exit $buildExit
