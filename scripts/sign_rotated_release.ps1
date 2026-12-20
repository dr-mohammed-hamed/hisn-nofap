# AntiPorn - Official Rotated Release Signer
# Signs the release APK using the official custom key and links it to the legacy AOSP testkey via Signature Scheme v3 Lineage.

[CmdletBinding()]
param(
    [Parameter(Mandatory = $false)]
    [switch]$RegenerateLineage
)

$buildToolsDir = (Get-ChildItem -Path "$env:LOCALAPPDATA\Android\Sdk\build-tools" -Filter apksigner.bat -Recurse | Select-Object -First 1).DirectoryName
$apksigner = Join-Path $buildToolsDir "apksigner.bat"

$projectRoot = Split-Path -Parent $PSScriptRoot
$oldKeystore = Join-Path $projectRoot "app\keystore\testkey.p12"
$newKeystore = Join-Path $projectRoot "app\keystore\antiporn-release.jks"
$lineageFile = Join-Path $projectRoot "app\keystore\signing_lineage.bin"
$inputApk    = Join-Path $projectRoot "app\build\outputs\apk\release\app-release.apk"
$outputApk   = Join-Path $projectRoot "app\build\outputs\apk\release\app-release-rotated.apk"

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

$newKeyPass = $env:RELEASE_KEYSTORE_PASSWORD
if ([string]::IsNullOrWhiteSpace($newKeyPass) -and $localProps.ContainsKey("release.keystore.password")) {
    $newKeyPass = $localProps["release.keystore.password"]
}
if ([string]::IsNullOrWhiteSpace($newKeyPass)) {
    $secPass = Read-Host -Prompt "Enter password for antiporn-release.jks" -AsSecureString
    $bstr = [System.Runtime.InteropServices.Marshal]::SecureStringToBSTR($secPass)
    $newKeyPass = [System.Runtime.InteropServices.Marshal]::PtrToStringAuto($bstr)
    [System.Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
}

if ($RegenerateLineage -or -not (Test-Path $lineageFile)) {
    Write-Host "[1/3] Generating Signing Certificate Lineage proof..." -ForegroundColor Cyan
    # Security Note (Finding 17):
    # Restrict the legacy AOSP testkey's rotated capabilities to the minimum required.
    # --set-installed-data true MUST remain true while legacy pre-rotation testkey installs still
    # exist in the wild so Android permits in-place upgrades without wiping existing app data.
    # Once telemetry confirms all active installations have migrated to the rotated v3 release key,
    # re-run with -RegenerateLineage and change --set-installed-data to false to revoke it completely.
    & $apksigner rotate `
        --out $lineageFile `
        --old-signer --ks $oldKeystore --ks-key-alias "androiddebugkey" --ks-pass "pass:android" --key-pass "pass:android" `
        --set-installed-data true `
        --set-shared-uid false `
        --set-permission false `
        --set-rollback false `
        --set-auth false `
        --new-signer --ks $newKeystore --ks-key-alias "antiporn" --ks-pass "pass:$newKeyPass" --key-pass "pass:$newKeyPass"
    if ($LASTEXITCODE -ne 0) {
        Write-Error "apksigner rotate failed with exit code $LASTEXITCODE."
        exit $LASTEXITCODE
    }
}

Write-Host "[2/3] Signing APK with v2/v3 Lineage Rotation..." -ForegroundColor Cyan
& $apksigner sign `
    --ks $oldKeystore --ks-key-alias "androiddebugkey" --ks-pass "pass:android" --key-pass "pass:android" `
    --next-signer `
    --ks $newKeystore --ks-key-alias "antiporn" --ks-pass "pass:$newKeyPass" --key-pass "pass:$newKeyPass" `
    --lineage $lineageFile `
    --out $outputApk `
    $inputApk
if ($LASTEXITCODE -ne 0) {
    Write-Error "apksigner sign failed with exit code $LASTEXITCODE."
    exit $LASTEXITCODE
}

Write-Host "[3/3] Verifying APK Signature..." -ForegroundColor Cyan
& $apksigner verify --verbose --print-certs $outputApk
if ($LASTEXITCODE -ne 0) {
    Write-Error "apksigner verify failed with exit code $LASTEXITCODE."
    exit $LASTEXITCODE
}

Write-Host "`nSUCCESS! Rotated APK generated at: $outputApk" -ForegroundColor Green
