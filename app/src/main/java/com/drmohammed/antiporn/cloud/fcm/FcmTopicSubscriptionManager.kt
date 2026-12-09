package com.drmohammed.antiporn.cloud.fcm

import android.content.Context
import com.drmohammed.antiporn.core.locale.AppLanguage
import com.drmohammed.antiporn.core.locale.AppLocaleManager
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import timber.log.Timber
import java.util.Locale

/**
 * Manages Firebase Cloud Messaging topic subscriptions for global and language-segmented
 * broadcast announcements, with non-GMS safety and WorkManager retry fallback.
 */
object FcmTopicSubscriptionManager {

    private const val TAG = "AntiPorn_FcmTopics"

    const val TOPIC_ALL_USERS = "all_users"
    const val TOPIC_LANG_AR = "lang_ar"
    const val TOPIC_LANG_EN = "lang_en"

    const val PREFS_NAME = "antiporn_fcm_topics_prefs"
    const val KEY_ALL_USERS_SYNCED = "key_all_users_synced"
    const val KEY_SYNCED_LANG_TOPIC = "key_synced_lang_topic"
    const val KEY_TOPICS_VERSION = "key_topics_version"
    const val CURRENT_TOPICS_VERSION = 1

    private val syncScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val syncMutex = Mutex()

    /**
     * Resolves the target language topic ([TOPIC_LANG_AR] or [TOPIC_LANG_EN]) from the
     * user's selected in-app language, falling back to the device locale when set to system.
     */
    fun resolveDesiredLanguageTopic(context: Context): String {
        val selectedLanguage = AppLocaleManager.getSelectedLanguage(context)
        val contextLanguage = runCatching {
            val locales = context.resources.configuration.locales
            if (!locales.isEmpty) locales.get(0)?.language else null
        }.getOrNull()
        return resolveDesiredLanguageTopic(
            selectedLanguage = selectedLanguage,
            contextLanguage = contextLanguage,
            defaultLocaleLanguage = Locale.getDefault().language
        )
    }

    internal fun resolveDesiredLanguageTopic(
        selectedLanguage: AppLanguage,
        contextLanguage: String?,
        defaultLocaleLanguage: String
    ): String {
        return when (selectedLanguage) {
            AppLanguage.ARABIC -> TOPIC_LANG_AR
            AppLanguage.ENGLISH -> TOPIC_LANG_EN
            AppLanguage.SYSTEM -> {
                val systemLang = contextLanguage ?: defaultLocaleLanguage
                if (systemLang.startsWith("ar", ignoreCase = true)) {
                    TOPIC_LANG_AR
                } else {
                    TOPIC_LANG_EN
                }
            }
        }
    }

    /**
     * Asynchronously synchronizes FCM topic subscriptions on [Dispatchers.IO].
     * Schedules [FcmTopicSyncWorker] if synchronization fails.
     */
    fun syncTopicsAsync(context: Context, force: Boolean = false) {
        val appContext = context.applicationContext
        syncScope.launch {
            val synced = syncTopicsSuspend(appContext, force)
            if (!synced) {
                FcmTopicSyncWorker.schedule(appContext)
            }
        }
    }

    /**
     * Synchronizes FCM topic subscriptions ([TOPIC_ALL_USERS] and the resolved language topic).
     * Returns `true` if topics are up to date or successfully synced, `false` otherwise.
     */
    suspend fun syncTopicsSuspend(context: Context, force: Boolean = false): Boolean {
        val appContext = context.applicationContext
        return syncMutex.withLock {
            val hasFirebaseApp = runCatching {
                FirebaseApp.getApps(appContext).isNotEmpty()
            }.getOrDefault(false)
            if (!hasFirebaseApp) {
                Timber.tag(TAG).w("FirebaseApp is not initialized; skipping FCM topic sync")
                return@withLock false
            }

            val messaging = runCatching {
                FirebaseMessaging.getInstance()
            }.getOrNull()
            if (messaging == null) {
                Timber.tag(TAG).w("FirebaseMessaging unavailable (non-GMS or disabled); skipping topic sync")
                return@withLock false
            }

            val desiredLangTopic = resolveDesiredLanguageTopic(appContext)
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val storedVersion = prefs.getInt(KEY_TOPICS_VERSION, 0)
            val allUsersSynced = prefs.getBoolean(KEY_ALL_USERS_SYNCED, false)
            val previousLangTopic = prefs.getString(KEY_SYNCED_LANG_TOPIC, null)

            if (!force &&
                storedVersion == CURRENT_TOPICS_VERSION &&
                allUsersSynced &&
                previousLangTopic == desiredLangTopic
            ) {
                return@withLock true
            }

            try {
                messaging.subscribeToTopic(TOPIC_ALL_USERS).await()

                val oppositeLangTopic = if (desiredLangTopic == TOPIC_LANG_AR) {
                    TOPIC_LANG_EN
                } else {
                    TOPIC_LANG_AR
                }

                if (previousLangTopic == null || previousLangTopic != desiredLangTopic) {
                    if (previousLangTopic != null && previousLangTopic != oppositeLangTopic) {
                        messaging.unsubscribeFromTopic(previousLangTopic).await()
                    }
                    messaging.unsubscribeFromTopic(oppositeLangTopic).await()
                }

                messaging.subscribeToTopic(desiredLangTopic).await()

                prefs.edit()
                    .putBoolean(KEY_ALL_USERS_SYNCED, true)
                    .putString(KEY_SYNCED_LANG_TOPIC, desiredLangTopic)
                    .putInt(KEY_TOPICS_VERSION, CURRENT_TOPICS_VERSION)
                    .commit()

                Timber.tag(TAG).i("Synced FCM topics: $TOPIC_ALL_USERS, $desiredLangTopic")
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed to sync FCM topics (desired=$desiredLangTopic)")
                false
            }
        }
    }
}
