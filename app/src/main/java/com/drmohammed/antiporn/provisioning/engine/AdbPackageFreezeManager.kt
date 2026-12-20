package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.os.Build
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.ADMIN_COMPONENT_REGEX
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.DPM_BEGIN_MARKER
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.DPM_END_MARKER
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.PACKAGE_NAME_REGEX
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.SAFE_PATH_REGEX
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.SURVIVING_AUTH_BEGIN_MARKER
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.SurvivingAuthSnapshot
import com.drmohammed.antiporn.provisioning.engine.AdbShellValidation.combinedOutput
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import io.github.rhythmcache.adb.AdbClient
import io.github.rhythmcache.adb.ShellResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages triple-failsafe temporary package freezing and recovery for Device Owner promotion
 * when system accounts block direct `dpm set-device-owner`:
 * 1. Persistent synchronous ledger ([ProvisioningFreezeRecoveryStore]) written prior to freezing.
 * 2. Detached `mksh` watchdog + in-shell `trap ... EXIT` / signal cleanup with unique attempt lockfile.
 * 3. `NonCancellable` `finally` verification with bounded primary & ADB reconnect healing fallback.
 */
internal object AdbPackageFreezeManager {

    private const val TAG = "AntiPorn_FreezeMgr"
    private const val PRIMARY_FINALLY_TIMEOUT_MS = 3_500L
    private const val RECONNECT_FINALLY_TIMEOUT_MS = 5_500L
    private const val WATCHDOG_LAUNCH_TIMEOUT_MS = 3_000L
    private const val MAX_CONVERGENCE_ROUNDS = 3
    private const val MIN_CONVERGENCE_BUDGET_MS = 15_000L
    private val LOCK_SEQ = AtomicLong(0L)

    private val CRITICAL_OS_PACKAGES = setOf(
        "android", "com.android.systemui", "com.android.settings", "com.android.phone",
        "com.android.providers.settings", "com.android.providers.contacts",
        "com.android.providers.calendar", "com.android.bluetooth", "com.android.nfc",
        "com.android.cellbroadcastreceiver", "com.samsung.android.knox.containercore",
        "com.samsung.android.knox.kpecore", "com.sec.android.daemonapp",
        "com.miui.home", "com.sec.android.app.launcher",
        "com.google.android.apps.nexuslauncher", "com.android.launcher3", "com.oppo.launcher",
        "com.android.shell", "com.android.packageinstaller", "com.google.android.packageinstaller",
        "com.oplus.launcher", "com.realme.launcher",
        "com.android.providers.media", "com.android.providers.media.module"
    )

    private val CANONICAL_AUTHENTICATOR_PACKAGES = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "org.telegram.messenger",
        "com.facebook.orca",
        "com.facebook.katana",
        "com.google.android.gms",
        "com.google.android.gsf"
    )

    private fun lockPathForAttempt(userId: Int): String =
        "/data/local/tmp/antiporn_freeze_${userId}_${System.nanoTime()}_${LOCK_SEQ.incrementAndGet()}.lock"

    private fun staleLockGlobForUser(userId: Int): String {
        require(userId >= 0) { "Invalid userId: $userId" }
        return "/data/local/tmp/antiporn_freeze_${userId}_*.lock"
    }

    @VisibleForTesting
    internal fun filterSafePackagesForFreeze(
        packages: Collection<String>,
        alreadyDisabledPackages: Set<String> = emptySet(),
        selfPackageName: String? = null
    ): List<String> {
        val selfPkg = selfPackageName?.trim()?.takeIf { it.isNotBlank() }
        val distinct = packages.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val filtered = distinct.filter { pkg ->
            PACKAGE_NAME_REGEX.matches(pkg) && pkg !in CRITICAL_OS_PACKAGES &&
                pkg != selfPkg && pkg !in alreadyDisabledPackages
        }
        val rejectedInvalid = distinct.filter { !PACKAGE_NAME_REGEX.matches(it) }
        if (rejectedInvalid.isNotEmpty()) {
            Timber.tag(TAG).w("Filtered invalid package name(s) before shell interpolation: $rejectedInvalid")
        }
        return filtered
    }

    /**
     * Orders packages so that for any account type with multiple registered authenticators
     * (e.g. `com.whatsapp` + a secondary/clone package such as `com.universe.messenger`),
     * secondary/non-canonical packages are frozen BEFORE the canonical package to avoid
     * prematurely firing `action_authenticator_remove` while the secondary authenticator is still alive.
     */
    @VisibleForTesting
    internal fun orderPackagesForSafeFreeze(
        packages: List<String>,
        packagesByType: Map<String, List<String>> = emptyMap()
    ): List<String> {
        if (packages.size <= 1 || packagesByType.isEmpty()) return packages
        val secondaryPackages = linkedSetOf<String>()
        val canonicalPackages = linkedSetOf<String>()
        for ((accountType, pkgsForType) in packagesByType) {
            val distinctGroup = pkgsForType.distinct()
            if (distinctGroup.size <= 1) continue
            for (pkg in distinctGroup) {
                if (pkg == accountType || pkg in CANONICAL_AUTHENTICATOR_PACKAGES) {
                    canonicalPackages.add(pkg)
                } else {
                    secondaryPackages.add(pkg)
                }
            }
        }
        if (secondaryPackages.isEmpty() || canonicalPackages.isEmpty()) return packages
        val prioritizedSecondary = packages.filter { it in secondaryPackages }
        val deferredCanonical = packages.filter { it in canonicalPackages && it !in secondaryPackages }
        val others = packages.filter { it !in secondaryPackages && it !in canonicalPackages }
        return prioritizedSecondary + others + deferredCanonical
    }

    @VisibleForTesting
    internal fun buildWatchdogScript(lockPath: String, userId: Int, safePackages: List<String>, delaySeconds: Int): String {
        require(userId >= 0) { "Invalid userId: $userId" }
        require(SAFE_PATH_REGEX.matches(lockPath)) { "Unsafe lockPath: $lockPath" }
        require(safePackages.isNotEmpty() && safePackages.all { PACKAGE_NAME_REGEX.matches(it) }) { "Invalid watchdog packages" }
        val safeDelay = delaySeconds.coerceIn(1, 120)
        val enableCmds = safePackages.joinToString("; ") { "pm enable --user $userId $it" }
        return "( trap '' HUP; exec </dev/null >/dev/null 2>&1; sleep $safeDelay; " +
            "if [ -f \"$lockPath\" ]; then $enableCmds; rm -f \"$lockPath\"; fi ) &"
    }

    @VisibleForTesting
    internal fun buildAtomicFreezeAndDpmScript(
        lockPath: String,
        userId: Int,
        adminComponent: String,
        safePackages: List<String>,
        trackedAccountTypes: List<String> = emptyList()
    ): String {
        require(userId >= 0) { "Invalid userId: $userId" }
        require(SAFE_PATH_REGEX.matches(lockPath)) { "Unsafe lockPath: $lockPath" }
        require(ADMIN_COMPONENT_REGEX.matches(adminComponent)) { "Unsafe adminComponent: $adminComponent" }
        require(safePackages.isNotEmpty() && safePackages.all { PACKAGE_NAME_REGEX.matches(it) }) { "Invalid freeze packages" }
        val enableCmds = safePackages.joinToString("; ") { "pm enable --user $userId $it" }
        val disableCmds = safePackages.joinToString("; ") {
            "pm disable-user --user $userId $it 2>&1 || echo ${AdbShellValidation.DISABLE_FAIL_PREFIX}$it"
        }
        val settleAndProbeCmd = AdbShellValidation.buildFreezeSettleAndProbeCmd(trackedAccountTypes)
        val dpmAttemptCmd =
            "out=\$(dpm set-device-owner --user $userId $adminComponent 2>&1); rc=\$?; " +
                "case \"\$out\" in *\"unknown option: --user\"*|*\"Unknown option: --user\"*|*\"illegal option\"*|*\"Illegal option\"*) " +
                "out=\$(dpm set-device-owner $adminComponent 2>&1); rc=\$?;; esac"
        return "sh -c 'touch \"$lockPath\"; restore() { trap - EXIT HUP INT TERM; $enableCmds; rm -f \"$lockPath\"; }; " +
            "trap restore EXIT; trap \"restore; exit 129\" HUP; trap \"restore; exit 130\" INT; trap \"restore; exit 143\" TERM; " +
            "$disableCmds; " +
            "$settleAndProbeCmd; " +
            "printf \"%s\\n\" \"$DPM_BEGIN_MARKER\"; " +
            "$dpmAttemptCmd; " +
            "case \"\$out\" in *\"being removed\"*|*\"Being removed\"*|*\"mRemovingAdmins\"*) sleep 2; $dpmAttemptCmd;; esac; " +
            "printf \"%s\\n\" \"\$out\"; " +
            "printf \"%s\\n\" \"$DPM_END_MARKER\"; exit \$rc'"
    }

    private data class FreezePassOutcome(
        val promotionResult: PromotionResult,
        val survivingAuth: SurvivingAuthSnapshot,
        val restoredCleanly: Boolean,
        val failedDisablePackages: Set<String> = emptySet()
    )

    suspend fun executePackageFreezePromotion(
        context: Context?,
        client: AdbClient,
        adminComponent: String,
        userId: Int,
        reconnectProvider: (suspend () -> AdbClient?)? = null,
        prefetchedAudit: AccountAuditReport? = null,
        remainingBudgetMsProvider: () -> Long = { Long.MAX_VALUE },
        sdkInt: Int = Build.VERSION.SDK_INT
    ): PromotionResult {
        val appContext = context?.applicationContext ?: context
        val authenticatorMap = AdbAccountInspector.buildLocalAuthenticatorMap(appContext)
        val localDiscovery = if (prefetchedAudit == null) {
            AdbAccountInspector.buildLocalMultiAuthenticatorDiscovery(appContext)
        } else {
            LocalAuthDiscoveryResult(emptyMap(), 0)
        }

        val reconnectAndHeal: (suspend (List<String>, Int) -> Set<String>)? = reconnectProvider?.let { provider ->
            { packages, targetUserId ->
                val freshClient = provider()
                if (freshClient == null) packages.toSet()
                else freshClient.use { fresh ->
                    healAndVerifyPackages(packages, targetUserId, lockPath = null) { cmd -> fresh.shell(cmd) }
                }
            }
        }
        return executePackageFreezeWithShell(
            context = appContext,
            userId = userId,
            adminComponent = adminComponent,
            accountAuthenticatorMap = authenticatorMap,
            shellExecutor = { cmd -> client.shell(cmd) },
            reconnectAndHeal = reconnectAndHeal,
            localMultiAuthenticatorMap = localDiscovery.packagesByType,
            xmlAuthCount = localDiscovery.xmlAuthCount,
            prefetchedAudit = prefetchedAudit,
            remainingBudgetMsProvider = remainingBudgetMsProvider,
            sdkInt = sdkInt
        )
    }

    @VisibleForTesting
    internal suspend fun executePackageFreezeWithShell(
        context: Context?,
        userId: Int,
        adminComponent: String,
        accountAuthenticatorMap: Map<String, String>,
        shellExecutor: suspend (String) -> ShellResult,
        reconnectAndHeal: (suspend (List<String>, Int) -> Set<String>)? = null,
        localMultiAuthenticatorMap: Map<String, Set<String>> = emptyMap(),
        xmlAuthCount: Int = 0,
        prefetchedAudit: AccountAuditReport? = null,
        remainingBudgetMsProvider: () -> Long = { Long.MAX_VALUE },
        sdkInt: Int = Build.VERSION.SDK_INT
    ): PromotionResult {
        require(userId >= 0) { "Invalid userId: $userId" }
        require(ADMIN_COMPONENT_REGEX.matches(adminComponent)) { "Unsafe adminComponent: $adminComponent" }

        val appContext = context?.applicationContext ?: context
        val auditReport = prefetchedAudit ?: AdbAccountInspector.inspectAccountsWithShell(
            context = appContext,
            userId = userId,
            shellExecutor = shellExecutor,
            localAuthenticatorMap = accountAuthenticatorMap,
            recordAudit = appContext != null,
            localMultiAuthenticatorMap = localMultiAuthenticatorMap,
            xmlAuthCount = xmlAuthCount
        )
        val candidates = auditReport.targetPackages
        val alreadyDisabled = try {
            queryDisabledPackages(userId, shellExecutor)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val errDetail = AdbShellValidation.sanitizeUserFacingError("${e.javaClass.simpleName}: ${e.message}", 250)
            Timber.tag(TAG).e(e, "Aborting freeze pass: failed querying pre-existing disabled packages")
            appContext?.let {
                BlackBoxRecorder.recordPairing(it, "ADB_FREEZE_ABORT_DISABLED_QUERY", isSuccess = false, error = errDetail)
            }
            return PromotionResult.Failure(
                appContext.safeGetString(R.string.provisioning_error_unknown)
                    ?: "Could not verify disabled packages before temporary freeze."
            )
        }
        val enabledPackages = try {
            queryEnabledPackages(userId, shellExecutor)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val errDetail = AdbShellValidation.sanitizeUserFacingError("${e.javaClass.simpleName}: ${e.message}", 250)
            Timber.tag(TAG).e(e, "Aborting freeze pass: failed querying enabled packages")
            appContext?.let {
                BlackBoxRecorder.recordPairing(it, "ADB_FREEZE_ABORT_ENABLED_QUERY", isSuccess = false, error = errDetail)
            }
            return PromotionResult.Failure(
                appContext.safeGetString(R.string.provisioning_error_unknown)
                    ?: "Could not verify enabled packages before temporary freeze."
            )
        }

        val effectivePackagesByType = auditReport.packagesByType
            .mapValues { it.value.toMutableList() }
            .toMutableMap()
        val initialSafePackages = orderPackagesForSafeFreeze(
            filterSafePackagesForFreeze(candidates, alreadyDisabled, appContext?.packageName)
                .filter { it in enabledPackages },
            auditReport.packagesByType
        )
        if (initialSafePackages.isEmpty()) {
            val output = AdbPromotionExecutor.runDpmSetDeviceOwnerWithUserFallback(userId, adminComponent, shellExecutor)
            Timber.tag(TAG).i("DPM direct execution (no freeze targets) output: ${AdbShellValidation.sanitizeUserFacingError(output)}")
            return mapDpmOutputToPromotionResult(appContext, output, auditReport)
        }

        var round = 1
        var newFailoverPkgsCount = 0
        var cumulativeSafePackages = initialSafePackages
        var cachedUidResources: Pair<Map<Int, Set<String>>, Set<String>>? = null

        while (true) {
            val passOutcome = executeSingleFreezePass(
                appContext = appContext,
                userId = userId,
                adminComponent = adminComponent,
                auditReport = auditReport,
                alreadyDisabled = alreadyDisabled,
                safePackages = cumulativeSafePackages,
                round = round,
                newFailoverPkgsCount = newFailoverPkgsCount,
                shellExecutor = shellExecutor,
                reconnectAndHeal = reconnectAndHeal
            )

            val result = passOutcome.promotionResult
            if (!passOutcome.restoredCleanly) {
                val healMsg = appContext.safeGetString(R.string.provisioning_error_heal_failed)
                    ?: "Could not re-enable stranded apps via Wireless ADB."
                Timber.tag(TAG).e("Freeze pass ended with stranded packages; prioritizing recovery error over %s", result.javaClass.simpleName)
                return PromotionResult.Failure(healMsg)
            }
            if (result !is PromotionResult.AccountsBlocking ||
                !passOutcome.survivingAuth.observed ||
                passOutcome.survivingAuth.types.isEmpty() ||
                round >= MAX_CONVERGENCE_ROUNDS
            ) {
                return result
            }

            if (shouldAbortApi30ProtectedDisable(sdkInt, passOutcome.survivingAuth, passOutcome.failedDisablePackages, auditReport)) {
                Timber.tag(TAG).i(
                    "Stopping API $sdkInt freeze convergence after round $round: protected authenticator failed disable (${passOutcome.failedDisablePackages.joinToString(",")})"
                )
                return result
            }

            val escalationCandidates = discoverEscalationPackages(
                userId = userId,
                survivingAuth = passOutcome.survivingAuth,
                shellExecutor = shellExecutor,
                cachedUidResources = cachedUidResources,
                onUidResourcesLoaded = { cachedUidResources = it }
            )
            val filteredEscalation = filterSafePackagesForFreeze(
                packages = escalationCandidates,
                alreadyDisabledPackages = alreadyDisabled,
                selfPackageName = appContext?.packageName
            ).filter { it in enabledPackages }
            val trulyNew = filteredEscalation.filter { it !in cumulativeSafePackages }
            if (trulyNew.isEmpty()) {
                Timber.tag(TAG).i("Convergence stopped monotonically after round $round: 0 new failover packages")
                return result
            }
            val remainingBudgetMs = remainingBudgetMsProvider()
            if (remainingBudgetMs < MIN_CONVERGENCE_BUDGET_MS) {
                Timber.tag(TAG).w("Skipping convergence round ${round + 1}: remaining budget ${remainingBudgetMs}ms < ${MIN_CONVERGENCE_BUDGET_MS}ms")
                return result
            }
            passOutcome.survivingAuth.survivingServices.forEach { (accountType, pkgs) ->
                val list = effectivePackagesByType.getOrPut(accountType) { mutableListOf() }
                pkgs.forEach { pkg -> if (pkg !in list) list.add(pkg) }
            }
            cumulativeSafePackages = orderPackagesForSafeFreeze(
                cumulativeSafePackages + trulyNew,
                effectivePackagesByType
            )
            newFailoverPkgsCount = trulyNew.size
            round++
        }
    }

    private suspend fun discoverEscalationPackages(
        userId: Int,
        survivingAuth: SurvivingAuthSnapshot,
        shellExecutor: suspend (String) -> ShellResult,
        cachedUidResources: Pair<Map<Int, Set<String>>, Set<String>>?,
        onUidResourcesLoaded: (Pair<Map<Int, Set<String>>, Set<String>>) -> Unit
    ): List<String> {
        val candidates = linkedSetOf<String>()
        val survivingUidsByType = linkedMapOf<String, LinkedHashSet<Int>>()
        var hasExpandableUid = false

        for (type in survivingAuth.types) {
            val pkgsForType = survivingAuth.survivingServices[type].orEmpty()
            for (pkg in pkgsForType) {
                candidates.add(pkg)
                val uid = survivingAuth.survivingUids[pkg]
                if (uid != null && uid >= AdbAccountInspector.FIRST_APPLICATION_UID) {
                    hasExpandableUid = true
                    survivingUidsByType.getOrPut(type) { linkedSetOf() }.add(uid)
                }
            }
        }

        if (hasExpandableUid) {
            val resources = cachedUidResources
                ?: AdbAccountInspector.querySurgicalUidExpansionResources(userId, shellExecutor)
                    .also(onUidResourcesLoaded)
            val surgicalSiblings = AdbAccountInspector.resolveSurgicalUidSiblings(
                targetTypes = survivingAuth.types,
                uidsByType = survivingUidsByType.mapValues { it.value.toSet() },
                uidToPackages = resources.first,
                enabledAuthPackages = resources.second
            )
            surgicalSiblings.values.forEach { candidates.addAll(it) }
        }
        return candidates.toList()
    }

    private suspend fun executeSingleFreezePass(
        appContext: Context?,
        userId: Int,
        adminComponent: String,
        auditReport: AccountAuditReport,
        alreadyDisabled: Set<String>,
        safePackages: List<String>,
        round: Int,
        newFailoverPkgsCount: Int,
        shellExecutor: suspend (String) -> ShellResult,
        reconnectAndHeal: (suspend (List<String>, Int) -> Set<String>)?
    ): FreezePassOutcome {
        val priorLedgerPackages = if (appContext != null) {
            when (val readResult = ProvisioningFreezeRecoveryStore.readPendingLedgerResult(appContext)) {
                is LedgerReadResult.Empty -> emptyList()
                is LedgerReadResult.Loaded -> readResult.ledger
                    .takeIf { it.userId == userId }
                    ?.packages
                    ?.filter { it !in safePackages }
                    .orEmpty()
                is LedgerReadResult.Corrupt -> {
                    Timber.tag(TAG).e(readResult.error, "Aborting freeze pass: existing recovery ledger is corrupt")
                    BlackBoxRecorder.recordPairing(
                        appContext,
                        "ADB_FREEZE_ABORT_LEDGER_CORRUPT",
                        isSuccess = false,
                        error = AdbShellValidation.sanitizeUserFacingError("${readResult.error.javaClass.simpleName}: ${readResult.error.message}", 250)
                    )
                    return FreezePassOutcome(
                        promotionResult = PromotionResult.Failure(
                            appContext.safeGetString(R.string.provisioning_error_heal_failed)
                                ?: "Could not verify recovery ledger before temporary freeze."
                        ),
                        survivingAuth = SurvivingAuthSnapshot(observed = false, types = emptyList()),
                        restoredCleanly = true
                    )
                }
            }
        } else {
            emptyList()
        }

        val lockPath = lockPathForAttempt(userId)
        val ledgerPersisted = appContext?.let {
            ProvisioningFreezeRecoveryStore.recordPendingFreeze(it, userId, priorLedgerPackages + safePackages)
        } ?: true
        if (!ledgerPersisted) {
            Timber.tag(TAG).e("Aborting freeze pass BEFORE pm disable-user: recovery ledger commit/read-back failed")
            appContext?.let {
                BlackBoxRecorder.recordPairing(
                    it,
                    "ADB_FREEZE_ABORT_LEDGER_PERSIST_FAILED",
                    isSuccess = false,
                    details = "userId=$userId, count=${(priorLedgerPackages + safePackages).size}"
                )
            }
            return FreezePassOutcome(
                promotionResult = PromotionResult.Failure(
                    appContext.safeGetString(R.string.provisioning_error_heal_failed)
                        ?: "Could not persist recovery ledger before temporary freeze."
                ),
                survivingAuth = SurvivingAuthSnapshot(observed = false, types = emptyList()),
                restoredCleanly = true
            )
        }

        var promotionResult: PromotionResult? = null
        var survivingAuth = SurvivingAuthSnapshot(observed = false, types = emptyList())
        var restoredCleanly = false
        var failedDisablePackages: Set<String> = emptySet()
        try {
            val delaySeconds = (safePackages.size * 2 + 35).coerceIn(40, 70)
            val watchdogScript = buildWatchdogScript(lockPath, userId, safePackages, delaySeconds)
            try {
                val watchdogRes = withTimeoutOrNull(WATCHDOG_LAUNCH_TIMEOUT_MS) { shellExecutor(watchdogScript) }
                if (watchdogRes == null) {
                    Timber.tag(TAG).w("Watchdog launch timed out after ${WATCHDOG_LAUNCH_TIMEOUT_MS}ms; continuing with trap + finally")
                    appContext?.let {
                        BlackBoxRecorder.recordPairing(
                            it,
                            "ADB_FREEZE_WATCHDOG_LAUNCH",
                            isSuccess = false,
                            details = "userId=$userId, timeoutMs=$WATCHDOG_LAUNCH_TIMEOUT_MS",
                            error = "watchdog_launch_timeout"
                        )
                    }
                } else if (!watchdogRes.isSuccess) {
                    val errText = AdbShellValidation.sanitizeUserFacingError(watchdogRes.combinedOutput(), 200)
                    Timber.tag(TAG).w("Watchdog launch returned exit=${watchdogRes.exitCode}: $errText")
                    appContext?.let {
                        BlackBoxRecorder.recordPairing(
                            it,
                            "ADB_FREEZE_WATCHDOG_LAUNCH",
                            isSuccess = false,
                            details = "userId=$userId, exit=${watchdogRes.exitCode}",
                            error = errText.ifBlank { "non_zero_exit" }
                        )
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Watchdog launch returned non-fatal error; continuing with trap + finally")
            }

            val trackedTypes = auditReport.accountTypes.filter { type ->
                val mapped = auditReport.packagesByType[type].orEmpty()
                mapped.isEmpty() || mapped.any { it !in alreadyDisabled }
            }
            val atomicScript = buildAtomicFreezeAndDpmScript(lockPath, userId, adminComponent, safePackages, trackedTypes)
            val shellResult = shellExecutor(atomicScript)
            val rawOutput = shellResult.combinedOutput()
            failedDisablePackages = AdbShellValidation.extractFailedDisablePackages(
                AdbShellValidation.extractPreDpmOutput(rawOutput)
            ).toSet()
            recordPartialDisableFailures(appContext, userId, safePackages.size, rawOutput, shellResult.stderrText)
            survivingAuth = AdbShellValidation.extractSurvivingAuthSnapshot(rawOutput)
            if (survivingAuth.observed && appContext != null) {
                val summary = "userId=$userId, round=$round, newFailoverPkgs=$newFailoverPkgsCount, " +
                    "surviving=${survivingAuth.types.size}, totalBefore=${auditReport.accountTypes.size}, " +
                    "types=${survivingAuth.types.sorted().joinToString(",")}"
                BlackBoxRecorder.recordPairing(appContext, "ADB_FREEZE_SURVIVING_ACCOUNTS", isSuccess = survivingAuth.types.isEmpty(), details = summary)
            }
            val dpmOutput = AdbShellValidation.extractDelimitedDpmOutput(rawOutput)
            Timber.tag(TAG).i("DPM atomic freeze execution output (round=$round): ${AdbShellValidation.sanitizeUserFacingError(dpmOutput)}")
            promotionResult = mapDpmOutputToPromotionResult(appContext, dpmOutput, auditReport, survivingAuth)
        } finally {
            restoredCleanly = verifyAndRecoverInFinally(appContext, userId, lockPath, safePackages, priorLedgerPackages, shellExecutor, reconnectAndHeal)
        }
        return FreezePassOutcome(
            promotionResult = promotionResult ?: error("Missing promotionResult"),
            survivingAuth = survivingAuth,
            restoredCleanly = restoredCleanly,
            failedDisablePackages = failedDisablePackages
        )
    }

    private fun shouldAbortApi30ProtectedDisable(
        sdkInt: Int,
        survivingAuth: SurvivingAuthSnapshot,
        failedDisablePackages: Set<String>,
        @Suppress("UNUSED_PARAMETER") auditReport: AccountAuditReport
    ): Boolean {
        if (sdkInt > Build.VERSION_CODES.R || !survivingAuth.observed || failedDisablePackages.isEmpty()) return false
        return survivingAuth.types.any { type ->
            val liveServices = survivingAuth.survivingServices[type].orEmpty()
            liveServices.isNotEmpty() && liveServices.all { it in failedDisablePackages }
        }
    }

    private fun recordPartialDisableFailures(appContext: Context?, userId: Int, targetCount: Int, rawOutput: String, stderrText: String = "") {
        if (appContext == null) return
        val preDpmSection = if (rawOutput.contains(DPM_BEGIN_MARKER) || rawOutput.contains(SURVIVING_AUTH_BEGIN_MARKER)) {
            AdbShellValidation.extractPreDpmOutput(rawOutput)
        } else ""
        val combinedErrors = listOf(preDpmSection, stderrText).filter { it.isNotBlank() }.joinToString("\n")
        if (AdbShellValidation.hasDisableFailureSignal(combinedErrors)) {
            val failedPkgs = AdbShellValidation.extractFailedDisablePackages(combinedErrors)
            val failedSuffix = if (failedPkgs.isNotEmpty()) ", failedPkgs=${failedPkgs.joinToString(",")}" else ""
            BlackBoxRecorder.recordPairing(
                appContext, "ADB_FREEZE_DISABLE_PARTIAL", isSuccess = false,
                details = "userId=$userId, targetCount=$targetCount$failedSuffix",
                error = AdbShellValidation.sanitizeUserFacingError(combinedErrors, maxLength = 300)
            )
        }
    }

    private fun mapDpmOutputToPromotionResult(
        appContext: Context?,
        dpmOutput: String,
        auditReport: AccountAuditReport,
        survivingAuth: SurvivingAuthSnapshot = SurvivingAuthSnapshot(observed = false, types = emptyList())
    ): PromotionResult = when (val outcome = AdbPromotionExecutor.classifySetupBypassOutput(
        appContext, dpmOutput, OemProvisioningHelper.isXiaomi(), OemProvisioningHelper.isRealmeOrOppo()
    )) {
        is SetupBypassOutcome.Success -> PromotionResult.Success
        is SetupBypassOutcome.OemPermissionRequired -> PromotionResult.OemPermissionRequired(outcome.oemType, outcome.message)
        is SetupBypassOutcome.HardStopFailure -> PromotionResult.Failure(outcome.message)
        is SetupBypassOutcome.SecondaryUsersError -> PromotionResult.Failure(AdbPromotionExecutor.formatFriendlyError(appContext, dpmOutput))
        is SetupBypassOutcome.AccountsBlockedFailure,
        is SetupBypassOutcome.FallbackToPackageFreeze -> {
            val blockingTypes = if (survivingAuth.observed && survivingAuth.types.isNotEmpty()) survivingAuth.types else auditReport.accountTypes
            PromotionResult.AccountsBlocking(
                accountLabels = AdbAccountInspector.resolveFriendlyAccountLabels(appContext, blockingTypes),
                accountTypes = blockingTypes,
                message = AdbPromotionExecutor.formatFriendlyError(appContext, dpmOutput)
            )
        }
    }

    /**
     * Re-enables any packages recorded in [ProvisioningFreezeRecoveryStore] via ADB and verifies
     * their enabled state, updating or clearing the persistent ledger accordingly.
     */
    suspend fun healStrandedPackagesViaAdb(context: Context, client: AdbClient): Int =
        healStrandedPackagesWithShell(context) { cmd -> client.shell(cmd) }

    internal suspend fun healStrandedPackagesWithShell(
        context: Context,
        shellExecutor: suspend (String) -> ShellResult
    ): Int {
        val appContext = context.applicationContext ?: context
        val ledger = when (val readResult = ProvisioningFreezeRecoveryStore.readPendingLedgerResult(appContext)) {
            is LedgerReadResult.Empty -> return 0
            is LedgerReadResult.Loaded -> readResult.ledger
            is LedgerReadResult.Corrupt -> {
                Timber.tag(TAG).e(readResult.error, "Refusing to heal or clear corrupt freeze recovery ledger")
                throw IllegalStateException("Freeze recovery ledger is unreadable", readResult.error)
            }
        }
        if (ledger.userId < 0) {
            ProvisioningFreezeRecoveryStore.clearLedger(appContext)
            AdbShellValidation.cancelFreezeRecoveryNotification(appContext)
            return 0
        }
        val validPackages = ledger.packages.filter { PACKAGE_NAME_REGEX.matches(it) }.distinct()
        if (validPackages.isEmpty()) {
            ProvisioningFreezeRecoveryStore.clearLedger(appContext)
            AdbShellValidation.cancelFreezeRecoveryNotification(appContext)
            return 0
        }

        for (pkg in validPackages) {
            try {
                shellExecutor("pm enable --user ${ledger.userId} $pkg")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Failed running pm enable for stranded package $pkg")
            }
        }

        return try {
            val disabledAfter = queryDisabledPackages(ledger.userId, shellExecutor)
            val remaining = validPackages.filter { it in disabledAfter }
            val healedCount = validPackages.size - remaining.size
            if (remaining.isEmpty()) {
                ProvisioningFreezeRecoveryStore.clearLedger(appContext)
                AdbShellValidation.cancelFreezeRecoveryNotification(appContext)
                cleanupUserLockfiles(ledger.userId, shellExecutor)
            } else {
                ProvisioningFreezeRecoveryStore.recordPendingFreeze(appContext, ledger.userId, remaining)
            }
            BlackBoxRecorder.recordPairing(
                appContext, "ADB_FREEZE_LEDGER_HEALED", isSuccess = remaining.isEmpty(),
                details = "userId=${ledger.userId}, healed=$healedCount, remaining=${remaining.size}",
                error = remaining.takeIf { it.isNotEmpty() }?.joinToString(",")
            )
            healedCount
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed verifying stranded package recovery")
            BlackBoxRecorder.recordPairing(
                appContext, "ADB_FREEZE_LEDGER_HEALED", isSuccess = false,
                error = "${e.javaClass.simpleName}: ${e.message}"
            )
            0
        }
    }

    private suspend fun verifyAndRecoverInFinally(
        appContext: Context?, userId: Int, lockPath: String, safePackages: List<String>,
        priorLedgerPackages: List<String>, shellExecutor: suspend (String) -> ShellResult,
        reconnectAndHeal: (suspend (List<String>, Int) -> Set<String>)?
    ): Boolean = withContext(NonCancellable) {
        val primaryRemaining = withTimeoutOrNull(PRIMARY_FINALLY_TIMEOUT_MS) {
            try {
                healAndVerifyPackages(safePackages, userId, lockPath, shellExecutor)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Primary ADB finally recovery failed; attempting reconnect heal")
                null
            }
        }
        val remainingDisabled = if (primaryRemaining == null || primaryRemaining.isNotEmpty()) {
            val reconnectTarget = primaryRemaining?.toList() ?: safePackages
            val reconnected = withTimeoutOrNull(RECONNECT_FINALLY_TIMEOUT_MS) {
                reconnectAndHeal?.let { heal ->
                    try { heal(reconnectTarget, userId) } catch (re: Exception) {
                        if (re is CancellationException) throw re
                        Timber.tag(TAG).w(re, "Reconnect heal failed"); null
                    }
                }
            }
            reconnected ?: primaryRemaining
        } else {
            primaryRemaining
        }
        val finalRemaining = remainingDisabled ?: safePackages.toSet()
        if (appContext != null) {
            val combinedRemaining = (priorLedgerPackages + finalRemaining).distinct()
            if (combinedRemaining.isEmpty()) {
                ProvisioningFreezeRecoveryStore.clearLedger(appContext)
                AdbShellValidation.cancelFreezeRecoveryNotification(appContext)
                BlackBoxRecorder.recordPairing(appContext, "ADB_FREEZE_RESTORE_VERIFIED", isSuccess = true, details = "userId=$userId, count=${safePackages.size}")
            } else {
                ProvisioningFreezeRecoveryStore.recordPendingFreeze(appContext, userId, combinedRemaining)
                BlackBoxRecorder.recordPairing(appContext, "ADB_FREEZE_RESTORE_INCOMPLETE", isSuccess = false, error = "userId=$userId, stillDisabled=${combinedRemaining.joinToString(",")}")
            }
        }
        finalRemaining.isEmpty()
    }

    private suspend fun healAndVerifyPackages(
        safePackages: List<String>,
        userId: Int,
        lockPath: String?,
        shellExecutor: suspend (String) -> ShellResult
    ): Set<String> {
        val disabledBefore = queryDisabledPackages(userId, shellExecutor)
        val needEnable = safePackages.filter { it in disabledBefore }
        for (pkg in needEnable) {
            try { shellExecutor("pm enable --user $userId $pkg") } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "pm enable failed for $pkg during finally recovery")
            }
        }
        val stillDisabled = if (needEnable.isEmpty()) emptySet() else safePackages.toSet().intersect(queryDisabledPackages(userId, shellExecutor))
        if (stillDisabled.isEmpty()) {
            if (lockPath != null) {
                try { shellExecutor("rm -f \"$lockPath\"") } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.tag(TAG).d(e, "Lockfile cleanup skipped")
                }
            } else cleanupUserLockfiles(userId, shellExecutor)
        }
        return stillDisabled
    }

    private suspend fun cleanupUserLockfiles(userId: Int, shellExecutor: suspend (String) -> ShellResult) {
        try {
            shellExecutor("rm -f ${staleLockGlobForUser(userId)}")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).d(e, "Stale lockfile cleanup skipped")
        }
    }

    private fun hasPmListError(res: ShellResult): Boolean {
        val stderr = res.stderrText
        val stdout = res.stdoutText
        return !res.isSuccess ||
            stderr.contains("Exception", ignoreCase = true) ||
            stderr.contains("Permission Denial", ignoreCase = true) ||
            stderr.contains("Error", ignoreCase = true) ||
            stderr.contains("Can't find service", ignoreCase = true) ||
            stdout.contains("Exception:", ignoreCase = true) ||
            stdout.contains("Permission Denial", ignoreCase = true) ||
            stdout.contains("Error:", ignoreCase = true) ||
            stdout.contains("Unknown option", ignoreCase = true) ||
            stdout.contains("Can't find service", ignoreCase = true)
    }

    private suspend fun queryDisabledPackages(userId: Int, shellExecutor: suspend (String) -> ShellResult): Set<String> {
        val res = shellExecutor("pm list packages -d --user $userId")
        if (hasPmListError(res)) {
            throw IllegalStateException("pm list packages -d failed (exit=${res.exitCode}): ${res.combinedOutput()}")
        }
        return parsePackageListOutput(res.stdoutText)
    }

    private suspend fun queryEnabledPackages(userId: Int, shellExecutor: suspend (String) -> ShellResult): Set<String> {
        val res = shellExecutor("pm list packages -e --user $userId")
        if (hasPmListError(res)) {
            throw IllegalStateException("pm list packages -e failed (exit=${res.exitCode}): ${res.combinedOutput()}")
        }
        return parsePackageListOutput(res.stdoutText)
    }

    private fun parsePackageListOutput(stdout: String): Set<String> =
        stdout.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("package:") }
            .map { it.removePrefix("package:").trim() }
            .filter { PACKAGE_NAME_REGEX.matches(it) }
            .toSet()
}
