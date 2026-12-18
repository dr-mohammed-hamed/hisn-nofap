package com.drmohammed.antiporn.telemetry

import android.content.ComponentName
import android.content.Context
import android.content.IntentFilter

/**
 * Domain bridge for Android Enterprise persistent preferred activity bindings
 * (e.g. scoped Telegram deep-link routing without affecting unrelated websites).
 */
interface SafeDpmPreferredActivityBridge : SafeDpmBaseGateway {

    fun addPersistentPreferredActivityBlocking(
        context: Context,
        filter: IntentFilter,
        activity: ComponentName,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "addPersistentPreferredActivity",
        metadata = "activity=${activity.flattenToShortString()}"
    ) { dpm, admin ->
        dpm.addPersistentPreferredActivity(admin, filter, activity)
    }

    fun clearPackagePersistentPreferredActivitiesBlocking(
        context: Context,
        packageName: String,
        tag: String = BlackBoxRecorder.TAG_DPM
    ): DpmExecutionResult<Unit> = executeBlocking(
        context = context,
        tag = tag,
        actionName = "clearPackagePersistentPreferredActivities",
        metadata = "pkg=$packageName"
    ) { dpm, admin ->
        dpm.clearPackagePersistentPreferredActivities(admin, packageName)
    }
}
