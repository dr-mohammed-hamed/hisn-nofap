package com.drmohammed.antiporn.plus.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.fortress.engine.FortressSessionController
import com.drmohammed.antiporn.fortress.model.FortressProfile
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.plus.ui.HisnPlusActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import timber.log.Timber

/**
 * Home screen widget providing 1-tap launch into the Emergency Fortress confirmation dialog
 * for Hisn Plus subscribers, or a live remaining-time indicator while active.
 */
class EmergencyFortressWidgetProvider : AppWidgetProvider() {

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
                updateWidgets(appContext, appWidgetManager, appWidgetIds)
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "Failed updating Emergency Fortress widgets")
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == AppWidgetManager.ACTION_APPWIDGET_UPDATE) {
            val appContext = context.applicationContext ?: context
            val manager = AppWidgetManager.getInstance(appContext)
            val ids = intent.getIntArrayExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS)
                ?.takeIf { it.isNotEmpty() }
                ?: manager?.getAppWidgetIds(
                    ComponentName(appContext, EmergencyFortressWidgetProvider::class.java)
                )
            if (manager != null && ids != null && ids.isNotEmpty()) {
                onUpdate(appContext, manager, ids)
                return
            }
        }
        super.onReceive(context, intent)
    }

    private fun updateWidgets(
        appContext: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val state = readCurrentState(appContext)
        for (widgetId in appWidgetIds) {
            val views = buildRemoteViews(appContext, widgetId, state)
            appWidgetManager.updateAppWidget(widgetId, views)
        }
    }

    private fun readCurrentState(appContext: Context): EmergencyWidgetUiState {
        val entitlementManager = GlobalContext.getOrNull()?.getOrNull<PlusEntitlementManager>()
        val isPlusActive = entitlementManager?.isPlusActiveNow() ?: false
        val session = runCatching {
            FortressSessionController.getActiveSession(appContext)
        }.getOrNull()
        val activeEmergencySession = session?.takeIf {
            it.isEmergency || it.fortressId == FortressProfile.EMERGENCY_FORTRESS_ID
        }
        val configuredDuration = runCatching {
            PolicyRepository.getInstance(appContext)
                .getCurrentPolicy()
                .fortressesConfig
                .findById(FortressProfile.EMERGENCY_FORTRESS_ID)
                ?.durationMinutes
        }.getOrNull() ?: FortressProfile.DEFAULT_EMERGENCY_DURATION_MINUTES

        return resolveEmergencyWidgetState(
            isPlusActive = isPlusActive,
            isEmergencyActive = activeEmergencySession != null,
            remainingMs = activeEmergencySession?.remainingMs ?: 0L,
            configuredDurationMinutes = configuredDuration
        )
    }

    private fun buildRemoteViews(
        context: Context,
        widgetId: Int,
        state: EmergencyWidgetUiState
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_emergency_fortress)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        when (state) {
            is EmergencyWidgetUiState.LockedFree -> {
                views.setViewVisibility(R.id.widget_emergency_plus_badge, View.VISIBLE)
                views.setTextViewText(
                    R.id.widget_emergency_subtitle,
                    context.getString(R.string.widget_emergency_subtitle_locked)
                )
                views.setTextViewText(
                    R.id.widget_emergency_action_btn,
                    context.getString(R.string.widget_plus_locked_cta)
                )
                views.setInt(
                    R.id.widget_emergency_action_btn,
                    "setBackgroundResource",
                    R.drawable.bg_widget_plus_button
                )
                val plusIntent = Intent(context, HisnPlusActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val pi = PendingIntent.getActivity(context, widgetId + REQ_OFFSET_LOCKED, plusIntent, flags)
                views.setOnClickPendingIntent(R.id.widget_emergency_root, pi)
                views.setOnClickPendingIntent(R.id.widget_emergency_action_btn, pi)
            }

            is EmergencyWidgetUiState.Active -> {
                views.setViewVisibility(R.id.widget_emergency_plus_badge, View.GONE)
                views.setTextViewText(
                    R.id.widget_emergency_subtitle,
                    context.getString(R.string.widget_emergency_subtitle_active, state.remainingMinutes)
                )
                views.setTextViewText(
                    R.id.widget_emergency_action_btn,
                    context.getString(R.string.widget_emergency_cta_active)
                )
                views.setInt(
                    R.id.widget_emergency_action_btn,
                    "setBackgroundResource",
                    R.drawable.bg_widget_plus_button
                )
                val mainIntent = Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val pi = PendingIntent.getActivity(context, widgetId + REQ_OFFSET_ACTIVE, mainIntent, flags)
                views.setOnClickPendingIntent(R.id.widget_emergency_root, pi)
                views.setOnClickPendingIntent(R.id.widget_emergency_action_btn, pi)
            }

            is EmergencyWidgetUiState.Ready -> {
                views.setViewVisibility(R.id.widget_emergency_plus_badge, View.GONE)
                views.setTextViewText(
                    R.id.widget_emergency_subtitle,
                    context.getString(R.string.widget_emergency_subtitle_ready, state.durationMinutes)
                )
                views.setTextViewText(
                    R.id.widget_emergency_action_btn,
                    context.getString(R.string.widget_emergency_cta_ready)
                )
                views.setInt(
                    R.id.widget_emergency_action_btn,
                    "setBackgroundResource",
                    R.drawable.bg_widget_plus_danger_button
                )
                val confirmIntent = Intent(context, EmergencyFortressWidgetConfirmActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val pi = PendingIntent.getActivity(context, widgetId + REQ_OFFSET_READY, confirmIntent, flags)
                views.setOnClickPendingIntent(R.id.widget_emergency_root, pi)
                views.setOnClickPendingIntent(R.id.widget_emergency_action_btn, pi)
            }
        }
        return views
    }

    companion object {
        private const val TAG = "Hisn_EmergencyWidget"
        private const val REQ_OFFSET_LOCKED = 41_000
        private const val REQ_OFFSET_ACTIVE = 42_000
        private const val REQ_OFFSET_READY = 43_000
    }
}
