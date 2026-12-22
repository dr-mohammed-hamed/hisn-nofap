package com.drmohammed.antiporn.ui.control.gate.engine

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.analytics.ui.AppGroupsActivity
import com.drmohammed.antiporn.fortress.ui.FortressEditorActivity
import com.drmohammed.antiporn.fortress.ui.FortressesListActivity
import com.drmohammed.antiporn.hiddenbrowser.ui.HiddenBrowserShieldSettingsActivity
import com.drmohammed.antiporn.pageshield.ui.PageShieldSettingsActivity
import com.drmohammed.antiporn.provisioning.ui.SystemAppsManagerActivity
import com.drmohammed.antiporn.ui.accountability.RemoteAppManagerActivity
import com.drmohammed.antiporn.ui.control.curfew.CurfewSettingsActivity
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.other.OtherSettingsActivity
import com.drmohammed.antiporn.ui.control.web.WebFilterSettingsActivity
import com.drmohammed.antiporn.waqfa.ui.settings.WaqfaSettingsActivity
import com.drmohammed.antiporn.wordshield.ui.WordShieldSettingsActivity
import java.util.WeakHashMap

/**
 * Tracks foreground lifecycle of local Self-Control sub-screen activities so verified access
 * grants remain active while the user navigates within a section (and across rotations or
 * brief System Settings roundtrips) and are immediately revoked on return to [MainActivity].
 */
class SelfControlSessionTracker(
    private val lockStore: SelfControlLockStore
) : Application.ActivityLifecycleCallbacks {

    private val trackedActivities = WeakHashMap<Activity, SelfControlSection>()

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityStarted(activity: Activity) {
        if (activity is MainActivity) {
            lockStore.revokeVerifiedAccessWindow()
            return
        }
        val section = resolveLocalSection(activity) ?: return
        if (trackedActivities.containsKey(activity)) return
        if (lockStore.beginVerifiedActivitySession(section)) {
            trackedActivities[activity] = section
        }
    }

    override fun onActivityResumed(activity: Activity) = Unit

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) {
        trackedActivities.remove(activity)?.let { lockStore.endVerifiedActivitySession(it) }
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    override fun onActivityDestroyed(activity: Activity) {
        trackedActivities.remove(activity)?.let { lockStore.endVerifiedActivitySession(it) }
    }

    private fun resolveLocalSection(activity: Activity): SelfControlSection? {
        val intent = activity.intent
        return when (activity) {
            is FortressesListActivity ->
                if (intent?.getBooleanExtra(FortressesListActivity.EXTRA_IS_REMOTE, false) == true) null
                else SelfControlSection.FORTRESSES
            is FortressEditorActivity ->
                if (intent?.getBooleanExtra(FortressesListActivity.EXTRA_IS_REMOTE, false) == true) null
                else SelfControlSection.FORTRESSES
            is CurfewSettingsActivity ->
                if (intent?.getBooleanExtra(CurfewSettingsActivity.EXTRA_IS_REMOTE, false) == true) null
                else SelfControlSection.CURFEW
            is WebFilterSettingsActivity ->
                if (intent?.getBooleanExtra(WebFilterSettingsActivity.EXTRA_IS_REMOTE, false) == true) null
                else SelfControlSection.WEB_FILTER
            is RemoteAppManagerActivity ->
                if (intent?.getBooleanExtra(RemoteAppManagerActivity.EXTRA_IS_LOCAL, false) == true) {
                    SelfControlSection.APP_MANAGER
                } else {
                    null
                }
            is AppGroupsActivity -> SelfControlSection.APP_MANAGER
            is SystemAppsManagerActivity ->
                if (intent?.getBooleanExtra(SystemAppsManagerActivity.EXTRA_FROM_APP_MANAGER, false) == true) {
                    SelfControlSection.APP_MANAGER
                } else {
                    null
                }
            is WaqfaSettingsActivity ->
                if (intent?.getBooleanExtra(WaqfaSettingsActivity.EXTRA_IS_REMOTE, false) == true) null
                else SelfControlSection.WAQFA
            is PageShieldSettingsActivity ->
                if (intent?.getBooleanExtra(PageShieldSettingsActivity.EXTRA_IS_REMOTE, false) == true) null
                else SelfControlSection.PAGE_SHIELD
            is HiddenBrowserShieldSettingsActivity ->
                if (intent?.getBooleanExtra(HiddenBrowserShieldSettingsActivity.EXTRA_IS_REMOTE, false) == true) null
                else SelfControlSection.HIDDEN_BROWSER_SHIELD
            is WordShieldSettingsActivity ->
                if (intent?.getBooleanExtra(WordShieldSettingsActivity.EXTRA_IS_REMOTE, false) == true) null
                else SelfControlSection.WORD_SHIELD
            is OtherSettingsActivity ->
                if (intent?.getBooleanExtra(OtherSettingsActivity.EXTRA_IS_REMOTE, false) == true) null
                else SelfControlSection.OTHER_SETTINGS
            else -> null
        }
    }
}
