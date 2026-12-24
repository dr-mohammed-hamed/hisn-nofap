<#
.SYNOPSIS
    All-in-One Automated Release Builder & Cloudflare R2 Publisher for AntiPorn.
.DESCRIPTION
    1. Bumps versionCode and versionName in build.gradle.kts.
    2. Builds production release APK via Gradle.
    3. Signs APK with official v2/v3 Lineage Rotation.
    4. Updates version.json with new metadata.
    5. Uploads and overwrites antiporn-release.apk and version.json on Cloudflare R2.
.EXAMPLE
    .\scripts\publish_new_release.ps1 -NewVersionCode 2 -NewVersionName "1.1" -ReleaseNotes "Bug fixes and performance improvements"
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $false)]
    [int]$NewVersionCode,

    [Parameter(Mandatory = $false)]
    [string]$NewVersionName,

    [Parameter(Mandatory = $false)]
    [string]$ReleaseNotes = "Performance improvements and stability fixes",

    [Parameter(Mandatory = $false)]
    [switch]$PublishToGitHub,

    [Parameter(Mandatory = $false)]
    [switch]$IncludeCanonicalAsset,

    [Parameter(Mandatory = $false)]
    [ValidateSet("stable", "beta")]
    [string]$Channel = "stable",

    [Parameter(Mandatory = $false)]
    [switch]$PromoteBetaToStable,

    [Parameter(Mandatory = $false)]
    [switch]$SkipFcmNotify
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path -Parent $PSScriptRoot
Push-Location $repoRoot
try {

function Invoke-StableFcmBroadcast {
    if ($SkipFcmNotify) {
        Write-Host "Skipping FCM release broadcast (-SkipFcmNotify specified)." -ForegroundColor Yellow
        return
    }
    $serviceAccount = Join-Path $PSScriptRoot "..\.secrets\serviceAccountKey.json"
    $broadcastScript = Join-Path $PSScriptRoot "send_fcm_broadcast.py"
    if (-not (Test-Path $serviceAccount)) {
        Write-Host "Skipping FCM release broadcast: .secrets\serviceAccountKey.json not found." -ForegroundColor Yellow
        return
    }
    if (-not (Test-Path $broadcastScript)) {
        Write-Host "Skipping FCM release broadcast: scripts\send_fcm_broadcast.py not found." -ForegroundColor Yellow
        return
    }
    Write-Host "[FCM] Sending stable release notification & OTA trigger to topic 'all_users'..." -ForegroundColor Green
    try {
        & python $broadcastScript --from-version-json "version.json" --trigger-ota-check
        if ($LASTEXITCODE -ne 0) {
            Write-Host "Warning: FCM release broadcast exited with code $LASTEXITCODE (R2 release remains live)." -ForegroundColor Yellow
        }
    } catch {
        Write-Host "Warning: FCM release broadcast failed: $_ (R2 release remains live)." -ForegroundColor Yellow
    }
}

if ($PromoteBetaToStable) {
    Write-Host "Promoting Beta metadata to Stable on Cloudflare R2 (no Gradle build)..." -ForegroundColor Cyan
    & powershell -ExecutionPolicy Bypass -File scripts\deploy_r2_distribution.ps1 -PromoteBetaToStable
    if ($LASTEXITCODE -ne 0) {
        Write-Host "Beta promotion failed!" -ForegroundColor Red
        exit 1
    }
    Invoke-StableFcmBroadcast
    exit 0
}

$localPropsFile = Join-Path $PSScriptRoot "..\local.properties"
$localProps = @{}
if (Test-Path $localPropsFile) {
    Get-Content $localPropsFile | ForEach-Object {
        $line = $_.Trim()
        if ($line -and -not $line.StartsWith("#") -and $line.Contains("=")) {
            $parts = $line.Split("=", 2)
            $localProps[$parts[0].Trim()] = $parts[1].Trim()
        }
    }
}

Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host "  AntiPorn - All-in-One Automated Release & Deployer      " -ForegroundColor Cyan
Write-Host "==========================================================" -ForegroundColor Cyan

$gradleFile = "app\build.gradle.kts"
$versionJsonFile = if ($Channel -eq "beta") { "version-beta.json" } else { "version.json" }
if ($Channel -eq "beta" -and -not (Test-Path $versionJsonFile) -and (Test-Path "version.json")) {
    Copy-Item -Path "version.json" -Destination $versionJsonFile -Force
}

# 1. Bump version in build.gradle.kts if provided
if ($NewVersionCode -gt 0 -or -not [string]::IsNullOrWhiteSpace($NewVersionName)) {
    Write-Host "[1/5] Updating version numbers in $gradleFile..." -ForegroundColor Green
    $gradleContent = Get-Content $gradleFile -Raw
    if ($NewVersionCode -gt 0) {
        $gradleContent = $gradleContent -replace 'versionCode\s*=\s*\d+', "versionCode = $NewVersionCode"
        Write-Host "   -> Set versionCode = $NewVersionCode" -ForegroundColor Gray
    }
    if (-not [string]::IsNullOrWhiteSpace($NewVersionName)) {
        $gradleContent = $gradleContent -replace 'versionName\s*=\s*"[^"]+"', "versionName = `"$NewVersionName`""
        Write-Host "   -> Set versionName = `"$NewVersionName`"" -ForegroundColor Gray
    }
    Set-Content -Path $gradleFile -Value $gradleContent -Encoding utf8
}

# 2. Build Release APK with Gradle
Write-Host "[2/5] Compiling and packaging release APK via Gradle..." -ForegroundColor Green
& .\gradlew.bat assembleRelease -PallowUnsignedReleaseForRotation=true
if ($LASTEXITCODE -ne 0) {
    Write-Host "Gradle build failed!" -ForegroundColor Red
    exit 1
}

# 2b. Archive R8 mapping.txt outside Git (.secrets/mappings/ is gitignored)
$mappingSource = Join-Path $repoRoot "app\build\outputs\mapping\release\mapping.txt"
$gradleFullPath = Join-Path $repoRoot $gradleFile
if (-not (Test-Path $mappingSource)) {
    Write-Host "Error: R8 mapping file not found at $mappingSource!" -ForegroundColor Red
    exit 1
}
$gradleText = Get-Content $gradleFullPath -Raw
$resolvedVersionName = if (-not [string]::IsNullOrWhiteSpace($NewVersionName)) {
    $NewVersionName
} elseif ($gradleText -match '(?m)^\s*versionName\s*=\s*"([^"]+)"') {
    $Matches[1]
} else {
    "unknown"
}
if ($resolvedVersionName -notmatch '^[A-Za-z0-9._-]+$') {
    throw "Invalid versionName for mapping archive filename: '$resolvedVersionName'"
}
$resolvedVersionCode = if ($NewVersionCode -gt 0) {
    $NewVersionCode
} elseif ($gradleText -match '(?m)^\s*versionCode\s*=\s*(\d+)') {
    $Matches[1]
} else {
    "0"
}
$mappingsDir = Join-Path $PSScriptRoot "..\.secrets\mappings"
New-Item -ItemType Directory -Path $mappingsDir -Force | Out-Null
$mappingArchive = Join-Path $mappingsDir "mapping-v${resolvedVersionName}-b${resolvedVersionCode}.txt"
if (Test-Path $mappingArchive) {
    $stamp = Get-Date -Format "yyyyMMdd-HHmmss"
    $mappingArchive = Join-Path $mappingsDir "mapping-v${resolvedVersionName}-b${resolvedVersionCode}-${stamp}.txt"
    Write-Host "   -> Existing mapping preserved; archiving new mapping as: $mappingArchive" -ForegroundColor Yellow
}
Copy-Item -Path $mappingSource -Destination $mappingArchive -Force
Write-Host "   -> Archived R8 mapping outside Git: $mappingArchive" -ForegroundColor Cyan

# 3. Sign APK with v2/v3 Lineage Rotation
Write-Host "[3/5] Signing APK with official v2/v3 Lineage Rotation..." -ForegroundColor Green
if ([string]::IsNullOrWhiteSpace($env:RELEASE_KEYSTORE_PASSWORD)) {
    if ($localProps.ContainsKey("release.keystore.password")) {
        $env:RELEASE_KEYSTORE_PASSWORD = $localProps["release.keystore.password"]
    }
}
if ([string]::IsNullOrWhiteSpace($env:RELEASE_KEYSTORE_PASSWORD)) {
    $secPass = Read-Host -Prompt "Enter password for antiporn-release.jks" -AsSecureString
    $bstr = [System.Runtime.InteropServices.Marshal]::SecureStringToBSTR($secPass)
    $env:RELEASE_KEYSTORE_PASSWORD = [System.Runtime.InteropServices.Marshal]::PtrToStringAuto($bstr)
    [System.Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
}
try {
    & powershell -ExecutionPolicy Bypass -File scripts\sign_rotated_release.ps1
    if ($LASTEXITCODE -ne 0) {
        Write-Host "Signing failed!" -ForegroundColor Red
        exit 1
    }
} finally {
    Remove-Item Env:RELEASE_KEYSTORE_PASSWORD -ErrorAction SilentlyContinue
}

$rotatedApk = "app\build\outputs\apk\release\app-release-rotated.apk"
$apkSizeBytes = (Get-Item $rotatedApk).Length
$apkSizeMb = [math]::Round($apkSizeBytes / 1MB, 2)
$apkSha256 = (Get-FileHash -Path $rotatedApk -Algorithm SHA256).Hash.ToLower()

# 4. Update version.json
Write-Host "[4/5] Updating $versionJsonFile with SHA-256 and size..." -ForegroundColor Green
if (Test-Path $versionJsonFile) {
    $vData = Get-Content $versionJsonFile -Raw | ConvertFrom-Json
    if ($NewVersionCode -gt 0) { $vData.versionCode = $NewVersionCode }
    if (-not [string]::IsNullOrWhiteSpace($NewVersionName)) { $vData.versionName = $NewVersionName }
    $vData.releaseNotes = $ReleaseNotes
    $vData.fileSizeBytes = $apkSizeBytes
    $vData.sha256ApkHash = $apkSha256
    $vData.releaseDate = (Get-Date -Format "yyyy-MM-dd")
    $vData | ConvertTo-Json -Depth 4 | Set-Content -Path $versionJsonFile -Encoding utf8
}

# 5. Upload & Overwrite on Cloudflare R2
Write-Host "[5/5] Deploying release ($Channel) in Cloudflare R2..." -ForegroundColor Green
& powershell -ExecutionPolicy Bypass -File scripts\deploy_r2_distribution.ps1 -Channel $Channel -VersionFile $versionJsonFile
if ($LASTEXITCODE -ne 0) {
    Write-Host "Upload to R2 failed!" -ForegroundColor Red
    exit 1
}

$r2BaseUrl = $env:CLOUDFLARE_R2_PUBLIC_URL
if ([string]::IsNullOrWhiteSpace($r2BaseUrl) -and $localProps.ContainsKey("ota.base.url")) {
    $r2BaseUrl = $localProps["ota.base.url"]
}
if ([string]::IsNullOrWhiteSpace($r2BaseUrl)) {
    $r2BaseUrl = "https://your-r2-bucket.r2.dev"
}

Write-Host "`n==========================================================" -ForegroundColor Green
Write-Host "  SUCCESS! NEW RELEASE PUBLISHED & DEPLOYED TO R2!        " -ForegroundColor Green
Write-Host "==========================================================" -ForegroundColor Green
Write-Host "APK Size:    $apkSizeMb MB" -ForegroundColor White
Write-Host "Public Link: $r2BaseUrl/antiporn-release.apk" -ForegroundColor Cyan
Write-Host "OTA Meta:    $r2BaseUrl/version.json" -ForegroundColor Cyan
Write-Host "Note: Existing users will download this update, and the QR code points to it automatically!" -ForegroundColor Yellow

if ($Channel -eq "stable") {
    Invoke-StableFcmBroadcast
}

if ($PublishToGitHub) {
    Write-Host "`n[6/6] Publishing GitHub Release via publish_github_release.ps1..." -ForegroundColor Green
    $ghReleaseScript = Join-Path $PSScriptRoot "publish_github_release.ps1"
    $ghParams = @{}
    if ($IncludeCanonicalAsset) {
        $ghParams["IncludeCanonicalAsset"] = $true
    }
    & $ghReleaseScript @ghParams
    if ($LASTEXITCODE -ne 0) {
        Write-Host "GitHub Release publishing failed!" -ForegroundColor Red
        exit 1
    }
}
} finally {
    Pop-Location
}
