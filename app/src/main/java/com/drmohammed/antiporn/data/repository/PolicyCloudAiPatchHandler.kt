package com.drmohammed.antiporn.data.repository

import android.content.Context
import com.drmohammed.antiporn.ai.core.policy.AiPolicyMergeOutcome
import com.drmohammed.antiporn.ai.core.policy.AiPolicyPatchMerger
import com.drmohammed.antiporn.ai.core.policy.RemoteAiPolicyPatchRequest
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.core.network.NetworkConnectivityMonitor
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.telemetry.AiTelemetryReporter
import com.drmohammed.antiporn.telemetry.BlackBoxRecorder
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout
import timber.log.Timber

/**
 * Executes transactional remote AI policy patch merges and constructs minimal Firestore patch maps
 * for [PolicyCloudSyncBridge].
 */
internal object PolicyCloudAiPatchHandler {
    private const val TAG = "AntiPorn_PolicyRepo"
    private const val REMOTE_SERVER_WRITE_TIMEOUT_MS = 12_000L

    suspend fun mergeAndPushRemoteAiPolicyPatch(
        appContext: Context,
        request: RemoteAiPolicyPatchRequest,
        fallbackPolicy: DevicePolicyBundle,
        guardianUidFallback: String?,
        guardianNameFallback: String?,
        isOfflinePushFailure: (Exception, Boolean) -> Boolean,
        setLastRemotePushFailureWasOffline: (Boolean) -> Unit
    ): AiPolicyMergeOutcome {
        setLastRemotePushFailureWasOffline(false)
        val wardUid = request.wardId
        if (wardUid.isBlank()) {
            return AiPolicyMergeOutcome.Unauthorized("blank_ward_id")
        }
        if (request.isNoOp()) {
            return AiPolicyMergeOutcome.Merged(
                policy = fallbackPolicy,
                changedFields = emptySet(),
                savedVersion = fallbackPolicy.version,
                wardAckConfirmed = false
            )
        }
        if (!NetworkConnectivityMonitor.isOnlineNow(appContext)) {
            setLastRemotePushFailureWasOffline(true)
            Timber.tag(TAG).w("Aborting mergeAndPushRemoteAiPolicyPatch immediately: guardian device is offline")
            return AiPolicyMergeOutcome.Offline
        }

        val firestore = FirebaseFirestore.getInstance()
        val docRef = firestore.collection("policies").document(wardUid)
        val nowMs = TrustedTimeProvider.currentTimeMillis(appContext)
        return try {
            val txOutcome = withTimeout(REMOTE_SERVER_WRITE_TIMEOUT_MS) {
                firestore.runTransaction { transaction ->
                    val snap = transaction.get(docRef)
                    val data = snap.data ?: return@runTransaction AiPolicyMergeOutcome.Error("policy_document_missing")
                    val rawCloudSchemaVersion = (data["screenAiSchemaVersion"] as? Number)?.toInt() ?: 1
                    val latest = DevicePolicyBundle.fromMap(data)
                    val mergeResult = AiPolicyPatchMerger.mergeRemotePatch(
                        targetWardId = wardUid,
                        latestWardId = wardUid,
                        latest = latest,
                        request = request
                    )
                    if (mergeResult !is AiPolicyMergeOutcome.Merged) {
                        return@runTransaction mergeResult
                    }
                    val cloudVersion = (data["version"] as? Number)?.toLong() ?: latest.version
                    val nextVersion = maxOf(latest.version, cloudVersion) + 1L
                    val resolvedGuardianUid = latest.guardianUid?.takeIf { it.isNotBlank() }
                        ?: fallbackPolicy.guardianUid?.takeIf { it.isNotBlank() }
                        ?: guardianUidFallback?.takeIf { it.isNotBlank() }
                    val resolvedGuardianName = latest.guardianName?.takeIf { it.isNotBlank() }
                        ?: fallbackPolicy.guardianName?.takeIf { it.isNotBlank() }
                        ?: guardianNameFallback?.takeIf { it.isNotBlank() }

                    val finalPolicy = mergeResult.policy.copy(
                        version = nextVersion,
                        updatedAt = nowMs,
                        isSupervised = true,
                        guardianUid = resolvedGuardianUid,
                        guardianName = resolvedGuardianName,
                        guardianPolicySnapshot = null,
                        lastSelfModifiedAt = null,
                        screenAiSchemaVersion = maxOf(
                            latest.screenAiSchemaVersion,
                            DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION
                        )
                    )

                    val patchMap = buildRemoteAiPatchMap(
                        request = request,
                        finalPolicy = finalPolicy,
                        rawCloudSchemaVersion = rawCloudSchemaVersion,
                        resolvedGuardianUid = resolvedGuardianUid,
                        resolvedGuardianName = resolvedGuardianName
                    )

                    transaction.set(docRef, patchMap, SetOptions.merge())
                    val acknowledgedVersion = (data["acknowledgedVersion"] as? Number)?.toLong()
                    AiPolicyMergeOutcome.Merged(
                        policy = finalPolicy,
                        changedFields = mergeResult.changedFields,
                        savedVersion = nextVersion,
                        wardAckConfirmed = AiPolicyPatchMerger.isWardVersionAcknowledged(nextVersion, acknowledgedVersion)
                    )
                }.await()
            }
            if (txOutcome is AiPolicyMergeOutcome.Merged) {
                setLastRemotePushFailureWasOffline(false)
                BlackBoxRecorder.recordCloudSync(
                    appContext,
                    "AI_PATCH_PUSH_SUCCESS",
                    isSuccess = true,
                    details = "wardUid=${AiTelemetryReporter.maskIdentifier(wardUid)}, version=${txOutcome.savedVersion}, fields=${txOutcome.changedFields.joinToString(",")}"
                )
            }
            txOutcome
        } catch (e: TimeoutCancellationException) {
            setLastRemotePushFailureWasOffline(true)
            Timber.tag(TAG).w(e, "Timed out running remote AI policy patch transaction")
            AiPolicyMergeOutcome.Offline
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val offline = isOfflinePushFailure(e, NetworkConnectivityMonitor.isOnlineNow(appContext))
            setLastRemotePushFailureWasOffline(offline)
            Timber.tag(TAG).w(e, "Remote AI policy patch transaction failed (offline=%b)", offline)
            if (offline) AiPolicyMergeOutcome.Offline else AiPolicyMergeOutcome.Error(e.message ?: "transaction_failed", e)
        }
    }

    fun buildRemoteAiPatchMap(
        request: RemoteAiPolicyPatchRequest,
        finalPolicy: DevicePolicyBundle,
        rawCloudSchemaVersion: Int,
        resolvedGuardianUid: String?,
        resolvedGuardianName: String?
    ): MutableMap<String, Any?> {
        val patchMap = mutableMapOf<String, Any?>(
            "version" to finalPolicy.version,
            "updatedAt" to finalPolicy.updatedAt,
            "screenAiSchemaVersion" to finalPolicy.screenAiSchemaVersion,
            "isSupervised" to true,
            "guardianUid" to resolvedGuardianUid,
            "guardianName" to resolvedGuardianName,
            "guardianPolicySnapshot" to null,
            "lastSelfModifiedAt" to null
        )
        if (request.updatedEnabled != null ||
            rawCloudSchemaVersion < DevicePolicyBundle.CURRENT_SCREEN_AI_SCHEMA_VERSION
        ) {
            patchMap[RemoteAiPolicyPatchRequest.FIELD_ENABLED] = finalPolicy.isScreenAiEnabledGlobally
        }
        if (request.updatedProtectionLevel != null) {
            patchMap[RemoteAiPolicyPatchRequest.FIELD_PROTECTION_LEVEL] = finalPolicy.screenAiProtectionLevel
        }
        if (request.updatedSensitivity != null) {
            patchMap[RemoteAiPolicyPatchRequest.FIELD_SENSITIVITY] = finalPolicy.screenAiSensitivity
        }
        if (request.updatedCustomScanPackages != null) {
            patchMap[RemoteAiPolicyPatchRequest.FIELD_CUSTOM_SCAN_PACKAGES] = finalPolicy.customAiScanPackages.toList()
        }
        if (request.updatedExcludedScanPackages != null) {
            patchMap[RemoteAiPolicyPatchRequest.FIELD_EXCLUDED_SCAN_PACKAGES] = finalPolicy.excludedAiScanPackages.toList()
        }
        return patchMap
    }
}
