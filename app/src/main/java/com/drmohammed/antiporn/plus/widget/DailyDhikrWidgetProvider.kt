package com.drmohammed.antiporn.plus.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.view.View
import android.widget.RemoteViews
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.plus.ui.HisnPlusActivity
import com.drmohammed.antiporn.waqfa.data.WaqfaDhikrStatsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.context.GlobalContext
import timber.log.Timber
import java.security.MessageDigest
import java.util.UUID

/**
 * Home screen widget displaying today's live dhikr count from [WaqfaDhikrStatsStore]
 * with a direct "+1" button and cycling dhikr phrases for Hisn Plus subscribers.
 */
class DailyDhikrWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        if (appWidgetIds.isEmpty()) return
        val appContext = context.applicationContext ?: context
        val pendingResult = goAsync()
        PlusWidgetRefresher.resolveScope(appContext).launch(Dispatchers.IO) {
            try {
                renderWidgets(appContext, appWidgetManager, appWidgetIds)
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "Failed updating Daily Dhikr widgets")
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action == ACTION_INCREMENT_DHIKR ||
            action == ACTION_NEXT_PHRASE ||
            action == AppWidgetManager.ACTION_APPWIDGET_UPDATE
        ) {
            val appContext = context.applicationContext ?: context
            val pendingResult = goAsync()
            PlusWidgetRefresher.resolveScope(appContext).launch(Dispatchers.IO) {
                try {
                    handleAsyncAction(appContext, action, intent)
                } catch (t: Throwable) {
                    Timber.tag(TAG).w(t, "Failed handling Daily Dhikr widget action: %s", action)
                } finally {
                    pendingResult.finish()
                }
            }
            return
        }
        super.onReceive(context, intent)
    }

    private suspend fun handleAsyncAction(
        appContext: Context,
        action: String,
        intent: Intent
    ) = actionMutex.withLock {
        val entitlementManager = GlobalContext.getOrNull()?.getOrNull<PlusEntitlementManager>()
        val isPlusActive = entitlementManager?.isPlusActiveNow() ?: false
        val statsStore = resolveDhikrStatsStore(appContext)
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val isMutatingAction = action == ACTION_INCREMENT_DHIKR || action == ACTION_NEXT_PHRASE
        if (isMutatingAction) {
            val expectedToken = getOrCreateActionToken(prefs)
            val suppliedToken = intent.getStringExtra(EXTRA_ACTION_TOKEN)
            val isAuthorized = suppliedToken != null &&
                MessageDigest.isEqual(
                    expectedToken.toByteArray(Charsets.UTF_8),
                    suppliedToken.toByteArray(Charsets.UTF_8)
                )
            if (!isAuthorized) {
                Timber.tag(TAG).w("Ignored unauthorized Daily Dhikr widget action: %s", action)
            } else if (isPlusActive) {
                when (action) {
                    ACTION_INCREMENT_DHIKR -> {
                        statsStore.addCount(1, notifyWidgets = false)
                    }
                    ACTION_NEXT_PHRASE -> {
                        synchronized(phraseLock) {
                            val currentIndex = prefs.getInt(KEY_PHRASE_INDEX, 0)
                            val nextIndex = (currentIndex + 1) % DEFAULT_DHIKR_PHRASE_COUNT
                            prefs.edit().putInt(KEY_PHRASE_INDEX, nextIndex).commit()
                        }
                    }
                }
            }
        }

        val manager = AppWidgetManager.getInstance(appContext) ?: return@withLock
        val ids = intent.getIntArrayExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS)
            ?.takeIf { it.isNotEmpty() }
            ?: manager.getAppWidgetIds(
                ComponentName(appContext, DailyDhikrWidgetProvider::class.java)
            )
        if (ids.isEmpty()) return@withLock
        renderWidgets(appContext, manager, ids)
    }

    private suspend fun renderWidgets(
        appContext: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val entitlementManager = GlobalContext.getOrNull()?.getOrNull<PlusEntitlementManager>()
        val isPlusActive = entitlementManager?.isPlusActiveNow() ?: false
        val statsStore = resolveDhikrStatsStore(appContext)
        val todayCount = if (isPlusActive) {
            statsStore.getStats().todayCount
        } else {
            0
        }
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawPhraseIndex = prefs.getInt(KEY_PHRASE_INDEX, 0)
        val actionToken = getOrCreateActionToken(prefs)
        val state = resolveDhikrWidgetState(
            isPlusActive = isPlusActive,
            todayCount = todayCount,
            rawPhraseIndex = rawPhraseIndex,
            phraseCount = PHRASE_RES_IDS.size
        )

        for (widgetId in appWidgetIds) {
            val views = buildRemoteViews(appContext, widgetId, state, actionToken)
            appWidgetManager.updateAppWidget(widgetId, views)
        }
    }

    private fun buildRemoteViews(
        context: Context,
        widgetId: Int,
        state: DhikrWidgetUiState,
        actionToken: String
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_daily_dhikr)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        when (state) {
            is DhikrWidgetUiState.LockedFree -> {
                views.setViewVisibility(R.id.widget_dhikr_count, View.GONE)
                views.setViewVisibility(R.id.widget_dhikr_plus_badge, View.VISIBLE)
                views.setTextViewText(
                    R.id.widget_dhikr_phrase,
                    context.getString(R.string.widget_dhikr_subtitle_locked)
                )
                views.setTextViewText(
                    R.id.widget_dhikr_action_btn,
                    context.getString(R.string.widget_plus_locked_cta)
                )
                val plusIntent = Intent(context, HisnPlusActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val pi = PendingIntent.getActivity(context, widgetId + REQ_OFFSET_LOCKED, plusIntent, flags)
                views.setOnClickPendingIntent(R.id.widget_dhikr_root, pi)
                views.setOnClickPendingIntent(R.id.widget_dhikr_header, pi)
                views.setOnClickPendingIntent(R.id.widget_dhikr_phrase, pi)
                views.setOnClickPendingIntent(R.id.widget_dhikr_action_btn, pi)
            }

            is DhikrWidgetUiState.Active -> {
                views.setViewVisibility(R.id.widget_dhikr_count, View.VISIBLE)
                views.setViewVisibility(R.id.widget_dhikr_plus_badge, View.GONE)
                views.setTextViewText(
                    R.id.widget_dhikr_count,
                    context.getString(R.string.widget_dhikr_count_format, state.todayCount)
                )
                val phraseRes = PHRASE_RES_IDS[state.phraseIndex]
                views.setTextViewText(R.id.widget_dhikr_phrase, context.getString(phraseRes))
                views.setTextViewText(
                    R.id.widget_dhikr_action_btn,
                    context.getString(R.string.widget_dhikr_cta_plus_one)
                )

                val mainIntent = Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val mainPi = PendingIntent.getActivity(context, widgetId + REQ_OFFSET_MAIN, mainIntent, flags)
                views.setOnClickPendingIntent(R.id.widget_dhikr_header, mainPi)

                val nextPhraseIntent = Intent(context, DailyDhikrWidgetProvider::class.java).apply {
                    action = ACTION_NEXT_PHRASE
                    putExtra(EXTRA_ACTION_TOKEN, actionToken)
                }
                val nextPhrasePi = PendingIntent.getBroadcast(
                    context,
                    widgetId + REQ_OFFSET_PHRASE,
                    nextPhraseIntent,
                    flags
                )
                views.setOnClickPendingIntent(R.id.widget_dhikr_phrase, nextPhrasePi)

                val incrementIntent = Intent(context, DailyDhikrWidgetProvider::class.java).apply {
                    action = ACTION_INCREMENT_DHIKR
                    putExtra(EXTRA_ACTION_TOKEN, actionToken)
                }
                val incrementPi = PendingIntent.getBroadcast(
                    context,
                    widgetId + REQ_OFFSET_INC,
                    incrementIntent,
                    flags
                )
                views.setOnClickPendingIntent(R.id.widget_dhikr_action_btn, incrementPi)
            }
        }
        return views
    }

    private fun resolveDhikrStatsStore(appContext: Context): WaqfaDhikrStatsStore {
        return GlobalContext.getOrNull()?.getOrNull<WaqfaDhikrStatsStore>()
            ?: WaqfaDhikrStatsStore(appContext)
    }

    private fun getOrCreateActionToken(prefs: SharedPreferences): String =
        synchronized(phraseLock) {
            val existing = prefs.getString(KEY_ACTION_TOKEN, null)
            if (!existing.isNullOrBlank()) return@synchronized existing
            val created = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_ACTION_TOKEN, created).commit()
            created
        }

    companion object {
        private const val TAG = "Hisn_DailyDhikrWidget"
        private const val PREFS_NAME = "hisn_plus_dhikr_widget"
        private const val KEY_PHRASE_INDEX = "phrase_index"
        private const val KEY_ACTION_TOKEN = "widget_action_token"
        private const val EXTRA_ACTION_TOKEN = "com.drmohammed.antiporn.plus.widget.EXTRA_ACTION_TOKEN"
        private const val REQ_OFFSET_LOCKED = 51_000
        private const val REQ_OFFSET_MAIN = 52_000
        private const val REQ_OFFSET_PHRASE = 53_000
        private const val REQ_OFFSET_INC = 54_000

        private val phraseLock = Any()
        private val actionMutex = Mutex()

        const val ACTION_INCREMENT_DHIKR = "com.drmohammed.antiporn.plus.widget.ACTION_INCREMENT_DHIKR"
        const val ACTION_NEXT_PHRASE = "com.drmohammed.antiporn.plus.widget.ACTION_NEXT_PHRASE"

        private val PHRASE_RES_IDS = intArrayOf(
            R.string.widget_dhikr_phrase_0,
            R.string.widget_dhikr_phrase_1,
            R.string.widget_dhikr_phrase_2,
            R.string.widget_dhikr_phrase_3
        )
    }
}
