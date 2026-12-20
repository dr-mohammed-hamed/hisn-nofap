package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.engine.SecondaryProfileDetector
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.AdbClient
import io.github.rhythmcache.adb.ShellResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import timber.log.Timber
import java.util.Locale

/**
 * Inspects and cleans up secondary OS users/profiles over an active local ADB shell session
 * before Device Owner promotion alters system state.
 */
object AdbSecondaryUserInspector {

    private const val TAG = "AntiPorn_AdbUserInsp"
    private const val REMOVAL_POLL_INTERVAL_MS = 400L
    internal const val TOTAL_REMOVAL_POLL_TIMEOUT_MS = 15_000L
    private val USER_INFO_REGEX = Regex("""UserInfo\{(\d+):(.*):([0-9a-fA-F]+)\}""")
    private val SERIAL_NO_INLINE_REGEX = Regex("""\bserialNo\s*=\s*([^\s,]+)""", RegexOption.IGNORE_CASE)
    private val SERIAL_NO_LABEL_REGEX = Regex("""\bSerialNo\s*:\s*([^\s,]+)""", RegexOption.IGNORE_CASE)
    private val REMOVING_OR_PARTIAL_MARKER_REGEX = Regex("""<(removing|partial)>""", RegexOption.IGNORE_CASE)
    private val CLONE_USER_IDS = setOf(95, 96, 999)
    private val HARD_BLOCK_MARKERS = listOf("SecurityException", "Permission Denial", "does not have permission")
    private val BLOCKED_PKG_ERROR_MARKERS = listOf("Exception", "Error:", "Failure", "is locked", "user locked")
    private val REMOVE_USER_ERROR_MARKERS = listOf(
        "Error", "Exception", "Unknown command", "Failed", "Failure", "Couldn't", "Cannot", "Permission Denial"
    )

    private fun ShellResult.combinedOutput(): String = (stdoutText + "\n" + stderrText).trim()
    private fun String.containsAny(vararg needles: String): Boolean = needles.any { contains(it) }

    @VisibleForTesting
    internal fun parseUserSerialsFromDumpsys(output: String): Map<Int, String> {
        if (output.isBlank()) return emptyMap()
        val result = linkedMapOf<Int, String>()
        var lastUserId: Int? = null
        for (line in output.lineSequence()) {
            val userMatch = USER_INFO_REGEX.find(line)
            if (userMatch != null) {
                val userId = userMatch.groupValues[1].toIntOrNull()
                if (userId != null && userId >= 0) {
                    lastUserId = userId
                    val trailing = line.substring(userMatch.range.last + 1)
                    val inlineSerial = SERIAL_NO_INLINE_REGEX.find(trailing)?.groupValues?.get(1)?.trim()
                        ?: SERIAL_NO_LABEL_REGEX.find(trailing)?.groupValues?.get(1)?.trim()
                    if (!inlineSerial.isNullOrBlank()) {
                        result[userId] = inlineSerial
                    }
                }
                continue
            }
            val currentUserId = lastUserId ?: continue
            if (currentUserId in result) continue
            val serial = SERIAL_NO_LABEL_REGEX.find(line)?.groupValues?.get(1)?.trim()
                ?: SERIAL_NO_INLINE_REGEX.find(line)?.groupValues?.get(1)?.trim()
            if (!serial.isNullOrBlank()) {
                result[currentUserId] = serial
            }
        }
        return result
    }

    private suspend fun fetchUserSerialsBestEffort(
        shellExecutor: suspend (String) -> ShellResult
    ): Map<Int, String> = try {
        val res = shellExecutor("dumpsys user")
        if (res.isSuccess) parseUserSerialsFromDumpsys(res.combinedOutput()) else emptyMap()
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Timber.tag(TAG).d(e, "Optional dumpsys user serial lookup skipped")
        emptyMap()
    }

    @VisibleForTesting
    internal fun parseRemovingOrPartialUsersFromDumpsysUser(output: String): List<Int> {
        if (output.isBlank()) return emptyList()
        val detectedIds = linkedSetOf<Int>()
        for (line in output.lineSequence()) {
            if (!line.contains("UserInfo{")) continue
            val match = USER_INFO_REGEX.find(line) ?: continue
            val trailingMetadata = line.substring(match.range.last + 1)
            if (!REMOVING_OR_PARTIAL_MARKER_REGEX.containsMatchIn(trailingMetadata)) continue
            val userId = match.groupValues[1].toIntOrNull() ?: continue
            if (userId > 0) detectedIds.add(userId)
        }
        return detectedIds.sorted()
    }

    internal suspend fun detectRemovingOrPartialUserIds(
        shellExecutor: suspend (String) -> ShellResult
    ): List<Int> = try {
        val res = shellExecutor("dumpsys user")
        if (!res.isSuccess) {
            Timber.tag(TAG).w("dumpsys user exited with non-zero status (${res.exitCode}) while checking removing/partial users")
            emptyList()
        } else {
            parseRemovingOrPartialUsersFromDumpsysUser(res.combinedOutput())
        }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Timber.tag(TAG).w(e, "Failed probing dumpsys user for removing/partial users")
        emptyList()
    }

    @VisibleForTesting
    internal fun parsePmListUsers(output: String, currentUserId: Int = 0): List<ParsedAdbUser> {
        if (output.isBlank()) return emptyList()
        val seenIds = mutableSetOf<Int>()
        val results = mutableListOf<ParsedAdbUser>()
        for (match in USER_INFO_REGEX.findAll(output)) {
            val userId = match.groupValues[1].toIntOrNull() ?: continue
            if (userId <= 0 || userId == currentUserId || !seenIds.add(userId)) continue
            results.add(ParsedAdbUser(userId, match.groupValues[2].trim(), match.groupValues[3].trim()))
        }
        return results
    }

    @VisibleForTesting
    internal fun classifyAdbUser(
        userId: Int,
        rawName: String,
        flagsHex: String,
        isSamsung: Boolean,
        localProfileType: SecondaryProfileDetector.ProfileType? = null
    ): BlockingUserCategory {
        val lower = rawName.trim().lowercase(Locale.ROOT)
        val flagsInt = flagsHex.toLongOrNull(16) ?: 0L

        return when {
            lower.containsAny("secure folder", "knox", "المجلد الآمن", "المجلد الامن") ||
                (isSamsung && userId in 150..160) -> BlockingUserCategory.SECURE_FOLDER

            localProfileType == SecondaryProfileDetector.ProfileType.CLONE_APP ||
                userId in CLONE_USER_IDS ||
                lower.containsAny("dual", "clone", "multiapp", "xspace", "parallel", "twin", "مزدوج", "مستنسخ") ->
                BlockingUserCategory.DUAL_APP_CLONE

            localProfileType == SecondaryProfileDetector.ProfileType.PRIVATE_SPACE ||
                lower.containsAny("private", "second space", "الخاصة", "الواجهة الثانية") ->
                BlockingUserCategory.PRIVATE_SPACE

            ((flagsInt and 0x4L) != 0L) || lower.containsAny("guest", "ضيف") -> BlockingUserCategory.GUEST_USER

            localProfileType == SecondaryProfileDetector.ProfileType.WORK_PROFILE ||
                ((flagsInt and 0x20L) != 0L) ||
                lower.containsAny("work", "managed", "island", "shelter", "العمل") ->
                BlockingUserCategory.WORK_PROFILE

            else -> BlockingUserCategory.SECONDARY_USER
        }
    }

    @VisibleForTesting
    internal fun parseThirdPartyPackagesOutput(output: String): Pair<List<String>, Boolean> {
        if (HARD_BLOCK_MARKERS.any { output.contains(it, ignoreCase = true) }) {
            return emptyList<String>() to true
        }
        val packages = output.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("package:", ignoreCase = false) }
            .map { it.removePrefix("package:").trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .toList()
        if (packages.isNotEmpty()) return packages to false
        return emptyList<String>() to BLOCKED_PKG_ERROR_MARKERS.any { output.contains(it, ignoreCase = true) }
    }

    @VisibleForTesting
    internal fun hasRemoveUserError(res: ShellResult): Boolean {
        val output = res.combinedOutput()
        return !res.isSuccess || REMOVE_USER_ERROR_MARKERS.any { output.contains(it, ignoreCase = true) }
    }

    private fun resolveLocalProcessUserId(): Int? = try {
        SecondaryProfileDetector.extractUserId(Process.myUserHandle())
    } catch (_: Throwable) {
        null
    }

    private suspend fun resolveCurrentUserIdOrThrow(shellExecutor: suspend (String) -> ShellResult): Int {
        val res = shellExecutor("am get-current-user")
        val parsed = res.stdoutText.trim().toIntOrNull()
        if (!res.isSuccess || parsed == null || parsed < 0) {
            throw IllegalStateException("Failed resolving active user via ADB (exit=${res.exitCode}): ${res.combinedOutput()}")
        }
        return parsed
    }

    private suspend fun listUsersOrThrow(shellExecutor: suspend (String) -> ShellResult): String {
        val usersRes = shellExecutor("pm list users")
        val rawOutput = usersRes.combinedOutput()
        if (!usersRes.isSuccess || !rawOutput.contains("UserInfo{")) {
            throw IllegalStateException("pm list users failed (exit=${usersRes.exitCode}): $rawOutput")
        }
        return rawOutput
    }

    suspend fun inspectBlockingUsers(context: Context, client: AdbClient): List<BlockingSecondaryUser> =
        inspectBlockingUsersWithShell(context) { cmd -> client.shell(cmd) }

    @VisibleForTesting
    internal suspend fun inspectBlockingUsersWithShell(
        context: Context,
        shellExecutor: suspend (String) -> ShellResult
    ): List<BlockingSecondaryUser> {
        val appContext = context.applicationContext ?: context
        val currentUserId = resolveCurrentUserIdOrThrow(shellExecutor)
        val localProcessUserId = resolveLocalProcessUserId()
        val rawUsersOutput = listUsersOrThrow(shellExecutor)

        val parsedUsers = parsePmListUsers(rawUsersOutput, currentUserId)
            .filter { localProcessUserId == null || it.userId != localProcessUserId }
        if (parsedUsers.isEmpty()) return emptyList()

        val localProfilesById = try {
            SecondaryProfileDetector.getSecondaryProfiles(appContext).associateBy { it.userId }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed reading local secondary profiles from UserManager")
            emptyMap()
        }

        val pm: PackageManager? = appContext.packageManager
        val isSamsung = OemProvisioningHelper.isSamsung()
        val serialsById = fetchUserSerialsBestEffort(shellExecutor)
        return parsedUsers.map { parsed ->
            inspectSingleUser(
                appContext, pm, isSamsung, parsed, localProfilesById[parsed.userId], serialsById[parsed.userId], shellExecutor
            )
        }.sortedWith(compareBy<BlockingSecondaryUser> { categorySortOrder(it.category) }.thenBy { it.userId })
    }

    private suspend fun inspectSingleUser(
        appContext: Context,
        pm: PackageManager?,
        isSamsung: Boolean,
        parsed: ParsedAdbUser,
        localProfile: SecondaryProfileDetector.UnaffiliatedProfileInfo?,
        serialNo: String?,
        shellExecutor: suspend (String) -> ShellResult
    ): BlockingSecondaryUser {
        val category = classifyAdbUser(parsed.userId, parsed.rawName, parsed.flagsHex, isSamsung, localProfile?.profileType)
        var pkgShellFailed = false
        val pkgRes = try {
            shellExecutor("pm list packages -3 --user ${parsed.userId}")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            pkgShellFailed = true
            Timber.tag(TAG).w(e, "Failed listing packages for user ${parsed.userId}")
            null
        }

        val (rawPackages, initialBlocked) = parseThirdPartyPackagesOutput(pkgRes?.combinedOutput().orEmpty())
        val adbPackages = rawPackages.filter { it != appContext.packageName }
        val resolvedLabels = adbPackages.map { resolveAppLabel(pm, it) }
        val localPackages = (localProfile?.clonedPackageNames ?: emptyList()).filter { it != appContext.packageName }
        val mergedPackages = (adbPackages + localPackages).distinct()
        val mergedAppNames = (resolvedLabels + localProfile?.clonedAppNames.orEmpty())
            .map { it.trim() }.filter { it.isNotBlank() }.distinct()

        val isAppsInspectionBlocked = pkgShellFailed ||
            (pkgRes != null && !pkgRes.isSuccess) ||
            initialBlocked ||
            (category == BlockingUserCategory.SECURE_FOLDER && mergedAppNames.isEmpty())

        return BlockingSecondaryUser(
            parsed.userId, parsed.rawName, parsed.flagsHex, category,
            mergedAppNames, mergedPackages, isAppsInspectionBlocked,
            serialNo = serialNo
        )
    }

    suspend fun removeApprovedUsers(
        context: Context,
        client: AdbClient,
        approvedUserIds: Set<Int>,
        expectedSnapshots: Map<Int, UserRemovalTargetSnapshot> = emptyMap(),
        pollTimeoutMs: Long = TOTAL_REMOVAL_POLL_TIMEOUT_MS
    ): SecondaryUserRemovalOutcome = removeApprovedUsersWithShell(
        context = context,
        approvedUserIds = approvedUserIds,
        expectedSnapshots = expectedSnapshots,
        pollTimeoutMs = pollTimeoutMs
    ) { cmd -> client.shell(cmd) }

    @VisibleForTesting
    internal suspend fun removeApprovedUsersWithShell(
        context: Context,
        approvedUserIds: Set<Int>,
        expectedSnapshots: Map<Int, UserRemovalTargetSnapshot> = emptyMap(),
        pollTimeoutMs: Long = TOTAL_REMOVAL_POLL_TIMEOUT_MS,
        clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
        pollIntervalMs: Long = REMOVAL_POLL_INTERVAL_MS,
        shellExecutor: suspend (String) -> ShellResult
    ): SecondaryUserRemovalOutcome {
        val appContext = context.applicationContext ?: context
        val currentUserId = resolveCurrentUserIdOrThrow(shellExecutor)
        val localProcessUserId = resolveLocalProcessUserId()

        val safeApproved = approvedUserIds.filter {
            it > 0 && it != currentUserId && (localProcessUserId == null || it != localProcessUserId)
        }.toSet()
        if (safeApproved.isEmpty()) {
            val remaining = try {
                inspectBlockingUsersWithShell(appContext, shellExecutor)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Failed inspecting remaining users after empty approval filter")
                emptyList()
            }
            val statuses = approvedUserIds.associateWith { UserRemovalItemStatus.FAILED }
            return SecondaryUserRemovalOutcome(
                removedIds = emptyList(),
                failedIds = approvedUserIds.toList(),
                remainingUsers = remaining,
                failureMessages = approvedUserIds.associateWith { "Refused invalid or active userId=$it" },
                itemStatuses = statuses
            )
        }

        val initialUsersOutput = listUsersOrThrow(shellExecutor)
        val initialParsed = parsePmListUsers(initialUsersOutput, currentUserId)
        val orderedTargets = initialParsed.map { it.userId }.filter { it in safeApproved }
        if (orderedTargets.isEmpty()) {
            var inspectionFailed = false
            val remaining = try {
                inspectBlockingUsersWithShell(appContext, shellExecutor)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Failed inspecting remaining users when approved targets were already absent")
                inspectionFailed = true
                emptyList()
            }
            return SecondaryUserRemovalOutcome(
                removedIds = emptyList(),
                failedIds = emptyList(),
                remainingUsers = remaining,
                failureMessages = emptyMap(),
                itemStatuses = emptyMap(),
                remainingInspectionFailed = inspectionFailed
            )
        }

        val hasSerialSnapshots = expectedSnapshots.values.any { !it.serialNo.isNullOrBlank() }
        val pollDeadlineMs = clockMs() + pollTimeoutMs.coerceAtLeast(0L)
        val removedIds = mutableListOf<Int>()
        val failedIds = mutableListOf<Int>()
        val failureMessages = linkedMapOf<Int, String>()
        val itemStatuses = linkedMapOf<Int, UserRemovalItemStatus>()

        for ((index, targetId) in orderedTargets.withIndex()) {
            // Re-list pm list users immediately before each pm remove-user and verify identity snapshot (D04).
            val liveUsers = try {
                val usersOutput = if (index == 0) initialUsersOutput else listUsersOrThrow(shellExecutor)
                parsePmListUsers(usersOutput, currentUserId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                failureMessages[targetId] = "Could not re-verify user $targetId before removal: ${e.message ?: e.javaClass.simpleName}"
                failedIds.add(targetId)
                itemStatuses[targetId] = UserRemovalItemStatus.FAILED
                orderedTargets.drop(index + 1).forEach { itemStatuses[it] = UserRemovalItemStatus.NOT_STARTED }
                break
            }

            if (targetId == currentUserId || (localProcessUserId != null && targetId == localProcessUserId)) {
                failureMessages[targetId] = "Refused active or process userId=$targetId"
                failedIds.add(targetId)
                itemStatuses[targetId] = UserRemovalItemStatus.FAILED
                orderedTargets.drop(index + 1).forEach { itemStatuses[it] = UserRemovalItemStatus.NOT_STARTED }
                break
            }

            val liveUser = liveUsers.firstOrNull { it.userId == targetId }
            if (liveUser == null) {
                failureMessages[targetId] = "User $targetId disappeared before removal"
                failedIds.add(targetId)
                itemStatuses[targetId] = UserRemovalItemStatus.FAILED
                orderedTargets.drop(index + 1).forEach { itemStatuses[it] = UserRemovalItemStatus.NOT_STARTED }
                break
            }

            val snapshot = expectedSnapshots[targetId]
            if (snapshot != null) {
                val liveSerials = if (hasSerialSnapshots && !snapshot.serialNo.isNullOrBlank()) {
                    fetchUserSerialsBestEffort(shellExecutor)
                } else {
                    emptyMap()
                }
                val liveSerial = liveSerials[targetId]
                val nameMatches = liveUser.rawName == snapshot.rawName
                val flagsMatch = liveUser.flagsHex.equals(snapshot.flagsHex, ignoreCase = true)
                val serialMatches = snapshot.serialNo.isNullOrBlank() || liveSerial.isNullOrBlank() || liveSerial == snapshot.serialNo
                if (!nameMatches || !flagsMatch || !serialMatches) {
                    failureMessages[targetId] = "User $targetId identity changed before removal"
                    failedIds.add(targetId)
                    itemStatuses[targetId] = UserRemovalItemStatus.FAILED
                    orderedTargets.drop(index + 1).forEach { itemStatuses[it] = UserRemovalItemStatus.NOT_STARTED }
                    break
                }
            }

            try {
                val stopRes = shellExecutor("am stop-user -f $targetId")
                val stopOut = stopRes.combinedOutput()
                if (!stopRes.isSuccess) {
                    Timber.tag(TAG).w("am stop-user -f $targetId returned exit=${stopRes.exitCode}: ${stopOut.take(150)}")
                }
                BlackBoxRecorder.recordPairing(
                    appContext, "ADB_STOP_SECONDARY_USER", isSuccess = stopRes.isSuccess,
                    details = "userId=$targetId, exit=${stopRes.exitCode}, output=${stopOut.take(150)}"
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "am stop-user -f $targetId threw (non-fatal)")
            }

            val removeRes = try {
                shellExecutor("pm remove-user $targetId")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val msg = "Removal command for user $targetId interrupted: ${e.message ?: e.javaClass.simpleName}"
                failureMessages[targetId] = msg
                failedIds.add(targetId)
                itemStatuses[targetId] = UserRemovalItemStatus.INDETERMINATE
                orderedTargets.drop(index + 1).forEach { itemStatuses[it] = UserRemovalItemStatus.NOT_STARTED }
                BlackBoxRecorder.recordPairing(appContext, "ADB_REMOVE_SECONDARY_USER", isSuccess = false, details = "userId=$targetId, status=INDETERMINATE")
                break
            }

            val output = removeRes.combinedOutput()
            val hasError = hasRemoveUserError(removeRes)
            BlackBoxRecorder.recordPairing(
                appContext, "ADB_REMOVE_SECONDARY_USER", isSuccess = !hasError,
                details = "userId=$targetId, exit=${removeRes.exitCode}, output=${output.take(150)}"
            )
            if (hasError) {
                failureMessages[targetId] = output.ifBlank { "pm remove-user failed (exit=${removeRes.exitCode})" }
                failedIds.add(targetId)
                itemStatuses[targetId] = UserRemovalItemStatus.FAILED
                orderedTargets.drop(index + 1).forEach { itemStatuses[it] = UserRemovalItemStatus.NOT_STARTED }
                break
            }

            val confirmedRemoved = pollUntilSingleUserRemoved(
                targetId = targetId,
                currentUserId = currentUserId,
                deadlineMs = pollDeadlineMs,
                clockMs = clockMs,
                pollIntervalMs = pollIntervalMs,
                shellExecutor = shellExecutor
            )
            if (confirmedRemoved) {
                removedIds.add(targetId)
                itemStatuses[targetId] = UserRemovalItemStatus.REMOVED
            } else {
                failureMessages[targetId] = "Removal status for user $targetId could not be confirmed within the shared timeout"
                failedIds.add(targetId)
                itemStatuses[targetId] = UserRemovalItemStatus.INDETERMINATE
                orderedTargets.drop(index + 1).forEach { itemStatuses[it] = UserRemovalItemStatus.NOT_STARTED }
                break
            }
        }

        var remainingInspectionFailed = false
        val remainingUsers = try {
            inspectBlockingUsersWithShell(appContext, shellExecutor)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed inspecting remaining users after removal")
            remainingInspectionFailed = true
            emptyList()
        }
        return SecondaryUserRemovalOutcome(
            removedIds = removedIds,
            failedIds = failedIds,
            remainingUsers = remainingUsers,
            failureMessages = failureMessages,
            itemStatuses = itemStatuses,
            remainingInspectionFailed = remainingInspectionFailed
        )
    }

    private suspend fun pollUntilSingleUserRemoved(
        targetId: Int,
        currentUserId: Int,
        deadlineMs: Long,
        clockMs: () -> Long,
        pollIntervalMs: Long,
        shellExecutor: suspend (String) -> ShellResult
    ): Boolean {
        while (true) {
            val pollRes = try {
                shellExecutor("pm list users")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Polling pm list users failed while verifying removal of user $targetId")
                null
            }
            val pollOutput = pollRes?.combinedOutput().orEmpty()
            if (pollRes != null && pollRes.isSuccess && pollOutput.contains("UserInfo{")) {
                val currentLiveIds = parsePmListUsers(pollOutput, currentUserId).map { it.userId }.toSet()
                if (targetId !in currentLiveIds) return true
            }
            val remainingMs = deadlineMs - clockMs()
            if (remainingMs <= 0L) return false
            val sleepMs = minOf(pollIntervalMs, remainingMs)
            if (sleepMs > 0L) delay(sleepMs)
        }
    }

    fun resolveSettingsIntentForUsers(context: Context, users: List<BlockingSecondaryUser>): Intent =
        BlockingUserSettingsResolver.resolve(context, users)

    private fun resolveAppLabel(pm: PackageManager?, pkg: String): String {
        if (pm == null) return pkg
        val appInfo = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
            ?: runCatching {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
            }.getOrNull()
        val label = appInfo?.let { runCatching { pm.getApplicationLabel(it).toString().trim() }.getOrNull() }
        return if (!label.isNullOrBlank()) label else pkg
    }

    private fun categorySortOrder(category: BlockingUserCategory): Int = when (category) {
        BlockingUserCategory.SECURE_FOLDER -> 0
        BlockingUserCategory.DUAL_APP_CLONE -> 1
        BlockingUserCategory.WORK_PROFILE -> 2
        BlockingUserCategory.PRIVATE_SPACE -> 3
        BlockingUserCategory.GUEST_USER -> 4
        BlockingUserCategory.SECONDARY_USER -> 5
    }
}
