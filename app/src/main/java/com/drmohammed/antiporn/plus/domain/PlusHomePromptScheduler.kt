package com.drmohammed.antiporn.plus.domain

import android.content.Context
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.plus.data.PlusInstallIdProvider
import com.drmohammed.antiporn.plus.data.PlusKeyValueStore
import com.drmohammed.antiporn.plus.data.SharedPreferencesPlusKeyValueStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

enum class HomePlusPromptState {
    HIDDEN,
    SHOW_INITIAL,
    SHOW_FRIDAY
}

/**
 * Calm scheduler controlling visibility of the Home Hisn Plus promo card.
 * Shows once after 24 hours of Device Owner activation, then once on each Friday
 * until dismissed (never double-showing on the same Friday if Day-1 was a Friday).
 */
class PlusHomePromptScheduler internal constructor(
    private val kvStore: PlusKeyValueStore,
    private val firstDoActivatedAtMsProvider: () -> Long,
    private val nowMsProvider: () -> Long,
    private val timeZoneProvider: () -> TimeZone = { TimeZone.getDefault() }
) {
    constructor(
        context: Context,
        installIdProvider: PlusInstallIdProvider
    ) : this(
        kvStore = SharedPreferencesPlusKeyValueStore(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        ),
        firstDoActivatedAtMsProvider = { installIdProvider.getFirstDeviceOwnerActivatedAtMs() },
        nowMsProvider = { TrustedTimeProvider.currentTimeMillis(context.applicationContext) },
        timeZoneProvider = { TimeZone.getDefault() }
    )

    fun evaluateCurrent(
        isDeviceOwner: Boolean,
        isPlusActive: Boolean,
        hasPendingRequest: Boolean
    ): HomePlusPromptState {
        return evaluate(
            isDeviceOwner = isDeviceOwner,
            isPlusActive = isPlusActive,
            hasPendingRequest = hasPendingRequest,
            firstDoActivatedAtMs = firstDoActivatedAtMsProvider(),
            nowMs = nowMsProvider(),
            timeZone = timeZoneProvider(),
            initialDismissed = kvStore.getBoolean(KEY_INITIAL_DISMISSED, false),
            lastDismissedFridayKey = kvStore.getString(KEY_LAST_DISMISSED_FRIDAY_KEY)
        )
    }

    suspend fun dismissCurrentPrompt(): Boolean = withContext(Dispatchers.IO) {
        val nowMs = nowMsProvider()
        val timeZone = timeZoneProvider()
        val updates = mutableMapOf<String, Any?>(
            KEY_INITIAL_DISMISSED to true
        )
        if (nowMs > 0L) {
            val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
            if (cal.get(Calendar.DAY_OF_WEEK) == Calendar.FRIDAY) {
                updates[KEY_LAST_DISMISSED_FRIDAY_KEY] = formatDateKey(cal)
            }
        }
        val committed = kvStore.commitBatch(updates)
        if (!committed) {
            timber.log.Timber.tag("Hisn_PlusPrompt").w("Failed committing Home Plus prompt dismissal")
        }
        committed
    }

    companion object {
        const val PREFS_NAME = "hisn_plus_home_prompt_prefs"
        const val KEY_INITIAL_DISMISSED = "initial_dismissed"
        const val KEY_LAST_DISMISSED_FRIDAY_KEY = "last_dismissed_friday_key"
        const val INITIAL_DELAY_MS = 86_400_000L

        fun evaluate(
            isDeviceOwner: Boolean,
            isPlusActive: Boolean,
            hasPendingRequest: Boolean,
            firstDoActivatedAtMs: Long,
            nowMs: Long,
            timeZone: TimeZone,
            initialDismissed: Boolean,
            lastDismissedFridayKey: String?
        ): HomePlusPromptState {
            if (!isDeviceOwner || isPlusActive || hasPendingRequest ||
                firstDoActivatedAtMs <= 0L || nowMs <= 0L
            ) {
                return HomePlusPromptState.HIDDEN
            }
            val elapsed = (nowMs - firstDoActivatedAtMs).coerceAtLeast(0L)
            if (elapsed < INITIAL_DELAY_MS) {
                return HomePlusPromptState.HIDDEN
            }
            if (!initialDismissed) {
                return HomePlusPromptState.SHOW_INITIAL
            }
            val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
            if (cal.get(Calendar.DAY_OF_WEEK) == Calendar.FRIDAY) {
                val todayKey = formatDateKey(cal)
                if (todayKey != lastDismissedFridayKey) {
                    return HomePlusPromptState.SHOW_FRIDAY
                }
            }
            return HomePlusPromptState.HIDDEN
        }

        internal fun formatDateKey(calendar: Calendar): String {
            return String.format(
                Locale.US,
                "%04d-%02d-%02d",
                calendar.get(Calendar.YEAR),
                calendar.get(Calendar.MONTH) + 1,
                calendar.get(Calendar.DAY_OF_MONTH)
            )
        }
    }
}
