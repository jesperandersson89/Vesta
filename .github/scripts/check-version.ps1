<#
.SYNOPSIS
  Verifies the published Vesta SDKs (.NET, TypeScript, Python, Android and Swift) all declare the same version, and optionally match a release tag.
.DESCRIPTION
  The SDKs are released together under one version, committed in each
  ecosystem's manifest (Directory.Build.props VersionPrefix, package.json version,
  vesta_client/__init__.py __version__, gradle.properties VERSION_NAME, Version.swift). This script is the single source of truth
  for "do the manifests agree". Run it before tagging a release and as the first
  step of the release workflow so a drifted manifest fails fast instead of
  publishing mismatched packages.
.PARAMETER Tag
  Optional. A git ref like 'v0.1.0' (or bare '0.1.0'). When supplied, the resolved
  manifest version must equal the tag with any leading 'v' stripped.
#>
[CmdletBinding()]
param(
    [string]$Tag
)

$ErrorActionPreference = 'Stop'

$repoRoot = Resolve-Path (Join-Path $PSScriptRoot '../..')

$buildPropsPath = Join-Path $repoRoot 'Directory.Build.props'
[xml]$buildProps = Get-Content $buildPropsPath
$dotnetVersion = $buildProps.Project.PropertyGroup.VersionPrefix | Where-Object { $_ } | Select-Object -First 1
if (-not $dotnetVersion) {
    throw "Could not find <VersionPrefix> in $buildPropsPath"
}

$tsPackagePath = Join-Path $repoRoot 'clients/vesta-client-ts/package.json'
$tsVersion = (Get-Content $tsPackagePath -Raw | ConvertFrom-Json).version
if (-not $tsVersion) {
    throw "Could not find version in $tsPackagePath"
}

$tsSourcePath = Join-Path $repoRoot 'clients/vesta-client-ts/src/version.ts'
$tsSourceMatch = Select-String -Path $tsSourcePath -Pattern 'SDK_VERSION\s*=\s*"([^"]+)"' | Select-Object -First 1
if (-not $tsSourceMatch) {
    throw "Could not find SDK_VERSION in $tsSourcePath"
}
$tsSourceVersion = $tsSourceMatch.Matches[0].Groups[1].Value

$pyInitPath = Join-Path $repoRoot 'clients/vesta-client-py/vesta_client/__init__.py'
$pyMatch = Select-String -Path $pyInitPath -Pattern '__version__\s*=\s*"([^"]+)"' | Select-Object -First 1
if (-not $pyMatch) {
    throw "Could not find __version__ in $pyInitPath"
}
$pyVersion = $pyMatch.Matches[0].Groups[1].Value

$androidPropsPath = Join-Path $repoRoot 'clients/vesta-client-android/gradle.properties'
$androidMatch = Select-String -Path $androidPropsPath -Pattern '^VERSION_NAME\s*=\s*(\S+)' | Select-Object -First 1
if (-not $androidMatch) {
    throw "Could not find VERSION_NAME in $androidPropsPath"
}
$androidVersion = $androidMatch.Matches[0].Groups[1].Value

$swiftPath = Join-Path $repoRoot 'clients/vesta-client-swift/Sources/Vesta/Version.swift'
$swiftMatch = Select-String -Path $swiftPath -Pattern 'vestaSDKVersion: String = "([^"]+)"' | Select-Object -First 1
if (-not $swiftMatch) {
    throw "Could not find vestaSDKVersion in $swiftPath"
}
$swiftVersion = $swiftMatch.Matches[0].Groups[1].Value

Write-Host "Directory.Build.props (NuGet): $dotnetVersion"
Write-Host "vesta-client-ts (npm):         $tsVersion"
Write-Host "vesta-client-ts (HELLO):       $tsSourceVersion"
Write-Host "vesta-client-py (PyPI):        $pyVersion"
Write-Host "vesta-client-android (Maven):  $androidVersion"
Write-Host "vesta-client-swift (SwiftPM):  $swiftVersion"

$versions = @(@($dotnetVersion, $tsVersion, $tsSourceVersion, $pyVersion, $androidVersion, $swiftVersion) | Select-Object -Unique)
if ($versions.Count -ne 1) {
    throw "Version mismatch across manifests: NuGet=$dotnetVersion npm=$tsVersion version.ts=$tsSourceVersion PyPI=$pyVersion Maven=$androidVersion Swift=$swiftVersion"
}

if ($Tag) {
    $tagVersion = $Tag -replace '^v', ''
    if ($tagVersion -ne $versions[0]) {
        throw "Tag '$Tag' (=$tagVersion) does not match manifest version '$($versions[0])'"
    }
    Write-Host "Tag '$Tag' matches manifest version '$($versions[0])'."
}

Write-Host "OK: all manifests agree on version $($versions[0])."
