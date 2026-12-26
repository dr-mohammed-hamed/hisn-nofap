package com.drmohammed.antiporn.plus.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.drmohammed.antiporn.AntiPornApplication
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import timber.log.Timber

/**
 * Safe non-blocking dispatcher for refreshing Hisn Plus home screen widgets.
 * Queries active widget IDs first and avoids broadcasting when no instances are pinned.
 */
object PlusWidgetRefresher {

    private const val TAG = "Hisn_PlusWidgetRefresh"
    private val fallbackExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Timber.tag(TAG).w(throwable, "Unhandled error in PlusWidgetRefresher fallbackScope")
    }
    private val fallbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + fallbackExceptionHandler)

    fun refreshAll(context: Context) {
        refreshEmergencyWidgets(context)
        refreshDhikrWidgets(context)
    }

    fun refreshEmergencyWidgets(context: Context) {
        dispatchUpdate(context, EmergencyFortressWidgetProvider::class.java)
    }

    fun refreshDhikrWidgets(context: Context) {
        dispatchUpdate(context, DailyDhikrWidgetProvider::class.java)
    }

    internal fun resolveScope(context: Context): CoroutineScope {
        val appContext = context.applicationContext ?: context
        return (appContext as? AntiPornApplication)?.applicationScope ?: fallbackScope
    }

    private fun dispatchUpdate(context: Context, providerClass: Class<*>) {
        runCatching {
            val appContext = context.applicationContext ?: context
            val manager = AppWidgetManager.getInstance(appContext) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(appContext, providerClass))
            if (ids.isEmpty()) return
            val intent = Intent(appContext, providerClass).apply {
                action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
            }
            appContext.sendBroadcast(intent)
        }.onFailure { t ->
            Timber.tag(TAG).d(t, "Skipped widget refresh for %s", providerClass.simpleName)
        }
    }
}
