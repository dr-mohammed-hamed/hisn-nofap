<#
.SYNOPSIS
    Deploys the local Waqf Support remote configuration (waqf_config.json) to Cloudflare R2
    with optional Ed25519 detached signature generation (waqf_config.json.sig).
.DESCRIPTION
    Reads local.properties / environment variables for the target R2 bucket and public base URL,
    validates waqf_config.json (strict UTF-8 JSON, placeholder guard against leaking 010XXXXXXXX),
    signs the exact UTF-8 payload bytes with Ed25519 when a signing key is present, verifies
    Wrangler authentication, and uploads waqf_config.json (and waqf_config.json.sig) with
    short-TTL cache headers.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $false)]
    [string]$BucketName = "antiporn-releases",

    [Parameter(Mandatory = $false)]
    [string]$ConfigFile = "scripts\waqf_config.json",

    [Parameter(Mandatory = $false)]
    [switch]$AllowPlaceholder,

    [Parameter(Mandatory = $false)]
    [switch]$GenerateSigningKey,

    [Parameter(Mandatory = $false)]
    [string]$SigningKeyPath = ".secrets\waqf_signing.pem"
)

$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent $PSScriptRoot

function Get-WaqfCryptoTool {
    if ($null -ne (Get-Command openssl -ErrorAction SilentlyContinue)) {
        return "openssl"
    }
    if ($null -ne (Get-Command python -ErrorAction SilentlyContinue)) {
        & python -c "import cryptography" 2>$null
        if ($LASTEXITCODE -eq 0) {
            return "python"
        }
    }
    return $null
}

function Get-Ed25519PublicKeyBase64 {
    param(
        [Parameter(Mandatory = $true)][string]$PrivateKeyPath,
        [Parameter(Mandatory = $true)][string]$Tool
    )
    if ($Tool -eq "openssl") {
        $tempDer = [System.IO.Path]::GetTempFileName()
        try {
            & openssl pkey -in $PrivateKeyPath -pubout -outform DER -out $tempDer 2>&1 | Out-Null
            if ($LASTEXITCODE -ne 0) {
                throw "openssl failed to extract Ed25519 public key (exit code $LASTEXITCODE)."
            }
            $derBytes = [System.IO.File]::ReadAllBytes($tempDer)
            if ($derBytes.Length -ne 44) {
                throw "Unexpected Ed25519 SPKI DER length: $($derBytes.Length) bytes (expected 44)."
            }
            $rawPubKey = New-Object byte[] 32
            [Array]::Copy($derBytes, 12, $rawPubKey, 0, 32)
            return [Convert]::ToBase64String($rawPubKey)
        } finally {
            if (Test-Path $tempDer) { Remove-Item $tempDer -Force -ErrorAction SilentlyContinue }
        }
    } else {
        $pyCode = @'
import base64, sys
from pathlib import Path
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

key = serialization.load_pem_private_key(Path(sys.argv[1]).read_bytes(), password=None)
if not isinstance(key, Ed25519PrivateKey):
    raise SystemExit("Key is not an Ed25519 private key.")
raw_pub = key.public_key().public_bytes(
    encoding=serialization.Encoding.Raw,
    format=serialization.PublicFormat.Raw,
)
if len(raw_pub) != 32:
    raise SystemExit(f"Unexpected raw public key length: {len(raw_pub)}")
print(base64.b64encode(raw_pub).decode("ascii"))
'@
        $pubKeyB64 = ($pyCode | & python - $PrivateKeyPath | Out-String).Trim()
        if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($pubKeyB64)) {
            throw "Python cryptography failed to extract Ed25519 public key (exit code $LASTEXITCODE)."
        }
        return $pubKeyB64
    }
}

function New-WaqfEd25519KeyPair {
    param(
        [Parameter(Mandatory = $true)][string]$OutputKeyPath,
        [Parameter(Mandatory = $true)][string]$Tool
    )
    $parentDir = Split-Path -Parent $OutputKeyPath
    if (-not [string]::IsNullOrWhiteSpace($parentDir) -and -not (Test-Path $parentDir)) {
        New-Item -ItemType Directory -Path $parentDir -Force | Out-Null
    }

    if ($Tool -eq "openssl") {
        & openssl genpkey -algorithm ED25519 -out $OutputKeyPath 2>&1 | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "openssl genpkey failed (exit code $LASTEXITCODE)."
        }
    } else {
        $pyCode = @'
import sys
from pathlib import Path
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

key = Ed25519PrivateKey.generate()
pem = key.private_bytes(
    encoding=serialization.Encoding.PEM,
    format=serialization.PrivateFormat.PKCS8,
    encryption_algorithm=serialization.NoEncryption(),
)
Path(sys.argv[1]).write_bytes(pem)
'@
        $pyCode | & python - $OutputKeyPath | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "Python cryptography failed to generate Ed25519 key (exit code $LASTEXITCODE)."
        }
    }

    return Get-Ed25519PublicKeyBase64 -PrivateKeyPath $OutputKeyPath -Tool $Tool
}

function New-WaqfEd25519SignatureBase64 {
    param(
        [Parameter(Mandatory = $true)][string]$PrivateKeyPath,
        [Parameter(Mandatory = $true)][string]$PayloadFilePath,
        [Parameter(Mandatory = $true)][string]$Tool
    )
    if ($Tool -eq "openssl") {
        $tempSig = [System.IO.Path]::GetTempFileName()
        try {
            & openssl pkeyutl -sign -inkey $PrivateKeyPath -rawin -in $PayloadFilePath -out $tempSig 2>&1 | Out-Null
            if ($LASTEXITCODE -ne 0) {
                throw "openssl pkeyutl -sign failed (exit code $LASTEXITCODE)."
            }
            $sigBytes = [System.IO.File]::ReadAllBytes($tempSig)
            if ($sigBytes.Length -ne 64) {
                throw "Unexpected Ed25519 signature length: $($sigBytes.Length) bytes (expected 64)."
            }
            return [Convert]::ToBase64String($sigBytes)
        } finally {
            if (Test-Path $tempSig) { Remove-Item $tempSig -Force -ErrorAction SilentlyContinue }
        }
    } else {
        $pyCode = @'
import base64, sys
from pathlib import Path
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey

key = serialization.load_pem_private_key(Path(sys.argv[1]).read_bytes(), password=None)
if not isinstance(key, Ed25519PrivateKey):
    raise SystemExit("Key is not an Ed25519 private key.")
payload = Path(sys.argv[2]).read_bytes()
sig = key.sign(payload)
if len(sig) != 64:
    raise SystemExit(f"Unexpected Ed25519 signature length: {len(sig)}")
print(base64.b64encode(sig).decode("ascii"))
'@
        $sigB64 = ($pyCode | & python - $PrivateKeyPath $PayloadFilePath | Out-String).Trim()
        if ($LASTEXITCODE -ne 0 -or [string]::IsNullOrWhiteSpace($sigB64)) {
            throw "Python cryptography failed to sign Waqf config (exit code $LASTEXITCODE)."
        }
        return $sigB64
    }
}

$resolvedSigningKeyPath = if ([System.IO.Path]::IsPathRooted($SigningKeyPath)) {
    $SigningKeyPath
} else {
    Join-Path $repoRoot $SigningKeyPath
}

if ($GenerateSigningKey) {
    Write-Host "==========================================================" -ForegroundColor Cyan
    Write-Host "  Hisn (AntiPorn) - Waqf Ed25519 Signing Key Generator    " -ForegroundColor Cyan
    Write-Host "==========================================================" -ForegroundColor Cyan

    $cryptoTool = Get-WaqfCryptoTool
    if ($null -eq $cryptoTool) {
        Write-Host "   -> Error: Neither 'openssl' nor Python 'cryptography' is available in PATH." -ForegroundColor Red
        Write-Host "   -> Install OpenSSL or run 'pip install cryptography' and retry." -ForegroundColor Yellow
        exit 1
    }

    if (Test-Path $resolvedSigningKeyPath) {
        Write-Host "   -> Warning: Signing key already exists at '$resolvedSigningKeyPath'." -ForegroundColor Yellow
        Write-Host "   -> Refusing to overwrite existing key so deployed clients are not invalidated." -ForegroundColor Yellow
        $existingPubB64 = Get-Ed25519PublicKeyBase64 -PrivateKeyPath $resolvedSigningKeyPath -Tool $cryptoTool
        Write-Host "`nExisting public key for local.properties:" -ForegroundColor Green
        Write-Host "waqf.public.key.b64=$existingPubB64" -ForegroundColor White
        exit 0
    }

    $pubKeyB64 = New-WaqfEd25519KeyPair -OutputKeyPath $resolvedSigningKeyPath -Tool $cryptoTool
    Write-Host "   -> Generated Ed25519 private key (using $cryptoTool): $resolvedSigningKeyPath" -ForegroundColor Green
    Write-Host "   -> Note: '.secrets/' is Git-ignored. Back up this private key securely and NEVER commit it." -ForegroundColor Gray
    Write-Host "`nAdd the following line to your local.properties:" -ForegroundColor Cyan
    Write-Host "waqf.public.key.b64=$pubKeyB64" -ForegroundColor White
    exit 0
}
$localPropsFile = Join-Path $repoRoot "local.properties"
$localProps = @{}
if (Test-Path $localPropsFile) {
    Get-Content $localPropsFile -Encoding UTF8 | ForEach-Object {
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

$r2BaseUrl = $env:CLOUDFLARE_R2_PUBLIC_URL
if ([string]::IsNullOrWhiteSpace($r2BaseUrl) -and $localProps.ContainsKey("ota.base.url")) {
    $r2BaseUrl = $localProps["ota.base.url"]
}

$resolvedConfigFile = $ConfigFile
if (-not (Test-Path $resolvedConfigFile) -and -not [System.IO.Path]::IsPathRooted($ConfigFile)) {
    $repoRelativePath = Join-Path $repoRoot $ConfigFile
    if (Test-Path $repoRelativePath) {
        $resolvedConfigFile = $repoRelativePath
    }
}

Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host "  Hisn (AntiPorn) - Waqf Config R2 Deployer               " -ForegroundColor Cyan
Write-Host "==========================================================" -ForegroundColor Cyan

# 1. Ensure local waqf_config.json exists
Write-Host "[1/4] Checking local Waqf configuration file..." -ForegroundColor Green
if (-not (Test-Path $resolvedConfigFile)) {
    Write-Host "   -> Error: Config file not found at '$ConfigFile'." -ForegroundColor Red
    Write-Host "   -> Copy 'scripts\waqf_config.example.json' to 'scripts\waqf_config.json'," -ForegroundColor Yellow
    Write-Host "      replace '010XXXXXXXX' with your real Vodafone Cash number, and re-run." -ForegroundColor Yellow
    Write-Host "   -> Note: 'scripts\waqf_config.json' is Git-ignored and will NEVER be committed." -ForegroundColor Gray
    exit 1
}

# 2. Validate UTF-8 JSON & check for unreplaced placeholder
Write-Host "[2/4] Validating JSON syntax and placeholder safety..." -ForegroundColor Green
try {
    $rawContent = Get-Content $resolvedConfigFile -Raw -Encoding UTF8
    if ([string]::IsNullOrWhiteSpace($rawContent)) {
        throw "Configuration file is empty."
    }
    $parsedConfig = $rawContent | ConvertFrom-Json
} catch {
    Write-Host "   -> Error: Invalid JSON in '$resolvedConfigFile': $($_.Exception.Message)" -ForegroundColor Red
    exit 1
}

$hasChannels = ($null -ne $parsedConfig.PSObject.Properties["channels"])
$hasHero = ($null -ne $parsedConfig.PSObject.Properties["hero"])
if (-not $hasChannels -and -not $hasHero) {
    Write-Host "   -> Error: Waqf config JSON must contain 'channels' or 'hero'." -ForegroundColor Red
    exit 1
}

$containsPlaceholder = $rawContent -match "010XXXXXXXX"
if ($containsPlaceholder) {
    if (-not $AllowPlaceholder) {
        Write-Host "   -> Error: Placeholder '010XXXXXXXX' is still present in '$resolvedConfigFile'." -ForegroundColor Red
        Write-Host "   -> Replace '010XXXXXXXX' with your actual Vodafone Cash number before deploying," -ForegroundColor Yellow
        Write-Host "      or pass -AllowPlaceholder if this is intentional for testing." -ForegroundColor Yellow
        exit 1
    } else {
        Write-Host "   -> Warning: Placeholder '010XXXXXXXX' detected, continuing because -AllowPlaceholder was specified." -ForegroundColor Yellow
    }
}

# Sanity-check channel actions to match WaqfActionValidator rules
if ($hasChannels -and $null -ne $parsedConfig.channels) {
    foreach ($channel in $parsedConfig.channels) {
        foreach ($actionProp in @("primaryAction", "secondaryAction")) {
            $action = $channel.$actionProp
            if ($null -eq $action) { continue }
            $actionType = [string]$action.type
            $actionTarget = [string]$action.target
            if ($actionType -eq "OPEN_URL" -and ($actionTarget -notmatch "^https://")) {
                Write-Host "   -> Error: Channel '$($channel.id)' $actionProp OPEN_URL target must start with 'https://'." -ForegroundColor Red
                exit 1
            }
            if ($actionType -eq "DIAL_USSD" -and -not $AllowPlaceholder -and ($actionTarget -notmatch "^[0-9*#]+$")) {
                Write-Host "   -> Error: Channel '$($channel.id)' $actionProp DIAL_USSD target '$actionTarget' must match '^[0-9*#]+$'." -ForegroundColor Red
                exit 1
            }
        }
    }
}
Write-Host "   -> JSON validated successfully." -ForegroundColor Gray

# 3. Verify Wrangler authentication
Write-Host "[3/4] Verifying Cloudflare Wrangler authentication..." -ForegroundColor Green
$wranglerCmd = Get-Command wrangler -ErrorAction SilentlyContinue
if ($null -eq $wranglerCmd) {
    Write-Host "   -> Error: 'wrangler' CLI not found in PATH. Install Wrangler and run 'wrangler login'." -ForegroundColor Red
    exit 1
}

$whoami = & wrangler whoami 2>&1
if ($LASTEXITCODE -ne 0) {
    Write-Host "   -> Error: Cloudflare authentication failed. Run 'wrangler login' first." -ForegroundColor Red
    Write-Host "   -> Details: $whoami" -ForegroundColor Gray
    exit 1
}
Write-Host "   -> Logged in to Cloudflare successfully!" -ForegroundColor Gray

# 4. Upload waqf_config.json (and Ed25519 signature waqf_config.json.sig if signing key exists) to Cloudflare R2
$sigUploaded = $false
$tempSigFile = $null
try {
    if (Test-Path $resolvedSigningKeyPath) {
        Write-Host "[4/4] Signing '$resolvedConfigFile' with Ed25519 and uploading to '$BucketName'..." -ForegroundColor Green
        $cryptoTool = Get-WaqfCryptoTool
        if ($null -eq $cryptoTool) {
            Write-Host "   -> Error: Signing key found at '$resolvedSigningKeyPath', but neither 'openssl' nor Python 'cryptography' is available." -ForegroundColor Red
            exit 1
        }
        $signatureB64 = New-WaqfEd25519SignatureBase64 -PrivateKeyPath $resolvedSigningKeyPath -PayloadFilePath $resolvedConfigFile -Tool $cryptoTool
        $tempSigFile = [System.IO.Path]::GetTempFileName()
        [System.IO.File]::WriteAllText($tempSigFile, $signatureB64, (New-Object System.Text.UTF8Encoding($false)))
        Write-Host "   -> Computed Ed25519 signature (using $cryptoTool): $($signatureB64.Substring(0, 16))..." -ForegroundColor Gray
    } else {
        Write-Host "[4/4] Uploading '$resolvedConfigFile' to '$BucketName/waqf_config.json'..." -ForegroundColor Green
        Write-Host "   -> Warning: Ed25519 signing key not found at '$resolvedSigningKeyPath'." -ForegroundColor Yellow
        Write-Host "      'waqf_config.json.sig' will NOT be uploaded. Run '.\scripts\deploy_waqf_config.ps1 -GenerateSigningKey' to enable signed configs." -ForegroundColor Yellow
    }

    $uploadResult = & wrangler r2 object put "$BucketName/waqf_config.json" `
        --file="$resolvedConfigFile" `
        --content-type="application/json; charset=utf-8" `
        --cache-control="public, max-age=60, must-revalidate" `
        --remote `
        --force 2>&1

    Write-Host "   -> $uploadResult" -ForegroundColor Gray
    if ($LASTEXITCODE -ne 0) {
        Write-Host "   -> Error: Failed to upload waqf_config.json to Cloudflare R2 (exit code $LASTEXITCODE)." -ForegroundColor Red
        exit 1
    }

    if ($null -ne $tempSigFile) {
        $sigUploadResult = & wrangler r2 object put "$BucketName/waqf_config.json.sig" `
            --file="$tempSigFile" `
            --content-type="text/plain; charset=utf-8" `
            --cache-control="public, max-age=60, must-revalidate" `
            --remote `
            --force 2>&1

        Write-Host "   -> $sigUploadResult" -ForegroundColor Gray
        if ($LASTEXITCODE -ne 0) {
            Write-Host "   -> Error: Failed to upload waqf_config.json.sig to Cloudflare R2 (exit code $LASTEXITCODE)." -ForegroundColor Red
            exit 1
        }
        $sigUploaded = $true
    }
} finally {
    if ($null -ne $tempSigFile -and (Test-Path $tempSigFile)) {
        Remove-Item $tempSigFile -Force -ErrorAction SilentlyContinue
    }
}

$publicEndpoint = if (-not [string]::IsNullOrWhiteSpace($r2BaseUrl)) {
    "$($r2BaseUrl.TrimEnd('/'))/waqf_config.json"
} else {
    "<ota.base.url>/waqf_config.json (configure ota.base.url in local.properties)"
}

Write-Host "`n==========================================================" -ForegroundColor Cyan
Write-Host "  WAQF CONFIG DEPLOYMENT COMPLETE!                        " -ForegroundColor Cyan
Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host "Bucket:    $BucketName" -ForegroundColor White
Write-Host "Object:    waqf_config.json" -ForegroundColor White
if ($sigUploaded) {
    Write-Host "Signature: waqf_config.json.sig (Ed25519 Base64)" -ForegroundColor Green
} else {
    Write-Host "Signature: (unsigned - no signing key present)" -ForegroundColor Yellow
}
Write-Host "Endpoint:  $publicEndpoint" -ForegroundColor Green
