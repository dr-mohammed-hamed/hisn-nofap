package com.drmohammed.antiporn.shields

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.enterprise.feedback.KeyedAppState
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

enum class KspFeedbackCategory {
    NONE,
    SUCCESS,
    LICENSE_NETWORK_ERROR,
    SCHEMA_ERROR,
    OTHER_ERROR
}

data class KspFeedbackSnapshot(
    val category: KspFeedbackCategory = KspFeedbackCategory.NONE,
    val errorCode: String = "",
    val key: String = "",
    val message: String = "",
    val updatedAtMs: Long = 0L
)

/**
 * Lightweight local store for the latest Samsung Knox Service Plugin (KSP) feedback state
 * so UI surfaces can display actionable recovery guidance without reading BlackBox logs.
 */
object KspFeedbackStore {

    private const val TAG = "KspFeedbackStore"
    private const val PREFS_NAME = "hisn_ksp_feedback_prefs"
    private const val KEY_CATEGORY = "last_category"
    private const val KEY_ERROR_CODE = "last_error_code"
    private const val KEY_STATE_KEY = "last_state_key"
    private const val KEY_MESSAGE = "last_message"
    private const val KEY_UPDATED_AT = "last_updated_at"
    private const val MAX_STORED_MESSAGE_LEN = 240

    private val _feedbackVersion = MutableStateFlow(0L)
    val feedbackVersion: StateFlow<Long> = _feedbackVersion.asStateFlow()

    private val ERROR_CODE_REGEX = Regex("""\[(\d{4,6})\]""")

    internal fun classifyFeedback(
        isError: Boolean,
        key: String?,
        message: String?,
        data: String?
    ): Pair<KspFeedbackCategory, String> {
        if (!isError) {
            return KspFeedbackCategory.SUCCESS to ""
        }
        val combined = listOfNotNull(key, message, data).joinToString(" ")
        val extractedCode = extractErrorCode(data, message)
        val isNetworkLicenseError = extractedCode == "13008" ||
            combined.contains("ERROR_NETWORK_GENERAL", ignoreCase = true) ||
            (combined.contains("kpePartnerLicenseKey", ignoreCase = true) &&
                combined.contains("network", ignoreCase = true))
        if (isNetworkLicenseError) {
            return KspFeedbackCategory.LICENSE_NETWORK_ERROR to (extractedCode.ifBlank { "13008" })
        }
        val isSchemaError = extractedCode == "12001" ||
            combined.contains("Mandatory field", ignoreCase = true)
        if (isSchemaError) {
            return KspFeedbackCategory.SCHEMA_ERROR to (extractedCode.ifBlank { "12001" })
        }
        return KspFeedbackCategory.OTHER_ERROR to extractedCode
    }

    internal fun extractErrorCode(data: String?, message: String?): String {
        val trimmedData = data?.trim().orEmpty()
        if (trimmedData.matches(Regex("""^\d{4,6}$"""))) {
            return trimmedData
        }
        val bracketMatch = message?.let { ERROR_CODE_REGEX.find(it)?.groupValues?.getOrNull(1) }
        if (!bracketMatch.isNullOrBlank()) {
            return bracketMatch
        }
        val dataMatch = Regex("""\b(\d{4,6})\b""").find(trimmedData)?.groupValues?.getOrNull(1)
        return dataMatch.orEmpty()
    }

    fun recordState(
        context: Context,
        severity: Int,
        key: String?,
        message: String?,
        data: String?,
        nowMs: Long? = null
    ) {
        val isError = severity == KeyedAppState.SEVERITY_ERROR
        val (category, errorCode) = classifyFeedback(isError, key, message, data)
        val safeMsg = message.orEmpty().replace("\r", " ").replace("\n", " ").trim()
            .take(MAX_STORED_MESSAGE_LEN)
        try {
            val appContext = context.applicationContext ?: context
            val timestamp = nowMs ?: TrustedTimeProvider.currentTimeMillis(appContext)
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_CATEGORY, category.name)
                .putString(KEY_ERROR_CODE, errorCode)
                .putString(KEY_STATE_KEY, key.orEmpty().take(80))
                .putString(KEY_MESSAGE, safeMsg)
                .putLong(KEY_UPDATED_AT, timestamp)
                .apply()
            _feedbackVersion.value = _feedbackVersion.value + 1L
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed persisting KSP feedback snapshot")
        }
    }

    fun readLatest(context: Context): KspFeedbackSnapshot {
        return try {
            val appContext = context.applicationContext ?: context
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val rawCat = prefs.getString(KEY_CATEGORY, KspFeedbackCategory.NONE.name)
            val category = runCatching { KspFeedbackCategory.valueOf(rawCat.orEmpty()) }
                .getOrDefault(KspFeedbackCategory.NONE)
            KspFeedbackSnapshot(
                category = category,
                errorCode = prefs.getString(KEY_ERROR_CODE, "").orEmpty(),
                key = prefs.getString(KEY_STATE_KEY, "").orEmpty(),
                message = prefs.getString(KEY_MESSAGE, "").orEmpty(),
                updatedAtMs = prefs.getLong(KEY_UPDATED_AT, 0L)
            )
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed reading KSP feedback snapshot")
            KspFeedbackSnapshot()
        }
    }

    fun clear(context: Context) {
        try {
            val appContext = context.applicationContext ?: context
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .apply()
            _feedbackVersion.value = _feedbackVersion.value + 1L
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed clearing KSP feedback snapshot")
        }
    }

    @VisibleForTesting
    internal fun isSuccessForGalaxyStore(severity: Int, key: String?, message: String?): Boolean {
        if (severity == KeyedAppState.SEVERITY_ERROR) return false
        val k = key.orEmpty()
        val m = message.orEmpty()
        return KspPolicySchemaMapper.isGalaxyStoreKeyOrTitle(k) ||
            KspPolicySchemaMapper.isGalaxyStoreKeyOrTitle(m)
    }
}
