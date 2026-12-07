[CmdletBinding(SupportsShouldProcess)]
param(
    [Parameter(Mandatory)][ValidatePattern('^v\d+\.\d+\.\d+$')][string]$Tag,
    [string]$NotesFile,
    [switch]$PrepareOnly,
    [switch]$Publish,
    [switch]$Prerelease
)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$repository = 'jabro23/Submarine'
$version = $Tag.Substring(1)
$commit = git -C $root rev-parse --verify HEAD
if ($LASTEXITCODE -ne 0 -or !$commit) { throw 'The release must be built from a committed checkout.' }

$values = ConvertFrom-StringData ((git -C $root show "${commit}:version.properties") -join "`n")
if ($LASTEXITCODE -ne 0 -or $values.versionCode -notmatch '^\d+$') { throw 'Invalid version.properties in the release commit.' }
$series = if ($values.versionSeries) { $values.versionSeries } else { '0.1' }
$base02 = if ($values.version02Base) { [int]$values.version02Base } else { 407 }
$base = switch ($series) {
    '0.1' { 0 }
    '0.2' { $base02 }
    '0.3' { $base02 + 1000 }
    default { throw 'Unsupported Submarine version series.' }
}
if ("$series.$([int]$values.versionCode - $base)" -cne $version) {
    throw 'The tag does not match the version in the committed version.properties.'
}

$releaseDir = Join-Path (Join-Path $root 'artifacts') "verified-$version-$($commit.Substring(0,12))"
$manifest = Join-Path $releaseDir 'SHA256SUMS.txt'
if (!$PrepareOnly) {
    if (!$NotesFile) { throw 'Specify a Markdown release notes file with -NotesFile.' }
    $notes = (Resolve-Path -LiteralPath $NotesFile).Path
    $gh = (Get-Command gh -CommandType Application).Source
    & $gh auth status --hostname github.com
    if ($LASTEXITCODE) { throw 'GitHub CLI authentication failed.' }
    $tagRef = "refs/tags/$Tag"
    $remoteRefs = @(git ls-remote --tags "https://github.com/$repository.git" $tagRef "$tagRef^{}")
    if ($LASTEXITCODE) { throw 'Could not verify the GitHub tag.' }
    $peeled = $remoteRefs | Where-Object { $_.EndsWith("$tagRef^{}") } | Select-Object -First 1
    $ref = if ($peeled) { $peeled } else { $remoteRefs | Where-Object { $_.EndsWith("`t$tagRef") } | Select-Object -First 1 }
    if (!$ref -or ($ref -split "`t")[0] -cne $commit) {
        throw 'Push the release commit and its matching tag before uploading a release.'
    }
}

if (!(Test-Path -LiteralPath $manifest -PathType Leaf)) {
    if (!$PSCmdlet.ShouldProcess($releaseDir,'Build and verify signed APKs for all architectures')) { return }
    & (Join-Path $PSScriptRoot 'build.ps1') -Tasks @(
        'assembleRelease','testDebugUnitTest','-I',(Join-Path $PSScriptRoot 'release-all.init.gradle')
    )
    if ($LASTEXITCODE) { throw "Release build failed with exit code $LASTEXITCODE." }
}

$manifestLines = Get-Content -LiteralPath $manifest
if ($manifestLines[0] -cne "# Git commit $commit") { throw 'The source bundle does not match the checked-out commit.' }
$expectedNames = @('universal','arm64-v8a','armeabi-v7a','x86_64','x86' | ForEach-Object { "submarine-$version-$_.apk" })
$expectedNames += "submarine-$version-source.zip","submarine-$version-macros.zip"
$checks = @{}
foreach ($line in $manifestLines) {
    if ($line -match '^([0-9a-f]{64})  ([a-z0-9._-]+)$') { $checks.Add($Matches[2],$Matches[1]) }
}
if ($checks.Count -ne $expectedNames.Count) { throw 'The manifest must cover five APKs, the source ZIP, and the macro ZIP.' }
$assets = foreach ($name in $expectedNames) {
    $file = Join-Path $releaseDir $name
    if (!(Test-Path -LiteralPath $file -PathType Leaf) -or
        (Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash -ne $checks[$name]) {
        throw "Missing or changed release artifact: $name"
    }
    $file
}
$assets += $manifest
$expectedSource = [IO.Path]::GetTempFileName()
try {
    git -c core.autocrlf=false -C $root archive "--output=$expectedSource" --format=zip "--prefix=Submarine-$version/" $commit
    if ($LASTEXITCODE -ne 0) { throw 'Could not regenerate the source archive from the release commit.' }
    if ((Get-FileHash -LiteralPath $expectedSource -Algorithm SHA256).Hash -ne $checks["submarine-$version-source.zip"]) {
        throw 'The source ZIP does not match the Git archive generated from the release commit.'
    }
} finally {
    Remove-Item -LiteralPath $expectedSource -Force
}
if ($PrepareOnly) { $assets; return }

$flags = @('--repo',$repository,'--verify-tag','--title',"Submarine $Tag",'--notes-file',$notes)
if (!$Publish) { $flags += '--draft' }
if ($Prerelease) { $flags += @('--prerelease','--latest=false') }
if ($PSCmdlet.ShouldProcess("$repository $Tag",'Create GitHub release and upload verified assets')) {
    & $gh release create $Tag @flags @assets
    if ($LASTEXITCODE) { throw "GitHub release creation failed with exit code $LASTEXITCODE." }
}
