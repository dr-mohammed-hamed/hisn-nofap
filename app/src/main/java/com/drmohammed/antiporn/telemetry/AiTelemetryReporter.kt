package com.drmohammed.antiporn.telemetry

import android.content.Context
import android.content.Intent
import android.util.Log
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.core.network.AppNetworkHealthMonitor
import com.drmohammed.antiporn.core.network.dns.BinaryDomainFilter
import com.drmohammed.antiporn.core.engine.SecondaryProfileDetector
import com.drmohammed.antiporn.core.model.ShieldStatus
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.curfew.CurfewBlackholeVpnService
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.data.local.db.HisnRoomDatabase
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * AI-Targeted Telemetry & Diagnostic Report Generator.
 * Compiles a structured, sanitized Markdown diagnostic report for offline/external analysis.
 */
object AiTelemetryReporter {

    private const val TAG = "AntiPorn_AiReporter"

    internal data class VpnStatusDisplay(
        val scheduledBlackholePolicyLabel: String,
        val liveTunnelStateLabel: String
    )

    internal fun formatReportTimestamp(timestampMs: Long): String {
        return try {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss (z)", Locale.US).format(Date(timestampMs))
        } catch (e: Exception) {
            Log.w(TAG, "Error formatting report timestamp", e)
            timestampMs.toString()
        }
    }

    internal fun formatLastHealthyVerification(timestampMs: Long): String {
        return if (timestampMs <= 0L) {
            "Not recorded yet"
        } else {
            formatReportTimestamp(timestampMs)
        }
    }

    internal fun formatVpnStatusDisplay(
        isVpnBlackholePolicyEnabled: Boolean,
        liveVpnStateSummary: String
    ): VpnStatusDisplay {
        val scheduledLabel = if (isVpnBlackholePolicyEnabled) {
            "[ENABLED] (Scheduled during Curfew)"
        } else {
            "[DISABLED]"
        }
        val liveLabel = if (liveVpnStateSummary.startsWith("ACTIVE")) {
            "[ON] $liveVpnStateSummary"
        } else {
            "[OFF] $liveVpnStateSummary"
        }
        return VpnStatusDisplay(
            scheduledBlackholePolicyLabel = scheduledLabel,
            liveTunnelStateLabel = liveLabel
        )
    }

    internal fun sanitizeMarkdownCell(raw: String?): String {
        if (raw.isNullOrBlank()) return "-"
        return raw.trim()
            .replace("|", "/")
            .replace("`", "'")
            .replace("\r\n", " ")
            .replace("\r", " ")
            .replace("\n", " ")
    }

    internal fun sanitizeCodeBlock(raw: String): String {
        return raw.trim().replace("```", "` ` `")
    }

    private val SENSITIVE_ID_REGEX = Regex(
        """\b(uid|wardUid|targetUid|partnerUid|guardianUid|from|to|targets|code)\s*=\s*([^\s;|)]+)""",
        RegexOption.IGNORE_CASE
    )
    private val FIRESTORE_PATH_REGEX = Regex(
        """/(policies|users|pairings|uid_mappings)/([^\s,;|)'"\[\]/]+)"""
    )

    internal fun maskIdentifier(raw: String?): String {
        val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return "None"
        return if (clean.length <= 6) {
            "***"
        } else {
            "${clean.take(3)}***${clean.takeLast(3)}"
        }
    }

    internal fun redactSensitiveIdentifiers(raw: String): String {
        val afterKeyValues = SENSITIVE_ID_REGEX.replace(raw) { match ->
            val key = match.groupValues[1]
            val rawVal = match.groupValues[2]
            val trailingComma = if (rawVal.endsWith(",")) "," else ""
            val value = rawVal.trimEnd(',')
            val masked = if (key.equals("targets", ignoreCase = true) && value.all { it.isDigit() }) {
                value
            } else if (key.equals("targets", ignoreCase = true) && value.contains(",")) {
                value.split(",").joinToString(",") { elem ->
                    val clean = elem.trim()
                    if (clean.isEmpty() || clean == "None" || clean.contains("***")) clean else maskIdentifier(clean)
                }
            } else if (key.equals("code", ignoreCase = true) && value.toIntOrNull() != null && value.length < 4) {
                value
            } else {
                if (value == "None" || value.contains("***") || value.startsWith("[REDACTED")) value else maskIdentifier(value)
            }
            "$key=$masked$trailingComma"
        }
        val afterPaths = FIRESTORE_PATH_REGEX.replace(afterKeyValues) { match ->
            val collection = match.groupValues[1]
            val value = match.groupValues[2]
            val masked = if (value == "None" || value.contains("***")) value else maskIdentifier(value)
            "/$collection/$masked"
        }
        return TelemetryRedactor.redactEmails(afterPaths)
    }

    internal fun formatEventDetails(event: DiagnosticEventDto): String {
        val err = event.errorDetails?.trim()?.takeIf { it.isNotEmpty() }
        val meta = event.contextMetadata?.trim()?.takeIf { it.isNotEmpty() }
        val combined = when {
            err != null && meta != null -> "$err ($meta)"
            err != null -> err
            meta != null -> meta
            else -> "-"
        }
        val redacted = if (event.tag == BlackBoxRecorder.TAG_PAIRING) {
            redactSensitiveIdentifiers(ActivationAttemptSummary.sanitizeActivationDetail(combined))
        } else {
            redactSensitiveIdentifiers(combined)
        }
        return sanitizeMarkdownCell(redacted)
    }

    /**
     * Generates a complete, structured Markdown diagnostic report.
     */
    fun generateMarkdownReport(context: Context): String {
        val appContext = context.applicationContext ?: context
        val now = TrustedTimeProvider.currentTimeMillis(appContext)
        val formattedDate = formatReportTimestamp(now)

        val env = TelemetryEnvironmentMapper.collect(appContext)

        val currentPolicy = try {
            PolicyRepository.getInstance(appContext).getCurrentPolicy()
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading current policy for telemetry report", e)
            null
        }

        val cachedUid = try {
            AccountabilityRepository.getInstance(appContext).getCachedUid()
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading cached UID for telemetry report", e)
            "READ_ERROR"
        }

        val isEffectiveBlock = try {
            CurfewEnforcer.isEffectiveBlockActive(appContext)
        } catch (e: Exception) {
            Log.w(TAG, "Failed checking isEffectiveBlockActive for telemetry report", e)
            false
        }

        val isVpnBlackholePolicy = try {
            CurfewConfig.isVpnBlackholeEnabled(appContext)
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading VPN blackhole policy flag for telemetry report", e)
            currentPolicy?.isVpnBlackholeEnabled ?: false
        }

        val liveVpnState = try {
            CurfewBlackholeVpnService.getLiveStateSummary()
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading live VPN summary for telemetry report", e)
            "READ_ERROR"
        }

        val vpnStatus = formatVpnStatusDisplay(
            isVpnBlackholePolicyEnabled = isVpnBlackholePolicy,
            liveVpnStateSummary = liveVpnState
        )

        // Evaluate live shield status BEFORE reading healthy check timestamp so this report reflects the fresh check
        var shieldsReadError = false
        val liveShields = try {
            ProtectionEngine.evaluateSystemStatus(appContext)
        } catch (e: Exception) {
            Log.e(TAG, "Failed evaluating live shields for telemetry report", e)
            shieldsReadError = true
            emptyMap()
        }

        val lastHealthyShieldCheckMs = try {
            BlackBoxRecorder.getLastHealthyShieldCheckTimestamp(appContext)
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading last healthy shield check timestamp", e)
            0L
        }

        val latestCrash = getLatestCrashDump(appContext)

        BlackBoxRecorder.awaitPendingWritesBlocking()
        val diagDao = HisnRoomDatabase.getInstance(appContext).diagnosticEventDao()
        var cloudReadError = false
        val cloudEvents = try {
            (diagDao.getDiagnosticEventsBlocking(30, BlackBoxRecorder.TAG_CLOUD_SYNC) +
                diagDao.getDiagnosticEventsBlocking(15, BlackBoxRecorder.TAG_IDENTITY) +
                diagDao.getDiagnosticEventsBlocking(20, BlackBoxRecorder.TAG_PAIRING)).map { it.toDto() }
        } catch (e: Exception) {
            Log.e(TAG, "Failed reading cloud telemetry events", e)
            cloudReadError = true
            emptyList()
        }.sortedByDescending { it.timestamp }
        val (activationPairingEvents, activationReadError) = queryEventsSafely("activation_pairing") {
            diagDao.getDiagnosticEventsBlocking(80, BlackBoxRecorder.TAG_PAIRING).map { it.toDto() }
        }

        val (curfewEvents, curfewReadError) = queryEventsSafely("curfew") {
            diagDao.getDiagnosticEventsBlocking(40, BlackBoxRecorder.TAG_CURFEW).map { it.toDto() }
        }
        val (dpmEvents, dpmReadError) = queryEventsSafely("dpm") {
            diagDao.getDiagnosticEventsBlocking(35, BlackBoxRecorder.TAG_DPM).map { it.toDto() }
        }
        val (shieldEvents, shieldEventsReadError) = queryEventsSafely("shield") {
            diagDao.getDiagnosticEventsBlocking(40, BlackBoxRecorder.TAG_SHIELD).map { it.toDto() }
        }
        var waqfaReadError = false
        val waqfaEvents = try {
            (diagDao.getDiagnosticEventsBlocking(30, BlackBoxRecorder.TAG_WAQFA) +
                diagDao.getDiagnosticEventsBlocking(15, BlackBoxRecorder.TAG_A11Y)).map { it.toDto() }
        } catch (e: Exception) {
            Log.e(TAG, "Failed reading waqfa/accessibility telemetry events", e)
            waqfaReadError = true
            emptyList()
        }.sortedByDescending { it.timestamp }
        val (networkEvents, networkReadError) = queryEventsSafely("network") {
            diagDao.getDiagnosticEventsBlocking(45, BlackBoxRecorder.TAG_NETWORK).map { it.toDto() }
        }
        val (timeEvents, timeReadError) = queryEventsSafely("time") {
            diagDao.getDiagnosticEventsBlocking(20, BlackBoxRecorder.TAG_TIME).map { it.toDto() }
        }
        val (otaEvents, otaReadError) = queryEventsSafely("ota") {
            (diagDao.getDiagnosticEventsBlocking(25, BlackBoxRecorder.TAG_OTA) +
                diagDao.getDiagnosticEventsBlocking(15, BlackBoxRecorder.TAG_OTA_WORKER_LEGACY))
                .map { it.toDto() }
                .sortedByDescending { it.timestamp }
        }
        val (crashEvents, crashReadError) = queryEventsSafely("crash") {
            diagDao.getDiagnosticEventsBlocking(5, BlackBoxRecorder.TAG_CRASH).map { it.toDto() }
        }
        val (bankingEvents, _) = queryEventsSafely("banking") {
            diagDao.getDiagnosticEventsBlocking(15, BlackBoxRecorder.TAG_BANKING).map { it.toDto() }
        }
        val (perfEvents, perfReadError) = queryEventsSafely("perf") {
            diagDao.getDiagnosticEventsBlocking(25, BlackBoxRecorder.TAG_PERF).map { it.toDto() }
        }
        val (visionAiEvents, visionAiReadError) = queryEventsSafely("vision_ai") {
            diagDao.getDiagnosticEventsBlocking(20, BlackBoxRecorder.TAG_VISION_AI).map { it.toDto() }
        }

        val totalEventsCount = try {
            diagDao.getEventsCountBlocking()
        } catch (e: Exception) {
            Log.w(TAG, "Error querying diagnostic events count", e)
            -1L
        }

        val sb = StringBuilder()

        // 1. Report Header
        sb.appendLine("# [SHIELD] AntiPorn Guard - Black Box Diagnostic Report")
        sb.appendLine("> Generated on: `${sanitizeMarkdownCell(formattedDate)}` | App Version: `${sanitizeMarkdownCell(env.appVersionName)} (${env.appVersionCode})`")
        sb.appendLine()
        sb.append(TelemetryReportContextFormatter.formatArchitectureContextBlock())

        // 2. Active Protection & Policy State
        sb.appendLine("## 1. Active Protection & Policy State (حالة السياسة والحظر)")
        if (currentPolicy != null) {
            sb.appendLine("| Protection Property | Current Value |")
            sb.appendLine("| :--- | :--- |")
            sb.appendLine("| **Current Policy Version** | `v${currentPolicy.version}` |")
            sb.appendLine("| **Effective Block Active Now** | `${if (isEffectiveBlock) "[ACTIVE] LOCKED / ACTIVE" else "[OK] NORMAL / DAYTIME"}` |")
            sb.appendLine("| **Curfew Feature Master Switch** | `${if (currentPolicy.isCurfewEnabled) "[OK] ENABLED" else "[OFF] DISABLED"}` |")
            sb.appendLine("| **Curfew Schedule (Weekday)** | `${String.format(Locale.US, "%02d:%02d", currentPolicy.curfewStartHour, currentPolicy.curfewStartMinute)} -> ${String.format(Locale.US, "%02d:%02d", currentPolicy.curfewEndHour, currentPolicy.curfewEndMinute)}` |")
            sb.appendLine("| **Curfew Schedule (Weekend)** | `${if (currentPolicy.isWeekendCurfewEnabled) "[OK] ACTIVE" else "[OFF] OFF"} (${String.format(Locale.US, "%02d:%02d", currentPolicy.weekendCurfewStartHour, currentPolicy.weekendCurfewStartMinute)} -> ${String.format(Locale.US, "%02d:%02d", currentPolicy.weekendCurfewEndHour, currentPolicy.weekendCurfewEndMinute)})` |")
            sb.appendLine("| **Policy Timezone** | `${sanitizeMarkdownCell(currentPolicy.timeZoneId)}` |")
            sb.appendLine("| **Supervised by Guardian** | `${if (currentPolicy.isSupervised) "[YES]" else "[NO] (Standalone)"}` |")
            sb.appendLine("| **Guardian Identity** | `${sanitizeMarkdownCell(maskIdentifier(currentPolicy.guardianName))} (${sanitizeMarkdownCell(maskIdentifier(currentPolicy.guardianUid))})` |")
            sb.appendLine("| **Self-Control Allowed** | `${if (currentPolicy.isSelfControlAllowed) "[YES]" else "[LOCKED] LOCKED BY GUARDIAN"}` |")
            val freezeCfg = currentPolicy.effectiveNewInstallFreezeConfig()
            val freezeSummary = if (freezeCfg.mode == com.drmohammed.antiporn.core.model.NewInstallFreezeMode.CUSTOM) {
                "CUSTOM (cats=${freezeCfg.frozenCategories.sorted()}, unmanagedBrowsers=${freezeCfg.freezeUnmanagedBrowsers}, vpnApps=${freezeCfg.freezeVpnApps}, customApps=${freezeCfg.customPackages.size})"
            } else {
                freezeCfg.mode.name
            }
            sb.appendLine("| **Auto-Freeze New Installs (Zero-Trust)** | `$freezeSummary` |")
            sb.appendLine("| **Self-Control: New Apps Allowed** | `${currentPolicy.selfControlNewAppsAllowed}` |")
            sb.appendLine("| **Self-Control: Apps Manager Allowed** | `${currentPolicy.selfControlAppsAllowed}` |")
            sb.appendLine("| **Self-Control: Curfew Allowed** | `${currentPolicy.selfControlCurfewAllowed}` |")
            sb.appendLine("| **Self-Control: Web Allowed** | `${currentPolicy.selfControlWebAllowed}` |")
            sb.appendLine("| **Self-Control: Other Settings Allowed** | `${currentPolicy.selfControlOtherSettingsAllowed}` |")
            sb.appendLine("| **Self-Control: Fortresses Allowed** | `${currentPolicy.selfControlFortressesAllowed}` |")
            sb.appendLine("| **Emergency Breakout State** | `status=${sanitizeMarkdownCell(currentPolicy.breakoutStatus ?: "NONE")}, unlockAt=${currentPolicy.breakoutUnlockAt ?: 0L}` |")
            sb.appendLine("| **Device Owner Deactivation State** | `status=${sanitizeMarkdownCell(currentPolicy.deactivationStatus ?: "NONE")}, unlockAt=${currentPolicy.deactivationUnlockAt ?: 0L}` |")
            sb.appendLine("| **Remote Teardown Requested At** | `${currentPolicy.remoteTeardownRequestedAt ?: 0L}` |")
            val (approvalsSummary, baselineFlagsSummary) = try {
                val approvals = com.drmohammed.antiporn.data.repository.ApprovalRepository
                    .getInstance(appContext)
                    .getLocalPendingApprovals()
                val pendingCount = approvals.count { it.isPending }
                val approvedCount = approvals.count { it.isApproved }
                val rejectedCount = approvals.count { it.isRejected }
                val prefs = appContext.getSharedPreferences(
                    com.drmohammed.antiporn.data.repository.ApprovalRepository.PREFS_NAME,
                    Context.MODE_PRIVATE
                )
                val baselineSeeded = prefs.getBoolean(
                    com.drmohammed.antiporn.data.repository.ApprovalRepository.KEY_BASELINE_SEEDED,
                    false
                )
                val highRiskNormV1 = prefs.getBoolean(
                    com.drmohammed.antiporn.data.repository.ApprovalRepository.KEY_HIGH_RISK_NORMALIZATION_V1,
                    false
                )
                val doEnabledAt = prefs.getLong(
                    com.drmohammed.antiporn.data.repository.ApprovalRepository.KEY_DEVICE_OWNER_ENABLED_AT,
                    0L
                )
                "PENDING=$pendingCount, APPROVED=$approvedCount, REJECTED=$rejectedCount" to
                    "baselineSeeded=$baselineSeeded, highRiskNormV1=$highRiskNormV1, doEnabledAt=$doEnabledAt"
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e(TAG, "Failed reading Zero-Trust approvals summary for telemetry", e)
                "ERROR (${e.message ?: "unknown"})" to "ERROR"
            }
            sb.appendLine("| **Zero-Trust Approvals Summary** | `$approvalsSummary` |")
            sb.appendLine("| **Zero-Trust Baseline Flags** | `$baselineFlagsSummary` |")
            val isLocalVpnExpectedActive = runCatching {
                CurfewBlackholeVpnService.evaluateRequiredMode(appContext) != CurfewBlackholeVpnService.VpnMode.IDLE
            }.onFailure {
                Timber.tag(TAG).w(it, "Failed evaluating required VPN mode for telemetry report")
            }.getOrDefault(false)
            val annotatedVpnLiveState = TelemetryReportContextFormatter.formatLiveVpnStateCell(
                rawLiveTunnelStateLabel = vpnStatus.liveTunnelStateLabel,
                isLocalVpnExpectedActive = isLocalVpnExpectedActive
            )
            sb.appendLine("| **VPN Blackhole Policy (Curfew)** | `${sanitizeMarkdownCell(vpnStatus.scheduledBlackholePolicyLabel)}` |")
            sb.appendLine("| **Live VPN Service / Tunnel State** | `${sanitizeMarkdownCell(annotatedVpnLiveState)}` |")
            sb.appendLine("| **Full System Filtering** | `${if (currentPolicy.isFullSystemFilteringEnabled) "[YES]" else "[NO]"}` |")
            sb.appendLine("| **Ad Blocking Active** | `${if (currentPolicy.isAdBlockingEnabled) "[YES]" else "[NO]"}` |")
            sb.appendLine("| **Local DNS VPN Fallback Enabled** | `${if (currentPolicy.isLocalVpnFallbackEnabled) "[YES]" else "[NO]"}` |")
            sb.appendLine("| **Background Keep-Alive (Persistent FGS)** | `${if (currentPolicy.isBackgroundKeepAliveEnabled) "[YES]" else "[NO]"}` |")
            sb.appendLine("| **Recents Lock Guard (Anti-Unlock A11y)** | `${if (currentPolicy.isRecentsLockGuardEnabled) "[YES]" else "[NO]"}` |")
            val resilienceGuard = com.drmohammed.antiporn.curfew.VpnProcessResilienceGuard.evaluate(appContext)
            val adBlockRuntimeMode = when {
                !currentPolicy.isAdBlockingEnabled -> "OFF"
                com.drmohammed.antiporn.core.network.DnsFilteringValidator.isNativeAdBlockingPreset(
                    com.drmohammed.antiporn.shields.DnsShield.getEffectiveDnsHost(appContext)
                ) -> "NATIVE_UPSTREAM_DOT"
                else -> "LOCAL_VPN_FILTER"
            }
            sb.appendLine("| **Ad Blocking Runtime Engine** | `$adBlockRuntimeMode` |")
            sb.appendLine("| **VPN Process Resilience Guard** | `reason=${resilienceGuard.reason.name}, forcedFgs=${resilienceGuard.requiresForcedFgs}` |")
            sb.appendLine("| **Hotspot & Tethering Blocked (DO)** | `${if (currentPolicy.isTetheringBlocked) "[YES]" else "[NO]"}` |")
            sb.appendLine("| **Browser Filter Mode** | `${currentPolicy.browserFilterMode}` |")
            val ws = currentPolicy.wordShieldConfig
            val ps = currentPolicy.pageShieldConfig
            val hb = currentPolicy.hiddenBrowserShieldConfig
            val wq = currentPolicy.waqfaConfig
            val at = currentPolicy.appTimerConfig
            sb.appendLine("| **WordShield** | `enabled=${ws.isEnabled}, scope=${ws.scopeMode.name}, words=${ws.blockedWords.size}, reaction=${ws.reaction.name}` |")
            sb.appendLine("| **PageShield** | `enabled=${ps.isEnabled}, apps=${ps.appPolicies.size}` |")
            sb.appendLine("| **HiddenBrowserShield** | `enabled=${hb.isEnabled}, rules=${hb.appRules.size}` |")
            sb.appendLine("| **Waqfa** | `enabled=${wq.isEnabled}, instantA11y=${wq.useInstantAccessibilityMode}, targets=${wq.targetPackages.size}` |")
            sb.appendLine("| **AppTimer** | `enabled=${at.isEnabled}, dailyLimits=${at.dailyLimitsMinutes.size}, sessionLimits=${at.maxSessionMinutes.size}, groups=${at.appGroups.size}` |")
            sb.appendLine("| **Force Google SafeSearch (Policy)** | `${if (currentPolicy.isForceGoogleSearchEnabled) "[YES]" else "[NO]"}` |")
            sb.appendLine("| **YouTube Restricted Mode (Policy)** | `${if (currentPolicy.isYouTubeRestrictedModeEnabled) "[YES]" else "[NO]"}` |")
            val browserRestrictionsSummary = if (ProtectionEngine.isDeviceOwner(appContext)) {
                try {
                    val pm = appContext.packageManager
                    val targetBrowser = com.drmohammed.antiporn.shields.BrowserShield.TARGET_BROWSER_PACKAGES
                        .firstOrNull { pkg ->
                            try {
                                pm.getPackageInfo(pkg, 0)
                                true
                            } catch (_: Exception) {
                                false
                            }
                        } ?: "com.android.chrome"
                    when (val result = SafeDpmGateway.getApplicationRestrictionsBlocking(appContext, targetBrowser)) {
                        is DpmExecutionResult.Success -> {
                            val summary = com.drmohammed.antiporn.shields.BrowserPolicyDriftChecker
                                .formatRestrictionsSummary(result.data)
                            "$targetBrowser: $summary"
                        }
                        is DpmExecutionResult.Failure -> {
                            val reason = redactSensitiveIdentifiers(result.message ?: result.errorType.name)
                            "$targetBrowser: DPM_UNAVAILABLE ($reason)"
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed reading browser managed restrictions for telemetry")
                    val reason = redactSensitiveIdentifiers(e.message ?: "unknown")
                    "ERROR ($reason)"
                }
            } else {
                "N/A (not Device Owner)"
            }
            sb.appendLine("| **Browser Managed Restrictions Live** | `${sanitizeMarkdownCell(browserRestrictionsSummary)}` |")
            sb.appendLine("| **Active DNS Host (Policy)** | `${sanitizeMarkdownCell(TelemetryRedactor.redactDnsHost(currentPolicy.dnsHost))}` |")
            val runtimeDnsHost = com.drmohammed.antiporn.shields.DnsShield.getEffectiveDnsHost(appContext)
            val resilienceSnapshot = com.drmohammed.antiporn.core.network.dns.DnsResilienceManager.getRuntimeSnapshot()
            sb.appendLine("| **Effective Runtime DNS Host** | `${sanitizeMarkdownCell(TelemetryRedactor.redactDnsHost(runtimeDnsHost))} (ResilienceMode=${resilienceSnapshot.mode})` |")
            sb.appendLine("| **Local Binary DNS Filter Entries** | `${BinaryDomainFilter.getLoadedEntriesCount()}` |")
            sb.appendLine("| **DNS Resilience Runtime** | `mode=${resilienceSnapshot.mode}, protectedNet=${sanitizeMarkdownCell(resilienceSnapshot.protectedNetworkId ?: "none")}, transport=${sanitizeMarkdownCell(resilienceSnapshot.protectedTransport ?: "none")}, trigger=${resilienceSnapshot.triggerClass ?: "none"}, restoring=${resilienceSnapshot.isRestoringPrimary}` |")
            val activePhysicalSummary = com.drmohammed.antiporn.core.network.PhysicalNetworkResolver
                .describeActivePhysicalNetwork(appContext)
            sb.appendLine("| **Active Physical Network** | `${sanitizeMarkdownCell(activePhysicalSummary)}` |")
            val bgDataStatus = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                when (cm?.restrictBackgroundStatus) {
                    android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED ->
                        "RESTRICTED (Data Saver ON, App Blocked)"
                    android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED ->
                        "WHITELISTED"
                    android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED ->
                        "UNRESTRICTED"
                    else -> "UNKNOWN"
                }
            } else {
                "N/A (API < 24)"
            }
            sb.appendLine("| **App Background Data Status** | `${sanitizeMarkdownCell(bgDataStatus)}` |")
            val netHealthSummary = AppNetworkHealthMonitor.describeForTelemetry(appContext)
            val netHealthSnap = AppNetworkHealthMonitor.state.value
            val bootState = AppNetworkHealthMonitor.getPostUpdateBootState(appContext)
            sb.appendLine("| **App Network Health Monitor** | `${sanitizeMarkdownCell(netHealthSummary)}` |")
            sb.appendLine(
                "| **Post-Update Reboot State** | `postUpdateSameBoot=${netHealthSnap.isPostUpdateSameBoot}, lastOtaBootCount=${bootState.lastOtaBootCount}, currentBootCount=${bootState.currentBootCount}` |"
            )
            val isPendingOfflineDpmSync = CurfewConfig.isPendingDpmPrivateDnsSync(appContext)
            val pendingDpmHost = if (isPendingOfflineDpmSync) {
                CurfewConfig.getPendingDpmPrivateDnsHost(appContext)
            } else {
                null
            }
            sb.appendLine("| **Pending Offline DPM DNS Sync** | `${if (isPendingOfflineDpmSync) "[PENDING] host=${sanitizeMarkdownCell(TelemetryRedactor.redactDnsHost(pendingDpmHost ?: runtimeDnsHost))}" else "[NONE]"}` |")
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val gMode = android.provider.Settings.Global.getString(appContext.contentResolver, "private_dns_mode")
                val gHost = android.provider.Settings.Global.getString(appContext.contentResolver, "private_dns_specifier")
                sb.appendLine("| **Settings.Global Private DNS** | `mode=$gMode, specifier=${TelemetryRedactor.redactDnsHost(gHost)}` |")
            }
            sb.appendLine("| **Local Device UID** | `${sanitizeMarkdownCell(if (cachedUid == "READ_ERROR") "READ_ERROR" else maskIdentifier(cachedUid))}` |")
        } else {
            sb.appendLine("[WARN] *Unable to load current device policy from SQLite (READ_ERROR).*")
            sb.appendLine("- **VPN Blackhole Policy (Curfew):** `${sanitizeMarkdownCell(vpnStatus.scheduledBlackholePolicyLabel)}`")
            sb.appendLine("- **Live VPN Service / Tunnel State:** `${sanitizeMarkdownCell(vpnStatus.liveTunnelStateLabel)}`")
        }
        sb.appendLine()

        // 2. Environment Summary
        sb.appendLine("## 2. Device & Android Enterprise Environment")
        sb.appendLine("| Property | Value |")
        sb.appendLine("| :--- | :--- |")
        sb.appendLine("| **Device Model** | `${sanitizeMarkdownCell("${env.manufacturer} ${env.model} (${env.device})")}` |")
        sb.appendLine("| **Android OS** | `Android ${sanitizeMarkdownCell(env.androidVersion)} (API ${env.sdkInt})` |")
        sb.appendLine("| **Battery Level** | `${env.batteryPercent}%` |")
        sb.appendLine("| **Battery Optimization Exempt** | `${if (env.isIgnoringBatteryOptimizations) "[YES]" else "[NO]"}` |")
        sb.appendLine("| **RAM (Available / Total)** | `${env.availableMemoryMb} MB / ${env.totalMemoryMb} MB` |")
        sb.appendLine("| **Device Owner (DO) Active** | `${if (env.isDeviceOwner) "[YES]" else "[NO]"}` |")
        sb.appendLine("| **Device Admin (DA) Active** | `${if (env.isAdminActive) "[YES]" else "[NO]"}` |")
        val devOptionsEnabled = runCatching {
            com.drmohammed.antiporn.banking.BankingCloakManager.isDeveloperOptionsEnabled(appContext)
        }.getOrDefault(false)
        sb.appendLine("| **Developer Options / ADB Enabled** | `${if (devOptionsEnabled) "[YES]" else "[NO]"}` |")
        val isDeviceAdminBound = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            com.drmohammed.antiporn.HisnDeviceAdminService.isBound
        } else {
            false
        }
        val watchdogHost = com.drmohammed.antiporn.watchdog.ProtectionWatchdogRuntime.activeHost.name
        val watchdogRunning = com.drmohammed.antiporn.watchdog.ProtectionWatchdogRuntime.isRunning
        val userManager = appContext.getSystemService(Context.USER_SERVICE) as? android.os.UserManager
        val userProfilesList = try {
            userManager?.userProfiles ?: emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying userProfiles for telemetry report", e)
            emptyList()
        }
        val secondaryCountResult = try {
            SecondaryProfileDetector.countSecondaryUsersAndProfiles(appContext)
        } catch (e: Exception) {
            Log.w(TAG, "Failed counting secondary users/profiles for telemetry report", e)
            null
        }
        val secondaryProfiles = try {
            SecondaryProfileDetector.getSecondaryProfiles(appContext)
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying secondary profiles for telemetry report", e)
            emptyList()
        }
        val combinedProfileIds = linkedSetOf<Int>()
        try {
            for (user in userProfilesList) {
                combinedProfileIds.add(SecondaryProfileDetector.extractUserId(user))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed extracting user IDs from userProfiles for telemetry report", e)
        }
        if (secondaryProfiles.isNotEmpty() && combinedProfileIds.isEmpty()) {
            combinedProfileIds.add(0)
        }
        for (profile in secondaryProfiles) {
            combinedProfileIds.add(profile.userId)
        }
        val fallbackSecondaryCount = (userProfilesList.size - 1).coerceAtLeast(0)
        val secondaryCount = maxOf(
            secondaryCountResult?.count ?: 0,
            secondaryProfiles.size,
            fallbackSecondaryCount
        )
        val totalProfilesCount = 1 + secondaryCount
        val detectedProfileTypes = secondaryProfiles
            .map { "${it.userId}:${it.profileType.name}" }
            .distinct()
        val reliabilityNote = if (secondaryCountResult == null || !secondaryCountResult.reliable) {
            ", Unverified"
        } else {
            ""
        }
        val profilesStatusLabel = when {
            totalProfilesCount > 1 && detectedProfileTypes.isNotEmpty() ->
                "Multi-Profile / Secondary Detected: ${detectedProfileTypes.joinToString(", ")}$reliabilityNote"
            totalProfilesCount > 1 ->
                "Multi-Profile / Clone Detected$reliabilityNote"
            else ->
                "Single Profile$reliabilityNote"
        }
        val canWriteSecure = com.drmohammed.antiporn.accessibility.control.AccessibilitySelfActivator.canWriteSecureSettings(appContext)
        val isDnsBlockedUnaffiliated = com.drmohammed.antiporn.curfew.CurfewVpnDnsBridge.isPrivateDnsBlockedByUnaffiliatedUsers(appContext)
        val profilesCountDisplay = if (combinedProfileIds.isNotEmpty()) {
            "$totalProfilesCount ${combinedProfileIds.toList()}"
        } else {
            "$totalProfilesCount"
        }
        sb.appendLine("| **Active Watchdog Host** | `${watchdogHost} (Running=${watchdogRunning}, Bound=${isDeviceAdminBound})` |")
        val keepAliveFgsRunning = com.drmohammed.antiporn.DnsWatchdogService.isRunning
        val keepAliveFgsShouldRun = com.drmohammed.antiporn.watchdog.WatchdogOrchestrator.shouldRunKeepAliveWatchdogFgs(appContext)
        sb.appendLine("| **Keep-Alive Watchdog FGS** | `Running=$keepAliveFgsRunning, ShouldRun=$keepAliveFgsShouldRun` |")
        val isAccessibilityBound = com.drmohammed.antiporn.accessibility.HisnAccessibilityService.instance != null
        val isAccessibilityRequired = currentPolicy?.let {
            runCatching {
                com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator.isAccessibilityRequired(it)
            }.onFailure {
                Timber.tag(TAG).w(it, "Failed evaluating A11y policy requirement for telemetry report")
            }.getOrDefault(false)
        } ?: false
        val isAccessibilityStandbyHealthy = if (!isAccessibilityBound && isAccessibilityRequired) {
            runCatching {
                com.drmohammed.antiporn.accessibility.control.OnDemandA11yController.isStandbyHealthy(
                    appContext,
                    clearIfIneligible = false
                )
            }.onFailure {
                Timber.tag(TAG).w(it, "Failed checking A11y standby health for telemetry report")
            }.getOrDefault(false)
        } else {
            false
        }
        val liveA11yLabel = TelemetryReportContextFormatter.formatLiveAccessibilityState(
            isServiceBound = isAccessibilityBound,
            isAccessibilityRequired = isAccessibilityRequired,
            isStandbyHealthy = isAccessibilityStandbyHealthy
        )
        sb.appendLine("| **Accessibility Service Live State** | `${sanitizeMarkdownCell(liveA11yLabel)}` |")
        sb.appendLine("| **Notifications & Watchdog Channel** | `appEnabled=${env.areNotificationsEnabled}, postPerm=${env.isPostNotificationsGranted}, channel=${sanitizeMarkdownCell(env.watchdogFallbackChannelStatus)}` |")
        val vpnFgsActive = com.drmohammed.antiporn.curfew.CurfewVpnStateCoordinator.activeService?.get()?.isForegroundActive == true
        sb.appendLine("| **VPN FGS & Channel** | `isForegroundActive=$vpnFgsActive, channel=${sanitizeMarkdownCell(env.vpnProtectionChannelStatus)}` |")
        val exitSummary = env.recentProcessExitReasons.ifEmpty { listOf("NONE") }.joinToString(" ; ")
        sb.appendLine("| **Recent OS Process Exit Reasons** | `${sanitizeMarkdownCell(redactSensitiveIdentifiers(exitSummary))}` |")
        val lifecycleLine = TelemetryCrashSectionFormatter.formatInstallAndUptimeLine(
            firstInstallMs = env.firstInstallTimeMs,
            lastUpdateMs = env.lastUpdateTimeMs,
            uptimeMs = env.processUptimeMs
        )
        sb.appendLine("| **App Install & Process Uptime** | `${sanitizeMarkdownCell(lifecycleLine)}` |")
        sb.appendLine("| **User Profiles Count** | `${sanitizeMarkdownCell("$profilesCountDisplay ($profilesStatusLabel)")}` |")
        sb.appendLine("| **WRITE_SECURE_SETTINGS** | `${if (canWriteSecure) "[GRANTED]" else "[DENIED]"}` |")
        sb.appendLine("| **DNS Blocked by Unaffiliated Users** | `${if (isDnsBlockedUnaffiliated) "[YES]" else "[NO]"}` |")
        if (com.drmohammed.antiporn.provisioning.engine.OemProvisioningHelper.isSamsung() ||
            currentPolicy?.isGalaxyStoreVisible == true
        ) {
            val kspDiag = com.drmohammed.antiporn.shields.SamsungKspDiagnostics.capture(
                appContext,
                policyShowGalaxyStore = currentPolicy?.isGalaxyStoreVisible == true
            )
            sb.appendLine("| **Samsung KSP Status** | `${sanitizeMarkdownCell(kspDiag.formatKspStatusLine())}` |")
            sb.appendLine("| **Samsung Galaxy Store State** | `${sanitizeMarkdownCell(kspDiag.formatGalaxyStoreLine())}` |")
        }
        val enterpriseHealth = try {
            DeviceEnterpriseHealthDiagnostics.capture(
                context = appContext,
                isCurfewActive = isEffectiveBlock
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, "Failed capturing enterprise health diagnostics", e)
            null
        }
        if (enterpriseHealth != null) {
            sb.appendLine("| **Provisioning State** | `${sanitizeMarkdownCell(enterpriseHealth.formatProvisioningStateLine())}` |")
            sb.appendLine("| **Active DPM Restrictions** | `${sanitizeMarkdownCell(enterpriseHealth.formatRestrictionsLine())}` |")
            sb.appendLine("| **Launcher & Storage State** | `${sanitizeMarkdownCell(enterpriseHealth.formatLauncherAndStorageLine())}` |")
            sb.appendLine("| **Package Health Anomalies** | `${sanitizeMarkdownCell(enterpriseHealth.formatPackageAnomaliesLine())}` |")
            enterpriseHealth.formatSelfHealthLine()?.let { selfHealthLine ->
                sb.appendLine("| **Self Package Health** | `${sanitizeMarkdownCell(selfHealthLine)}` |")
            }
        } else {
            sb.appendLine("| **Enterprise Health Diagnostics** | `READ_ERROR` |")
        }
        sb.appendLine("| **Total Logged Events in Black Box** | `${if (totalEventsCount >= 0) totalEventsCount else "READ_ERROR"}` |")
        sb.appendLine()

        // 3. Security Shields Invariants Audit
        sb.appendLine("## 3. Security Shields Invariants Audit (فحص سلامة الدروع الأمنية الستة)")
        sb.appendLine("- **Last Healthy Verification:** `${sanitizeMarkdownCell(formatLastHealthyVerification(lastHealthyShieldCheckMs))}`")
        if (shieldsReadError) {
            sb.appendLine("[WARN] *READ_ERROR while evaluating live shield statuses.*")
        }
        sb.appendLine()
        sb.appendLine("| Shield ID | Shield Name | Current Live Status | Ground-Truth Invariant Details / Reason |")
        sb.appendLine("| :--- | :--- | :---: | :--- |")
        for (shield in ProtectionEngine.shields) {
            val status = liveShields[shield.id]
            val statusDisplay = when (status) {
                is ShieldStatus.Active -> "[ACTIVE]"
                is ShieldStatus.NeedsEnforcement -> "[NEEDS ENFORCEMENT]"
                is ShieldStatus.Disabled -> "[DISABLED]"
                is ShieldStatus.Unsupported -> "[UNSUPPORTED]"
                null -> if (shieldsReadError) "[READ_ERROR]" else "[UNKNOWN]"
            }
            val details = when (status) {
                is ShieldStatus.Active -> status.detail
                is ShieldStatus.NeedsEnforcement -> status.reason
                is ShieldStatus.Disabled -> status.warning
                is ShieldStatus.Unsupported -> "API < ${status.minSdkRequired}"
                null -> if (shieldsReadError) "READ_ERROR" else "Not evaluated"
            }
            val shieldTitle = try {
                appContext.getString(shield.titleResId)
            } catch (e: Exception) {
                Log.w(TAG, "Error resolving title for shield ${shield.id}", e)
                shield.id
            }
            sb.appendLine("| `${sanitizeMarkdownCell(shield.id)}` | ${sanitizeMarkdownCell(shieldTitle)} | `$statusDisplay` | ${sanitizeMarkdownCell(redactSensitiveIdentifiers(details))} |")
        }
        sb.appendLine()

        if (shieldEventsReadError) {
            sb.appendLine("[WARN] *READ_ERROR querying shield status events from SQLite.*")
        } else if (shieldEvents.isNotEmpty()) {
            sb.appendLine("### Recent Shield Status & Failure Events (سجل الدروع المتعثرة)")
            sb.appendLine("| Timestamp | Shield | Status | Details / Failure Reason |")
            sb.appendLine("| :--- | :--- | :---: | :--- |")
            for (event in shieldEvents.take(30)) {
                val statusLabel = if (event.isSuccess) "[OK]" else "[FAIL]"
                val errOrMeta = formatEventDetails(event)
                sb.appendLine("| `${sanitizeMarkdownCell(event.formattedTime())}` | `${sanitizeMarkdownCell(event.actionName)}` | $statusLabel | $errOrMeta |")
            }
            sb.appendLine()
        }

        // 4. Crash Status
        TelemetryCrashSectionFormatter.appendCrashIncidentSection(
            sb = sb,
            latestCrashDump = latestCrash,
            roomCrashEvents = crashEvents,
            crashReadError = crashReadError,
            detailedExits = env.detailedProcessExits,
            sanitizeCodeBlock = ::sanitizeCodeBlock,
            redactText = ::redactSensitiveIdentifiers,
            sanitizeCell = ::sanitizeMarkdownCell
        )

        // 5..10 Categorized Timelines
        appendEventSection(
            sb = sb,
            title = "## 5. Cloud Sync, Pairing & Identity Timeline (آخر عمليات المزامنة والاقتران والهويات)",
            emptyMessage = "[INFO] *No cloud synchronization events recorded yet.*",
            readError = cloudReadError,
            events = cloudEvents.take(25)
        )
        val liveActivationState = com.drmohammed.antiporn.provisioning.engine.ActivationOperationCoordinator
            .defaultInstance()
            .state
            .value
        val activationSummary = ActivationAttemptSummary.summarize(
            pairingEvents = activationPairingEvents,
            liveState = liveActivationState
        )
        sb.append(
            ActivationAttemptSummary.formatMarkdownSection(
                snapshot = activationSummary,
                readError = activationReadError
            )
        )
        appendEventSection(
            sb = sb,
            title = "## 6. Curfew & Alarm Lifecycle Events (أحداث الحظر الليلي والمنبهات)",
            emptyMessage = "[INFO] *No curfew lifecycle events recorded yet.*",
            readError = curfewReadError,
            events = curfewEvents.take(25)
        )

        sb.appendLine("## 7. System & DPM Operations (أوامر حماية النظام)")
        if (dpmReadError) {
            sb.appendLine("[WARN] *READ_ERROR querying DPM telemetry events.*")
        } else if (dpmEvents.isNotEmpty()) {
            sb.appendLine("| Timestamp | Action | Latency | Status | Details / Error |")
            sb.appendLine("| :--- | :--- | :---: | :---: | :--- |")
            for (event in dpmEvents.take(30)) {
                val statusLabel = if (event.isSuccess) "[OK]" else "[FAIL]"
                val safeDetails = formatEventDetails(event)
                sb.appendLine("| `${sanitizeMarkdownCell(event.formattedTime())}` | `${sanitizeMarkdownCell(event.actionName)}` | `${event.executionTimeMs}ms` | $statusLabel | $safeDetails |")
            }
        } else {
            sb.appendLine("[INFO] *No DPM operations recorded yet.*")
        }
        sb.appendLine()

        sb.appendLine("## 8. Waqfa & Accessibility Interceptions (سجل اعتراضات وقفة ومحرك الوصول اللحظي)")
        if (waqfaReadError) {
            sb.appendLine("[WARN] *READ_ERROR querying Waqfa/Accessibility telemetry events.*")
        } else if (waqfaEvents.isNotEmpty()) {
            sb.appendLine("| Timestamp | Action | Latency | Status | Details / Engine |")
            sb.appendLine("| :--- | :--- | :---: | :---: | :--- |")
            for (event in waqfaEvents.take(30)) {
                val statusLabel = if (event.isSuccess) "[OK]" else "[FAIL]"
                val latencyStr = if (event.executionTimeMs > 0L) "${event.executionTimeMs}ms" else "0ms"
                sb.appendLine("| `${sanitizeMarkdownCell(event.formattedTime())}` | `${sanitizeMarkdownCell(event.actionName)}` | `$latencyStr` | $statusLabel | ${formatEventDetails(event)} |")
            }
        } else {
            sb.appendLine("[INFO] *No Waqfa or Accessibility interception events recorded yet.*")
        }
        if (bankingEvents.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("### Banking Cloak & Safe Launch Events")
            sb.appendLine("| Timestamp | Action | Status | Details / Error |")
            sb.appendLine("| :--- | :--- | :---: | :--- |")
            for (ev in bankingEvents.take(15)) {
                val status = if (ev.isSuccess) "[OK]" else "[FAIL]"
                sb.appendLine("| `${sanitizeMarkdownCell(ev.formattedTime())}` | `${sanitizeMarkdownCell(ev.actionName)}` | $status | ${formatEventDetails(ev)} |")
            }
        }
        sb.appendLine()

        appendEventSection(
            sb = sb,
            title = "## 9. Network Connectivity & Transitions (أحداث الشبكة والاتصال)",
            emptyMessage = "[INFO] *No network connectivity transition events recorded yet.*",
            readError = networkReadError,
            events = networkEvents.take(40)
        )
        appendEventSection(
            sb = sb,
            title = "## 10. Time Integrity & SNTP Sync Events (سلامة التوقيت ومزامنة SNTP)",
            emptyMessage = "[INFO] *No SNTP or time integrity events recorded yet.*",
            readError = timeReadError,
            events = timeEvents.take(20)
        )
        val otaChannel = runCatching {
            com.drmohammed.antiporn.ota.channel.OtaChannelManager.getChannel(appContext).wireName
        }.getOrDefault("unknown")
        appendEventSection(
            sb = sb,
            title = "## 11. Over-The-Air (OTA) Update Telemetry (سجل التحديثات الهوائية - Channel: $otaChannel)",
            emptyMessage = "[INFO] *No OTA update events recorded yet.*",
            readError = otaReadError,
            events = otaEvents.take(25)
        )

        val rawVisionSnapshot = com.drmohammed.antiporn.ai.service.AiInferenceCoordinator.activeInstance
            ?.getMetricsSnapshot()
            ?: com.drmohammed.antiporn.accessibility.HisnAccessibilityService.standaloneMetricsSnapshot
        val visionSnapshot = hydrateVisionSnapshotWithPersistedPolicy(appContext, rawVisionSnapshot)
        sb.appendLine("---")
        sb.append(formatVisionAiSnapshotSection(visionSnapshot))
        appendEventSection(
            sb = sb,
            title = "### Vision AI & Accelerator Probe Events (أحداث محرك غض البصر ومسبار الـ GPU)",
            emptyMessage = "[INFO] *No Vision AI or GPU accelerator probe events recorded yet.*",
            readError = visionAiReadError,
            events = visionAiEvents.take(20)
        )

        appendEventSection(
            sb = sb,
            title = "## 12. Performance, Jank & Resource Pressure (الأداء وتقطيع الفريمات والذاكرة)",
            emptyMessage = "[INFO] *No UI jank, slow accessibility events, or memory pressure alerts recorded.*",
            readError = perfReadError,
            events = perfEvents.take(25),
            subtitleNote = TelemetryReportContextFormatter.formatPerformanceSectionLegend()
        )

        // 13. AI Prompt & Diagnosis Guidance
        sb.appendLine("---")
        sb.appendLine("## 13. AI Diagnosis Instructions (تعليمات التحليل للذكاء الاصطناعي)")
        sb.appendLine(TelemetryReportContextFormatter.formatAiDiagnosisInstructions())

        return sb.toString()
    }

    internal fun formatVisionAiSnapshotSection(
        snapshot: com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
    ): String = VisionAiSnapshotMapper.formatMarkdownSection(snapshot, ::sanitizeMarkdownCell)

    private fun hydrateVisionSnapshotWithPersistedPolicy(
        appContext: Context,
        snapshot: com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot
    ): com.drmohammed.antiporn.ai.core.telemetry.VisionAiMetricsSnapshot {
        if (snapshot.probeStatus != "UNKNOWN") return snapshot
        return runCatching {
            val persisted = com.drmohammed.antiporn.ai.core.inference.AiAcceleratorPolicyStore.readDecision(appContext)
            snapshot.copy(
                probeStatus = persisted.status.name,
                probeReason = persisted.reason.name,
                benchmarkGpuMs = persisted.gpuMedianMs,
                benchmarkXnnpackMs = persisted.xnnpackMedianMs
            )
        }.getOrDefault(snapshot)
    }

    private inline fun queryEventsSafely(
        categoryName: String,
        block: () -> List<DiagnosticEventDto>
    ): Pair<List<DiagnosticEventDto>, Boolean> {
        return try {
            block() to false
        } catch (e: Exception) {
            Log.e(TAG, "Failed reading $categoryName telemetry events", e)
            emptyList<DiagnosticEventDto>() to true
        }
    }

    private fun appendEventSection(
        sb: StringBuilder,
        title: String,
        emptyMessage: String,
        readError: Boolean,
        events: List<DiagnosticEventDto>,
        subtitleNote: String? = null
    ) {
        sb.appendLine(title)
        if (!subtitleNote.isNullOrBlank()) {
            sb.appendLine(subtitleNote)
        }
        if (readError) {
            sb.appendLine("[WARN] *READ_ERROR querying diagnostic events from SQLite.*")
        } else if (events.isNotEmpty()) {
            sb.appendLine("| Timestamp | Action | Status | Details / Error |")
            sb.appendLine("| :--- | :--- | :---: | :--- |")
            for (event in events) {
                val statusLabel = if (event.isSuccess) "[OK]" else "[FAIL]"
                sb.appendLine("| `${sanitizeMarkdownCell(event.formattedTime())}` | `${sanitizeMarkdownCell(event.actionName)}` | $statusLabel | ${formatEventDetails(event)} |")
            }
        } else {
            sb.appendLine(emptyMessage)
        }
        sb.appendLine()
    }

    fun getLatestCrashDump(context: Context): String? =
        TelemetryExportHandler.getLatestCrashDump(context)

    fun clearLatestCrashDump(context: Context): Boolean =
        TelemetryExportHandler.clearLatestCrashDump(context)

    fun exportReportToFile(context: Context, preGeneratedReport: String? = null): File {
        val reportText = preGeneratedReport ?: generateMarkdownReport(context)
        return TelemetryExportHandler.exportReportToFile(context, reportText)
    }

    fun createShareFileIntent(context: Context, reportFile: File): Intent =
        TelemetryExportHandler.createShareFileIntent(context, reportFile)

    fun copyReportToClipboard(context: Context, preGeneratedReport: String? = null): Boolean {
        val report = preGeneratedReport ?: generateMarkdownReport(context)
        return TelemetryExportHandler.copyReportToClipboard(context, report)
    }
}
