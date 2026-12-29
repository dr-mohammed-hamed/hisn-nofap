package com.drmohammed.antiporn.pageshield.ui

import android.app.Application
import com.drmohammed.antiporn.accessibility.control.AccessibilityPolicyCoordinator
import com.drmohammed.antiporn.accessibility.control.AccessibilityReconcileResult
import com.drmohammed.antiporn.accessibility.control.OnDemandA11yController
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.model.PolicyMergeUtils
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.pageshield.engine.PageShieldAccessibilityHook
import com.drmohammed.antiporn.pageshield.model.PageShieldConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Persists PageShield policy updates for both remote (guardian push) and local (self-control)
 * modes while reconciling the accessibility service when required.
 */
internal object PageShieldPolicyPersistence {

    private const val TAG = "PageShieldPersist"

    data class RemoteSaveResult(
        val success: Boolean,
        val effectiveUpdated: DevicePolicyBundle
    )

    data class LocalSaveResult(
        val success: Boolean,
        val updatedPolicy: DevicePolicyBundle,
        val reconcileResult: AccessibilityReconcileResult?
    )

    suspend fun saveRemote(
        app: Application,
        policyRepository: PolicyRepository,
        initialPolicy: DevicePolicyBundle?,
        wardId: String?,
        config: PageShieldConfig,
        draftGuardianLocks: Map<String, String>
    ): RemoteSaveResult = withContext(Dispatchers.IO + NonCancellable) {
        val base = initialPolicy ?: policyRepository.getCurrentPolicy()
        val remoteResult = if (!wardId.isNullOrBlank()) {
            val accRepo = AccountabilityRepository.getInstance(app)
            policyRepository.mergeAndPushRemotePolicyPatch(
                wardUid = wardId,
                fallbackPolicy = base,
                guardianUidFallback = accRepo.getCachedUid(),
                guardianNameFallback = accRepo.getMyDisplayName()
            ) { latest ->
                val mergedPolicies = PolicyMergeUtils.mergeMap(
                    latest = latest.pageShieldConfig.appPolicies,
                    base = base.pageShieldConfig.appPolicies,
                    draft = config.appPolicies
                )
                val mergedConfig = latest.pageShieldConfig.copy(
                    isEnabled = PolicyMergeUtils.pickIfChanged(
                        latestVal = latest.pageShieldConfig.isEnabled,
                        baseVal = base.pageShieldConfig.isEnabled,
                        draftVal = config.isEnabled
                    ),
                    appPolicies = mergedPolicies
                )
                latest.copy(
                    pageShieldConfig = mergedConfig,
                    guardianLockedTargets = PolicyMergeUtils.mergeMap(
                        latest = latest.guardianLockedTargets,
                        base = base.guardianLockedTargets,
                        draft = draftGuardianLocks
                    ),
                    version = latest.version + 1,
                    updatedAt = TrustedTimeProvider.currentTimeMillis(app)
                )
            }
        } else {
            Timber.tag(TAG).e("Cannot save remote PageShield policy: wardId is null/blank")
            null
        }
        val fallbackUpdated = base.copy(pageShieldConfig = config)
        RemoteSaveResult(
            success = remoteResult != null,
            effectiveUpdated = remoteResult ?: fallbackUpdated
        )
    }

    suspend fun saveLocal(
        app: Application,
        policyRepository: PolicyRepository,
        config: PageShieldConfig
    ): LocalSaveResult = withContext(Dispatchers.IO + NonCancellable) {
        val wasA11yActiveBeforeSave = AccessibilityPolicyCoordinator
            .isEffectivelyProtectedByAccessibility(app)
        val savedPolicy = policyRepository.mergeAndSaveSelfPolicyPatch { latest ->
            latest.copy(pageShieldConfig = config)
        }
        val success = savedPolicy != null
        val updatedPolicy = savedPolicy ?: policyRepository.getCurrentPolicy().copy(pageShieldConfig = config)
        var reconcileResult: AccessibilityReconcileResult? = null
        if (success) {
            PageShieldAccessibilityHook.getInstance().updateConfig(updatedPolicy.pageShieldConfig)
            reconcileResult = try {
                if (AccessibilityPolicyCoordinator.isAccessibilityRequired(updatedPolicy)) {
                    OnDemandA11yController.clearStandbyState(app)
                }
                val rawReconcile = AccessibilityPolicyCoordinator.reconcile(app, updatedPolicy)
                if (!wasA11yActiveBeforeSave && rawReconcile is AccessibilityReconcileResult.AlreadyActive) {
                    AccessibilityReconcileResult.EnabledSilently
                } else {
                    rawReconcile
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Post-save a11y reconcile failed; policy already persisted")
                null
            }
        }
        LocalSaveResult(success, updatedPolicy, reconcileResult)
    }
}
