<#
.SYNOPSIS
    Automated Cloudflare R2 Distribution Deployer for AntiPorn App.
.DESCRIPTION
    Creates the dedicated R2 bucket, uploads the signed rotated release APK
    and version metadata, and outputs the provisioning endpoints.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $false)]
    [string]$BucketName = "antiporn-releases",

    [Parameter(Mandatory = $false)]
    [string]$ApkSourcePath = "app\build\outputs\apk\release\app-release-rotated.apk",

    [Parameter(Mandatory = $false)]
    [string]$VersionFile = "version.json",

    [Parameter(Mandatory = $false)]
    [ValidateSet("stable", "beta")]
    [string]$Channel = "stable",

    [Parameter(Mandatory = $false)]
    [switch]$PromoteBetaToStable
)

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

if ([string]::IsNullOrWhiteSpace($BucketName) -or $BucketName -eq "antiporn-releases") {
    if ($env:CLOUDFLARE_R2_BUCKET) {
        $BucketName = $env:CLOUDFLARE_R2_BUCKET
    } elseif ($localProps.ContainsKey("r2.bucket.name")) {
        $BucketName = $localProps["r2.bucket.name"]
    }
}

Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host "  AntiPorn - Cloudflare R2 Deployment Hub                 " -ForegroundColor Cyan
Write-Host "==========================================================" -ForegroundColor Cyan

# 1. Verify Wrangler authentication
Write-Host "[1/4] Verifying Cloudflare Authentication..." -ForegroundColor Green
try {
    $whoami = wrangler whoami 2>&1
    Write-Host "   -> Logged in to Cloudflare successfully!" -ForegroundColor Gray
} catch {
    Write-Host "   -> Error: Please ensure 'wrangler login' has completed successfully." -ForegroundColor Red
    return
}

# 2. Check or Create R2 Bucket
Write-Host "[2/4] Ensuring R2 Bucket '$BucketName' exists..." -ForegroundColor Green
$buckets = wrangler r2 bucket list 2>&1
if ($buckets -match $BucketName) {
    Write-Host "   -> Bucket '$BucketName' already exists." -ForegroundColor Gray
} else {
    Write-Host "   -> Creating R2 Bucket '$BucketName'..." -ForegroundColor Yellow
    $createResult = wrangler r2 bucket create $BucketName 2>&1
    Write-Host "   -> $createResult" -ForegroundColor Gray
}

# 3. Handle PromoteBetaToStable fast-path (no rebuild/re-sign)
if ($PromoteBetaToStable) {
    $betaVersionFile = "version-beta.json"
    if (-not (Test-Path $betaVersionFile)) {
        Write-Host "Error: $betaVersionFile not found. Cannot promote beta to stable." -ForegroundColor Red
        exit 1
    }
    $betaMeta = Get-Content $betaVersionFile -Raw -Encoding UTF8 | ConvertFrom-Json
    if ([string]::IsNullOrWhiteSpace($betaMeta.sha256ApkHash) -or
        -not $betaMeta.fileSizeBytes -or
        [string]::IsNullOrWhiteSpace($betaMeta.downloadUrl)) {
        Write-Host "Error: $betaVersionFile is missing sha256ApkHash, fileSizeBytes, or downloadUrl." -ForegroundColor Red
        exit 1
    }

    Copy-Item -Path $betaVersionFile -Destination "version.json" -Force
    Write-Host "[3/3] Promoting $betaVersionFile -> $BucketName/version.json..." -ForegroundColor Green
    $promoteRes = wrangler r2 object put "$BucketName/version.json" --file="version.json" --content-type="application/json" --remote --force 2>&1
    Write-Host "   -> $promoteRes" -ForegroundColor Gray
    Write-Host "`nPROMOTION COMPLETE! version.json now points to versionCode $($betaMeta.versionCode) ($($betaMeta.versionName))." -ForegroundColor Cyan
    return
}

# 3. Read version metadata to get versioned APK naming
$versionName = "latest"
$versionCode = "0"
if (Test-Path $VersionFile) {
    try {
        $vObjMeta = Get-Content $VersionFile -Raw -Encoding UTF8 | ConvertFrom-Json
        if (-not [string]::IsNullOrWhiteSpace($vObjMeta.versionName)) {
            $versionName = $vObjMeta.versionName
        }
        if ($vObjMeta.versionCode) {
            $versionCode = $vObjMeta.versionCode
        }
    } catch {}
}
$versionedApkName = if ($Channel -eq "beta") {
    "antiporn-beta-v$versionName-b$versionCode.apk"
} else {
    "antiporn-release-v$versionName.apk"
}
$remoteVersionFile = if ($Channel -eq "beta") { "version-beta.json" } else { "version.json" }

# 3. Upload release APK
if (-not (Test-Path $ApkSourcePath)) {
    Write-Host "Error: Release APK not found at $ApkSourcePath" -ForegroundColor Red
    return
}
$apkSizeMb = [math]::Round((Get-Item $ApkSourcePath).Length / 1MB, 2)
if ($Channel -eq "beta") {
    Write-Host "[3/4] Uploading BETA APK $ApkSourcePath ($apkSizeMb MB) to $BucketName/$versionedApkName..." -ForegroundColor Green
    $uploadVersionedApk = wrangler r2 object put "$BucketName/$versionedApkName" --file="$ApkSourcePath" --content-type="application/vnd.android.package-archive" --remote --force 2>&1
    Write-Host "   -> $uploadVersionedApk" -ForegroundColor Gray
} else {
    Write-Host "[3/4] Uploading $ApkSourcePath ($apkSizeMb MB) to $BucketName/$versionedApkName and antiporn-release.apk..." -ForegroundColor Green
    $uploadVersionedApk = wrangler r2 object put "$BucketName/$versionedApkName" --file="$ApkSourcePath" --content-type="application/vnd.android.package-archive" --remote --force 2>&1
    Write-Host "   -> $uploadVersionedApk" -ForegroundColor Gray

    $uploadApk = wrangler r2 object put "$BucketName/antiporn-release.apk" --file="$ApkSourcePath" --content-type="application/vnd.android.package-archive" --remote --force 2>&1
    Write-Host "   -> $uploadApk" -ForegroundColor Gray
}

# 4. Upload OTA metadata (version.json or version-beta.json)
if (Test-Path $VersionFile) {
    $r2BaseUrl = $env:CLOUDFLARE_R2_PUBLIC_URL
    if ([string]::IsNullOrWhiteSpace($r2BaseUrl) -and $localProps.ContainsKey("ota.base.url")) {
        $r2BaseUrl = $localProps["ota.base.url"]
    }
    
    $tempVersionFile = Join-Path $env:TEMP "version_upload.json"
    $vObj = Get-Content $VersionFile -Raw -Encoding UTF8 | ConvertFrom-Json
    $vObj.apkFileName = $versionedApkName
    if (-not [string]::IsNullOrWhiteSpace($r2BaseUrl)) {
        $vObj.downloadUrl = "$($r2BaseUrl.TrimEnd('/'))/$versionedApkName"
    }
    $jsonContent = $vObj | ConvertTo-Json -Depth 4
    [System.IO.File]::WriteAllText($VersionFile, $jsonContent, [System.Text.UTF8Encoding]::new($false))
    [System.IO.File]::WriteAllText($tempVersionFile, $jsonContent, [System.Text.UTF8Encoding]::new($false))

    Write-Host "[4/4] Uploading $VersionFile to $BucketName/$remoteVersionFile..." -ForegroundColor Green
    $uploadVer = wrangler r2 object put "$BucketName/$remoteVersionFile" --file="$tempVersionFile" --content-type="application/json" --remote --force 2>&1
    Write-Host "   -> $uploadVer" -ForegroundColor Gray
    Remove-Item $tempVersionFile -Force -ErrorAction SilentlyContinue
}

Write-Host "`n==========================================================" -ForegroundColor Cyan
Write-Host "  DEPLOYMENT COMPLETE!                                    " -ForegroundColor Cyan
Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host "Bucket:  $BucketName" -ForegroundColor White
Write-Host "Channel: $Channel" -ForegroundColor White
Write-Host "APK:     $versionedApkName" -ForegroundColor White
Write-Host "OTA:     $remoteVersionFile" -ForegroundColor White
