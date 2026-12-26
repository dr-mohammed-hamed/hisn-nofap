package com.drmohammed.antiporn.wordshield.ui

import android.app.Application
import android.content.pm.PackageManager
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.wordshield.engine.WordShieldAccessibilityModule
import com.drmohammed.antiporn.wordshield.engine.WordShieldScopeResolver
import com.drmohammed.antiporn.wordshield.model.WordShieldConfig
import com.drmohammed.antiporn.wordshield.model.WordShieldScopeMode
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import timber.log.Timber
import java.util.Locale

/**
 * Focused data/domain helper for [WordShieldSettingsViewModel], keeping the ViewModel
 * well under 400 lines and isolating pure word-mutation logic for JVM unit testing.
 */
internal object WordShieldSettingsDataHelper {

    private const val TAG = "AntiPorn_WordShieldData"

    data class QuickAddOutcome(
        val updatedConfig: WordShieldConfig,
        val result: WordShieldSettingsViewModel.AddWordsResult
    )

    data class RemoteInventoryResult(
        val appNames: Map<String, String>,
        val detectedBrowsers: Set<String>
    )

    fun applyQuickAdd(current: WordShieldConfig, rawInput: String): QuickAddOutcome {
        if (rawInput.isBlank()) {
            return QuickAddOutcome(current, WordShieldSettingsViewModel.AddWordsResult(0, 0, 0))
        }
        val parsed = WordShieldConfig.parseQuickAddWords(rawInput)
        if (parsed.isEmpty()) {
            return QuickAddOutcome(current, WordShieldSettingsViewModel.AddWordsResult(0, 0, 0))
        }

        val seenKeys = current.blockedWords
            .map { WordShieldConfig.canonicalWordKey(it) }
            .filter { it.length >= WordShieldConfig.MIN_NORMALIZED_WORD_LENGTH }
            .toMutableSet()
        val toAdd = mutableListOf<String>()
        var addedCount = 0
        var duplicateCount = 0
        var rejectedCount = 0

        for (token in parsed) {
            val key = WordShieldConfig.canonicalWordKey(token)
            when {
                key.length < WordShieldConfig.MIN_NORMALIZED_WORD_LENGTH -> rejectedCount++
                !seenKeys.add(key) -> duplicateCount++
                else -> {
                    toAdd.add(token)
                    addedCount++
                }
            }
        }
        val nextConfig = if (toAdd.isEmpty()) {
            current
        } else {
            current.copy(blockedWords = current.blockedWords + toAdd).normalized()
        }
        return QuickAddOutcome(
            updatedConfig = nextConfig,
            result = WordShieldSettingsViewModel.AddWordsResult(
                addedCount = addedCount,
                duplicateCount = duplicateCount,
                rejectedCount = rejectedCount
            )
        )
    }

    fun restoreWord(current: WordShieldConfig, word: String, index: Int): WordShieldConfig {
        val trimmed = word.trim()
        if (!WordShieldConfig.isValidWord(trimmed)) return current
        val targetKey = WordShieldConfig.canonicalWordKey(trimmed)
        if (current.blockedWords.any { WordShieldConfig.canonicalWordKey(it) == targetKey }) {
            return current
        }
        val mutable = current.blockedWords.toMutableList()
        mutable.add(index.coerceIn(0, mutable.size), trimmed)
        return current.copy(blockedWords = mutable).normalized()
    }

    suspend fun loadRemoteInventory(wardId: String): RemoteInventoryResult? {
        return try {
            val firestore = FirebaseFirestore.getInstance()
            val doc = try {
                firestore.collection("inventories").document(wardId).get().await()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).w(e, "Network fetch failed for ward inventory, trying cache")
                try {
                    firestore.collection("inventories").document(wardId).get(Source.CACHE).await()
                } catch (cacheEx: Exception) {
                    if (cacheEx is CancellationException) throw cacheEx
                    Timber.tag(TAG).w(cacheEx, "Cache fetch failed for ward inventory")
                    null
                }
            }
            if (doc == null || !doc.exists()) return null
            val rawApps = (doc.get("apps") as? List<*>) ?: emptyList<Any?>()
            val parsedApps = rawApps.mapNotNull { raw ->
                @Suppress("UNCHECKED_CAST")
                (raw as? Map<String, Any?>)?.let { InstalledAppDto.fromMap(it) }
            }.filter { it.packageName.isNotBlank() }
            val names = parsedApps.associate {
                it.packageName to it.appName.ifBlank { it.packageName.substringAfterLast('.') }
            }
            val browsers = WordShieldScopeResolver.detectBrowsersFromInventory(parsedApps)
            RemoteInventoryResult(appNames = names, detectedBrowsers = browsers)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Failed loading remote inventory browsers (hasWardId=%s)", wardId.isNotBlank())
            null
        }
    }

    fun resolveScopePreviews(
        app: Application,
        config: WordShieldConfig,
        isRemote: Boolean,
        remoteDetectedBrowsers: Set<String>,
        remoteAppNames: Map<String, String>
    ): List<WordShieldAppPreview> {
        val packages = when {
            config.scopeMode == WordShieldScopeMode.ALL_APPS -> config.excludedPackages
            isRemote -> WordShieldScopeResolver.getEffectiveSelectedPackagesForRemote(config, remoteDetectedBrowsers)
            else -> WordShieldScopeResolver.getEffectiveSelectedPackages(app, config)
        }
        val pm = app.packageManager
        return packages.map { pkg ->
            val resolvedName = if (isRemote) {
                remoteAppNames[pkg] ?: pkg.substringAfterLast('.')
            } else {
                try {
                    val info = pm.getApplicationInfo(pkg, 0)
                    pm.getApplicationLabel(info).toString().takeIf { it.isNotBlank() }
                } catch (_: PackageManager.NameNotFoundException) {
                    null
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed resolving app label for %s", pkg)
                    null
                } ?: pkg.substringAfterLast('.')
            }
            WordShieldAppPreview(packageName = pkg, appName = resolvedName)
        }.sortedBy { it.appName.lowercase(Locale.ROOT) }
    }

    suspend fun saveRemotePolicy(
        app: Application,
        policyRepository: PolicyRepository,
        base: DevicePolicyBundle,
        wardId: String?,
        normalizedConfig: WordShieldConfig,
        draftLocks: Map<String, String>
    ): Pair<DevicePolicyBundle?, DevicePolicyBundle> {
        val remoteResult = if (!wardId.isNullOrBlank()) {
            val accRepo = AccountabilityRepository.getInstance(app)
            policyRepository.mergeAndPushRemotePolicyPatch(
                wardUid = wardId,
                fallbackPolicy = base,
                guardianUidFallback = accRepo.getCachedUid(),
                guardianNameFallback = accRepo.getMyDisplayName()
            ) { latest ->
                latest.copy(
                    wordShieldConfig = normalizedConfig,
                    guardianLockedTargets = PolicyMergeUtils.mergeMap(
                        latest = latest.guardianLockedTargets,
                        base = base.guardianLockedTargets,
                        draft = draftLocks
                    ),
                    version = latest.version + 1,
                    updatedAt = TrustedTimeProvider.currentTimeMillis(app)
                )
            }
        } else {
            Timber.tag(TAG).e("Cannot push remote WordShield policy: wardId is null or blank")
            null
        }
        return remoteResult to base.copy(wordShieldConfig = normalizedConfig)
    }

    suspend fun saveLocalPolicy(
        app: Application,
        policyRepository: PolicyRepository,
        normalizedConfig: WordShieldConfig
    ): Triple<Boolean, DevicePolicyBundle, AccessibilityReconcileResult?> {
        val wasA11yActiveBeforeSave = AccessibilityPolicyCoordinator.isEffectivelyProtectedByAccessibility(app)
        val savedPolicy = policyRepository.mergeAndSaveSelfPolicyPatch { latest ->
            latest.copy(wordShieldConfig = normalizedConfig)
        }
        val success = savedPolicy != null
        val updatedPolicy = savedPolicy ?: policyRepository.getCurrentPolicy().copy(wordShieldConfig = normalizedConfig)
        var reconcileResult: AccessibilityReconcileResult? = null
        if (success) {
            WordShieldAccessibilityModule.getInstance().onPolicyUpdated(updatedPolicy)
            if (AccessibilityPolicyCoordinator.isAccessibilityRequired(updatedPolicy)) {
                OnDemandA11yController.clearStandbyState(app)
            }
            val rawReconcile = AccessibilityPolicyCoordinator.reconcile(app, updatedPolicy)
            reconcileResult = if (!wasA11yActiveBeforeSave && rawReconcile is AccessibilityReconcileResult.AlreadyActive) {
                AccessibilityReconcileResult.EnabledSilently
            } else {
                rawReconcile
            }
        }
        return Triple(success, updatedPolicy, reconcileResult)
    }
}
