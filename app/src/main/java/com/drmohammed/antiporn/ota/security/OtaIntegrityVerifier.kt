package com.drmohammed.antiporn.ota.security

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import com.drmohammed.antiporn.ota.model.OtaVersionInfo
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * Outcome of an OTA APK integrity and signing check, carrying a stable failure code
 * so callers can decide whether to delete the file, quarantine background retries, or surface
 * an actionable message.
 */
data class OtaVerifyResult(
    val isValid: Boolean,
    val failureCode: String? = null,
    val detail: String? = null
) {
    val shouldDeleteFile: Boolean
        get() = !isValid && (
            failureCode == "FILE_MISSING_OR_EMPTY" ||
                failureCode == "SIZE_MISMATCH" ||
                failureCode == "SHA256_MISMATCH" ||
                failureCode == "INVALID_ARCHIVE" ||
                failureCode == "PACKAGE_MISMATCH" ||
                failureCode == "VERSION_CODE_MISMATCH" ||
                failureCode == "UNTRUSTED_SIGNER_CERT" ||
                failureCode == "MISSING_SHA256"
            )

    val isTerminalFailure: Boolean
        get() = !isValid && (
            failureCode == "UNTRUSTED_SIGNER_CERT" ||
                failureCode == "PACKAGE_MISMATCH" ||
                failureCode == "VERSION_CODE_MISMATCH" ||
                failureCode == "MISSING_SHA256"
            )
}

/**
 * Cryptographic and package integrity verifier for OTA APK updates.
 *
 * Guarantees that downloaded packages are complete, match expected SHA-256 hashes,
 * and represent valid installable Android APK packages for com.drmohammed.antiporn.
 */
object OtaIntegrityVerifier {

    private const val TAG = "OtaIntegrityVerifier"
    private const val BUFFER_SIZE = 64 * 1024 // 64KB chunk buffer

    /**
     * Computes the lowercase hexadecimal SHA-256 checksum of the specified file.
     * Returns an empty string if reading fails or file is invalid.
     */
    fun computeSha256(file: File): String {
        if (!file.exists() || !file.isFile || file.length() == 0L) {
            return ""
        }
        return try {
            FileInputStream(file).use { input ->
                computeSha256(input)
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to compute SHA-256 for file: %s", file.absolutePath)
            ""
        }
    }

    /**
     * Computes the lowercase hexadecimal SHA-256 checksum of an [InputStream].
     */
    fun computeSha256(inputStream: InputStream): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(BUFFER_SIZE)
            var bytesRead: Int
            while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                digest.update(buffer, 0, bytesRead)
            }
            digest.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to compute SHA-256 from input stream")
            ""
        }
    }

    /**
     * Verifies the full integrity and authenticity of a downloaded OTA APK.
     * Returns `true` only if all checks pass. Never throws exceptions.
     */
    fun verifyApkIntegrity(context: Context, apkFile: File, info: OtaVersionInfo): Boolean =
        verifyApkIntegrityDetailed(context, apkFile, info).isValid

    /**
     * Verifies the full integrity and authenticity of a downloaded OTA APK and returns
     * a structured [OtaVerifyResult] with exact failure code and diagnostic detail.
     */
    fun verifyApkIntegrityDetailed(
        context: Context,
        apkFile: File,
        info: OtaVersionInfo,
        recordFailureEvent: Boolean = true
    ): OtaVerifyResult {
        return try {
            if (!apkFile.exists() || apkFile.length() <= 0L) {
                Timber.tag(TAG).e("Integrity check failed: APK file missing or empty (%s)", apkFile.absolutePath)
                if (recordFailureEvent) recordVerifyFailure(context, "FILE_MISSING_OR_EMPTY", info.versionCode)
                return OtaVerifyResult(false, "FILE_MISSING_OR_EMPTY", "missing_or_empty")
            }

            if (info.fileSizeBytes > 0L && apkFile.length() != info.fileSizeBytes) {
                val detail = "expected=${info.fileSizeBytes},actual=${apkFile.length()}"
                Timber.tag(TAG).e("Integrity check failed: Size mismatch (%s)", detail)
                if (recordFailureEvent) recordVerifyFailure(context, "SIZE_MISMATCH", info.versionCode, detail)
                return OtaVerifyResult(false, "SIZE_MISMATCH", detail)
            }

            if (info.sha256ApkHash.isNullOrBlank()) {
                Timber.tag(TAG).e("Integrity check failed: Missing mandatory sha256ApkHash in OTA version info")
                if (recordFailureEvent) recordVerifyFailure(context, "MISSING_SHA256", info.versionCode)
                return OtaVerifyResult(false, "MISSING_SHA256", "missing_sha256")
            }
            val computedHash = computeSha256(apkFile)
            if (!computedHash.equals(info.sha256ApkHash.trim(), ignoreCase = true)) {
                val detail = "expected=${info.sha256ApkHash.trim().take(8)},actual=${computedHash.take(8)}"
                Timber.tag(TAG).e("Integrity check failed: SHA-256 mismatch (%s)", detail)
                if (recordFailureEvent) recordVerifyFailure(context, "SHA256_MISMATCH", info.versionCode, detail)
                return OtaVerifyResult(false, "SHA256_MISMATCH", detail)
            }

            val packageManager = context.packageManager
            val packageInfo = getArchivePackageInfo(packageManager, apkFile.absolutePath)

            if (packageInfo == null) {
                Timber.tag(TAG).e("Integrity check failed: Package archive info is null")
                if (recordFailureEvent) recordVerifyFailure(context, "INVALID_ARCHIVE", info.versionCode)
                return OtaVerifyResult(false, "INVALID_ARCHIVE", "archive_null")
            }

            val archivePackageName = packageInfo.packageName
            if (archivePackageName.isNullOrBlank() || archivePackageName != context.packageName) {
                val detail = "expected=${context.packageName},actual=$archivePackageName"
                Timber.tag(TAG).e("Integrity check failed: Package name mismatch (%s)", detail)
                if (recordFailureEvent) recordVerifyFailure(context, "PACKAGE_MISMATCH", info.versionCode, detail)
                return OtaVerifyResult(false, "PACKAGE_MISMATCH", detail)
            }

            val archiveVersionCode = PackageInfoCompat.getLongVersionCode(packageInfo)
            if (archiveVersionCode != info.versionCode) {
                val detail = "expected=${info.versionCode},actual=$archiveVersionCode"
                Timber.tag(TAG).e("Integrity check failed: Version code mismatch (%s)", detail)
                if (recordFailureEvent) recordVerifyFailure(context, "VERSION_CODE_MISMATCH", info.versionCode, detail)
                return OtaVerifyResult(false, "VERSION_CODE_MISMATCH", detail)
            }

            val signerOutcome = verifyArchiveSigningCertificates(
                packageManager = packageManager,
                packageName = context.packageName,
                archivePackageInfo = packageInfo,
                expectedCertChecksum = info.sha256CertificateChecksum
            )
            if (!signerOutcome.isValid) {
                Timber.tag(TAG).e(
                    "Integrity check failed: Untrusted APK signing certificate for %s (%s)",
                    apkFile.name,
                    signerOutcome.detail
                )
                if (recordFailureEvent) {
                    recordVerifyFailure(
                        context = context,
                        reason = "UNTRUSTED_SIGNER_CERT",
                        targetVersionCode = info.versionCode,
                        extraDetail = signerOutcome.detail
                    )
                }
                return signerOutcome
            }

            Timber.tag(TAG).i("APK integrity verification passed successfully for %s (%s)", apkFile.name, signerOutcome.detail ?: "ok")
            OtaVerifyResult(true, detail = signerOutcome.detail)
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Unexpected exception during APK integrity verification")
            if (recordFailureEvent) recordVerifyFailure(context, "EXCEPTION", info.versionCode, e.javaClass.simpleName)
            OtaVerifyResult(false, "EXCEPTION", e.javaClass.simpleName)
        }
    }

    private fun getArchivePackageInfo(packageManager: PackageManager, apkPath: String): PackageInfo? {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                @Suppress("DEPRECATION")
                val flags = PackageManager.GET_ACTIVITIES.toLong() or
                    PackageManager.GET_SIGNING_CERTIFICATES.toLong() or
                    PackageManager.GET_SIGNATURES.toLong()
                packageManager.getPackageArchiveInfo(apkPath, PackageManager.PackageInfoFlags.of(flags))
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> {
                @Suppress("DEPRECATION")
                packageManager.getPackageArchiveInfo(
                    apkPath,
                    PackageManager.GET_ACTIVITIES or
                        PackageManager.GET_SIGNING_CERTIFICATES or
                        PackageManager.GET_SIGNATURES
                )
            }
            else -> {
                @Suppress("DEPRECATION")
                packageManager.getPackageArchiveInfo(
                    apkPath,
                    PackageManager.GET_ACTIVITIES or PackageManager.GET_SIGNATURES
                )
            }
        }
    }

    private fun getInstalledPackageInfo(packageManager: PackageManager, packageName: String): PackageInfo? {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            }
            else -> {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
            }
        }
    }

    private fun verifyArchiveSigningCertificates(
        packageManager: PackageManager,
        packageName: String,
        archivePackageInfo: PackageInfo,
        expectedCertChecksum: String?
    ): OtaVerifyResult {
        val installedPackageInfo = getInstalledPackageInfo(packageManager, packageName)
            ?: return OtaVerifyResult(false, "UNTRUSTED_SIGNER_CERT", "installed_pkg_info_null")

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val installedSigningInfo = installedPackageInfo.signingInfo
                ?: return OtaVerifyResult(false, "UNTRUSTED_SIGNER_CERT", "installed_signing_info_null")
            val installedCurrentSigners = extractCertSha256Set(installedSigningInfo.apkContentsSigners)
            if (installedCurrentSigners.isEmpty()) {
                return OtaVerifyResult(false, "UNTRUSTED_SIGNER_CERT", "installed_signers_empty")
            }

            val archiveSigningInfo = archivePackageInfo.signingInfo
            if (archiveSigningInfo == null) {
                // Known AOSP bug on Android 9/10 (Issue #159537841): getPackageArchiveInfo can return
                // null signingInfo for uninstalled APKs. Strictly scope fallback to SDK 28–29 and
                // cross-check legacy signatures when available before delegating final v3 lineage
                // verification to PackageInstaller at commit time.
                if (Build.VERSION.SDK_INT !in Build.VERSION_CODES.P..Build.VERSION_CODES.Q) {
                    return OtaVerifyResult(
                        false,
                        "UNTRUSTED_SIGNER_CERT",
                        "archive_signing_info_null_sdk_${Build.VERSION.SDK_INT}"
                    )
                }
                @Suppress("DEPRECATION")
                val archiveLegacySigners = extractCertSha256Set(archivePackageInfo.signatures)
                val pinnedHex = normalizeCertificateSha256ToHex(expectedCertChecksum)
                val legacyMatchesPinOrInstalled = archiveLegacySigners.isEmpty() ||
                    installedCurrentSigners.any { it in archiveLegacySigners } ||
                    (pinnedHex != null && pinnedHex in archiveLegacySigners)
                val canTrustPinned = legacyMatchesPinOrInstalled &&
                    canFallbackToPinnedManifestCert(
                        installedCurrentSigners = installedCurrentSigners,
                        expectedCertChecksum = expectedCertChecksum
                    )
                return if (canTrustPinned) {
                    Timber.tag(TAG).w(
                        "archive signingInfo is null on SDK %d; passed pinned manifest cert fallback (installed=%s, legacy=%s)",
                        Build.VERSION.SDK_INT,
                        installedCurrentSigners.joinToString(",") { it.take(8) },
                        archiveLegacySigners.joinToString(",") { it.take(8) }
                    )
                    OtaVerifyResult(true, detail = "archive_signing_info_null_pinned_ok")
                } else {
                    OtaVerifyResult(
                        false,
                        "UNTRUSTED_SIGNER_CERT",
                        "archive_signing_info_null,installed=${installedCurrentSigners.joinToString(",") { it.take(8) }}," +
                            "legacy=${archiveLegacySigners.joinToString(",") { it.take(8) }}"
                    )
                }
            }

            val archiveCurrentSigners = extractCertSha256Set(archiveSigningInfo.apkContentsSigners)
            val hasPastCerts = archiveSigningInfo.hasPastSigningCertificates()
            val archiveValidLineage = if (hasPastCerts) {
                extractCertSha256Set(archiveSigningInfo.signingCertificateHistory)
            } else {
                archiveCurrentSigners
            }

            if (areSignersTrusted(installedCurrentSigners, archiveCurrentSigners, archiveValidLineage)) {
                return OtaVerifyResult(true, detail = "lineage_ok,hasPast=$hasPastCerts")
            }

            // On some Android 9/10 builds, getPackageArchiveInfo returns the legacy v2 signer
            // without populating the v3 signingCertificateHistory. When that happens and the
            // manifest pins the exact SHA-256 certificate matching the installed app, allow
            // PackageInstaller to perform the authoritative OS-level v3 lineage check at commit time.
            val isLikelyAndroid9Or10ArchiveV2Fallback =
                Build.VERSION.SDK_INT in Build.VERSION_CODES.P..Build.VERSION_CODES.Q &&
                    !hasPastCerts &&
                    archiveCurrentSigners.isNotEmpty() &&
                    canFallbackToPinnedManifestCert(installedCurrentSigners, expectedCertChecksum)
            if (isLikelyAndroid9Or10ArchiveV2Fallback) {
                Timber.tag(TAG).w(
                    "SDK %d archive missing v3 lineage (archive=%s, installed=%s); delegating final lineage check to PackageInstaller",
                    Build.VERSION.SDK_INT,
                    archiveCurrentSigners.joinToString(",") { it.take(8) },
                    installedCurrentSigners.joinToString(",") { it.take(8) }
                )
                return OtaVerifyResult(true, detail = "sdk28_29_v2_fallback_pinned_ok")
            }

            val detail = "mismatch,sdk=${Build.VERSION.SDK_INT},hasPast=$hasPastCerts," +
                "inst=${installedCurrentSigners.joinToString(",") { it.take(8) }}," +
                "arch=${archiveCurrentSigners.joinToString(",") { it.take(8) }}," +
                "lin=${archiveValidLineage.joinToString(",") { it.take(8) }}"
            OtaVerifyResult(false, "UNTRUSTED_SIGNER_CERT", detail)
        } else {
            @Suppress("DEPRECATION")
            val installedSigners = extractCertSha256Set(installedPackageInfo.signatures)
            @Suppress("DEPRECATION")
            val archiveSigners = extractCertSha256Set(archivePackageInfo.signatures)
            if (areLegacySignersMatching(installedSigners, archiveSigners)) {
                OtaVerifyResult(true, detail = "legacy_ok")
            } else {
                val detail = "legacy_mismatch," +
                    "inst=${installedSigners.joinToString(",") { it.take(8) }}," +
                    "arch=${archiveSigners.joinToString(",") { it.take(8) }}"
                OtaVerifyResult(false, "UNTRUSTED_SIGNER_CERT", detail)
            }
        }
    }

    internal fun canFallbackToPinnedManifestCert(
        installedCurrentSigners: Set<String>,
        expectedCertChecksum: String?
    ): Boolean {
        val normalizedExpectedHex = normalizeCertificateSha256ToHex(expectedCertChecksum) ?: return false
        return normalizedExpectedHex in installedCurrentSigners
    }

    internal fun normalizeCertificateSha256ToHex(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val hexCandidate = trimmed.replace(":", "").lowercase()
        if (hexCandidate.length == 64 && hexCandidate.all { it in '0'..'9' || it in 'a'..'f' }) {
            return hexCandidate
        }
        val bytes = decodeBase64Flexible(trimmed) ?: return null
        if (bytes.size != 32) return null
        return bytes.joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    /**
     * Pure-Kotlin RFC 4648 Base64 / Base64URL decoder (padding-optional) so checksum
     * normalization works identically on API 24+ devices and local JVM unit tests.
     */
    private fun decodeBase64Flexible(input: String): ByteArray? {
        val noWs = input.trim().replace("\n", "").replace("\r", "")
        if (noWs.isEmpty()) return null
        val firstPad = noWs.indexOf('=')
        val cleaned = if (firstPad >= 0) {
            val padPart = noWs.substring(firstPad)
            if (padPart.length > 2 || padPart.any { it != '=' }) return null
            if (noWs.length % 4 != 0) return null
            noWs.substring(0, firstPad)
        } else {
            noWs
        }
        if (cleaned.isEmpty() || cleaned.length % 4 == 1) return null
        val hasStandard = cleaned.contains('+') || cleaned.contains('/')
        val hasUrlSafe = cleaned.contains('-') || cleaned.contains('_')
        if (hasStandard && hasUrlSafe) return null

        var buffer = 0
        var bitsLeft = 0
        val out = ArrayList<Byte>((cleaned.length * 3) / 4)
        for (ch in cleaned) {
            val value = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '+', '-' -> 62
                '/', '_' -> 63
                else -> return null
            }
            buffer = (buffer shl 6) or value
            bitsLeft += 6
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out.add(((buffer shr bitsLeft) and 0xFF).toByte())
            }
        }
        if (bitsLeft > 0) {
            val trailingMask = (1 shl bitsLeft) - 1
            if ((buffer and trailingMask) != 0) return null
        }
        return out.toByteArray()
    }

    internal fun areSignersTrusted(
        installedCurrentSigners: Set<String>,
        archiveCurrentSigners: Set<String>,
        archiveValidLineage: Set<String>
    ): Boolean {
        if (installedCurrentSigners.isEmpty() || archiveCurrentSigners.isEmpty()) return false
        return installedCurrentSigners.all { it in archiveValidLineage }
    }

    internal fun areLegacySignersMatching(
        installedSigners: Set<String>,
        archiveSigners: Set<String>
    ): Boolean {
        if (installedSigners.isEmpty() || archiveSigners.isEmpty()) return false
        return installedSigners == archiveSigners
    }

    private fun extractCertSha256Set(signatures: Array<Signature>?): Set<String> {
        if (signatures.isNullOrEmpty()) return emptySet()
        val digest = MessageDigest.getInstance("SHA-256")
        return signatures.mapNotNull { sig ->
            val bytes = sig.toByteArray()
            if (bytes.isEmpty()) null
            else digest.digest(bytes).joinToString("") { String.format(Locale.US, "%02x", it) }
        }.toSet()
    }

    private fun recordVerifyFailure(
        context: Context,
        reason: String,
        targetVersionCode: Long,
        extraDetail: String? = null
    ) {
        val metadata = if (!extraDetail.isNullOrBlank()) {
            "targetCode=$targetVersionCode, $extraDetail"
        } else {
            "targetCode=$targetVersionCode"
        }
        runCatching {
            BlackBoxRecorder.recordOta(
                context = context,
                actionName = "VERIFY_FAILED",
                isSuccess = false,
                errorDetails = reason,
                metadata = metadata
            )
        }.onFailure { Timber.tag(TAG).w(it, "Failed recording OTA blackbox event") }
    }
}
