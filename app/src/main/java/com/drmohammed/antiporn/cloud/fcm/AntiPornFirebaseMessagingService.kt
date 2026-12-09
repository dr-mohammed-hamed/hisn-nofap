package com.drmohammed.antiporn.cloud.fcm

import android.content.Context
import android.util.Log
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.ApprovalRepository
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.notification.broadcast.BroadcastAnnouncementHandler
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.notification.model.NotificationCategory
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

/**
 * High-Priority Silent FCM service for instant background wake-up and remote policy enforcement.
 * Handled with Device Owner privileges to bypass Doze mode and OEM battery restrictions.
 */
class AntiPornFirebaseMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        Log.i(TAG, "New FCM Token received: $token")
        persistToken(applicationContext, token)
        FcmTopicSubscriptionManager.syncTopicsAsync(applicationContext, force = true)
        fcmScope.launch {
            uploadFcmToken(token)
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)
        val data = remoteMessage.data
        Log.i(TAG, "FCM message received with data: $data")

        val action = data["action"]

        when (action) {
            ACTION_POLICY_UPDATE -> {
                Log.i(TAG, "Processing high-priority silent POLICY_UPDATE")
                val policyJson = data["policy_json"]
                if (!policyJson.isNullOrBlank()) {
                    try {
                        val bundle = DevicePolicyBundle.fromJson(policyJson)
                        PolicyRepository.getInstance(applicationContext).updateLocalPolicyAndEnforce(bundle)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error deserializing policy from FCM payload", e)
                        // Fallback: trigger fresh pull from Firestore
                        PolicyRepository.getInstance(applicationContext).startFirestoreSync()
                    }
                } else {
                    PolicyRepository.getInstance(applicationContext).startFirestoreSync()
                }

                try {
                    val localizedCtx = applicationContext.withAppLocale()
                    AppNotificationManager.getInstance(applicationContext).postEventNotification(
                        category = NotificationCategory.GUARDIAN,
                        title = localizedCtx.getString(R.string.notif_policy_update_title),
                        message = localizedCtx.getString(R.string.notif_policy_update_msg),
                        dedupKey = "policy_update_fcm",
                        cooldownMs = 60_000L,
                        actionType = NotificationActionType.NONE,
                        postSystemNotification = false
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Error posting policy update notification", e)
                }
            }

            ACTION_APPROVAL_RESPONSE -> {
                val packageName = data["package_name"] ?: return
                val status = data["status"] ?: return
                val decidedBy = data["decided_by"]
                Log.i(TAG, "Processing APPROVAL_RESPONSE for $packageName with status $status")

                val isApproved = status.equals("APPROVED", ignoreCase = true)
                if (isApproved) {
                    ApprovalRepository.getInstance(applicationContext).unsuspendAndApprove(
                        packageName = packageName,
                        decidedBy = decidedBy,
                        syncToCloud = false
                    )
                } else {
                    // Stays suspended and record rejection in local SQLite
                    ApprovalRepository.getInstance(applicationContext).recordRejection(
                        packageName = packageName,
                        decidedBy = decidedBy,
                        syncToCloud = false
                    )
                    Log.i(TAG, "Application $packageName rejection recorded from $decidedBy")
                }
            }

            ACTION_OTA_CHECK_UPDATE, ACTION_TRIGGER_OTA_UPDATE -> {
                Log.i(TAG, "Processing OTA update trigger ($action) from FCM asynchronously")
                com.drmohammed.antiporn.ota.repository.OtaRepository.getInstance(applicationContext)
                    .checkForUpdatesAndAutoInstallAsync(applicationContext)
            }

            else -> {
                if (BroadcastAnnouncementHandler.isBroadcastMessage(remoteMessage)) {
                    BroadcastAnnouncementHandler.handleForegroundOrDataMessage(applicationContext, remoteMessage)
                    return
                }
                Log.d(TAG, "Unhandled FCM action: $action")
            }
        }
    }

    private suspend fun uploadFcmToken(token: String) {
        tokenUploadMutex.withLock {
            try {
                if (!com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(applicationContext)) {
                    Log.d(TAG, "Cloud sync is disabled; skipping FCM token upload (token persisted locally)")
                    return@withLock
                }
                val uid = FirebaseAuth.getInstance().currentUser?.uid
                if (uid.isNullOrBlank()) {
                    Log.d(TAG, "No authenticated Firebase user; deferring FCM token upload until sign-in")
                    return@withLock
                }
                val maskedUid = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(uid)
                val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val currentPairKey = "$uid:$token"
                if (prefs.getString(KEY_LAST_SYNCED_TOKEN_UID, null) == currentPairKey) {
                    Log.d(TAG, "FCM token already synced for UID $maskedUid; skipping redundant write")
                    return@withLock
                }
                FirebaseFirestore.getInstance().collection("users").document(uid)
                    .set(
                        mapOf("fcmToken" to token, "tokenUpdatedAt" to System.currentTimeMillis()),
                        SetOptions.merge()
                    ).await()
                prefs.edit().putString(KEY_LAST_SYNCED_TOKEN_UID, currentPairKey).apply()
                Log.i(TAG, "Updated FCM token in Firestore for UID $maskedUid")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e(TAG, "Error updating FCM token in Firestore", e)
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_FCM"
        private val fcmScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        private val tokenUploadMutex = kotlinx.coroutines.sync.Mutex()
        const val PREFS_NAME = "antiporn_fcm_prefs"
        const val KEY_FCM_TOKEN = "key_fcm_token"
        const val KEY_LAST_SYNCED_TOKEN_UID = "key_last_synced_token_uid"
        const val ACTION_POLICY_UPDATE = "POLICY_UPDATE"
        const val ACTION_APPROVAL_RESPONSE = "APPROVAL_RESPONSE"
        const val ACTION_OTA_CHECK_UPDATE = "OTA_CHECK_UPDATE"
        const val ACTION_TRIGGER_OTA_UPDATE = "TRIGGER_OTA_UPDATE"

        fun persistToken(context: Context, token: String) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_FCM_TOKEN, token).apply()
            Log.d(TAG, "Persisted new FCM token in SharedPreferences")
        }

        fun getPersistedToken(context: Context): String? {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getString(KEY_FCM_TOKEN, null)
        }

        fun syncPersistedToken(context: Context, uid: String) {
            val token = getPersistedToken(context) ?: return
            val appContext = context.applicationContext
            if (!com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(appContext)) {
                return
            }
            val maskedUid = com.drmohammed.antiporn.telemetry.AiTelemetryReporter.maskIdentifier(uid)
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val currentPairKey = "$uid:$token"
            if (prefs.getString(KEY_LAST_SYNCED_TOKEN_UID, null) == currentPairKey) {
                // Token already synced to Firestore for this UID; skip redundant cloud write
                return
            }
            fcmScope.launch {
                tokenUploadMutex.withLock {
                    try {
                        if (!com.drmohammed.antiporn.cloud.CloudSyncManager.isCloudSyncEnabled(appContext)) {
                            return@withLock
                        }
                        if (prefs.getString(KEY_LAST_SYNCED_TOKEN_UID, null) == currentPairKey) {
                            return@withLock
                        }
                        FirebaseFirestore.getInstance().collection("users").document(uid)
                            .set(
                                mapOf("fcmToken" to token, "tokenUpdatedAt" to System.currentTimeMillis()),
                                SetOptions.merge()
                            ).await()
                        prefs.edit().putString(KEY_LAST_SYNCED_TOKEN_UID, currentPairKey).apply()
                        Log.i(TAG, "Uploaded persisted FCM token to Firestore for UID $maskedUid")
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        Log.e(TAG, "Error uploading persisted FCM token to Firestore", e)
                    }
                }
            }
        }
    }
}
