package com.drmohammed.antiporn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import timber.log.Timber

/**
 * Manifest-declared BroadcastReceiver for package lifecycle events.
 * Delegates debounced processing to [PackageChangeHandler].
 */
class PackageChangeReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "AntiPorn_PkgReceiver"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        val packageName = intent.data?.schemeSpecificPart

        if (action == Intent.ACTION_PACKAGE_CHANGED) {
            invalidatePackageCaches()
            Timber.tag(TAG).d("[STATIC_RECEIVER] onReceive: action=$action | package=$packageName; invalidated caches")
            return
        }

        val isDeviceOwner = ProtectionEngine.isDeviceOwner(context)
        Timber.tag(TAG).w("[STATIC_RECEIVER] onReceive: action=$action | package=$packageName | isDeviceOwner=$isDeviceOwner")

        when (action) {
            Intent.ACTION_PACKAGE_ADDED -> {
                if (packageName.isNullOrBlank()) return
                invalidatePackageCaches()
                val isReplacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                val pendingResult = goAsync()
                try {
                    PackageChangeHandler.handlePackageAdded(
                        context = context,
                        packageName = packageName,
                        isReplacing = isReplacing,
                        source = "Static_Manifest",
                        onComplete = { finishPendingSafely(pendingResult) }
                    )
                } catch (e: Throwable) {
                    Timber.tag(TAG).e(e, "Exception invoking handlePackageAdded")
                    finishPendingSafely(pendingResult)
                }
            }

            Intent.ACTION_PACKAGE_REMOVED -> {
                if (packageName.isNullOrBlank()) return
                invalidatePackageCaches()
                val isReplacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                if (isReplacing) {
                    Timber.tag(TAG).i("[STATIC_RECEIVER] Package $packageName is being replaced/updated (EXTRA_REPLACING=true). Ignoring temporary removal.")
                    return
                }
                val pendingResult = goAsync()
                try {
                    PackageChangeHandler.handlePackageRemoved(
                        context = context,
                        packageName = packageName,
                        isReplacing = isReplacing,
                        source = "Static_Manifest",
                        onComplete = { finishPendingSafely(pendingResult) }
                    )
                } catch (e: Throwable) {
                    Timber.tag(TAG).e(e, "Exception invoking handlePackageRemoved")
                    finishPendingSafely(pendingResult)
                }
            }
        }
    }

    private fun invalidatePackageCaches() {
        com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache.invalidate()
        com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache.invalidate()
        com.drmohammed.antiporn.banking.BankingAppRegistry.invalidateCache()
    }

    private fun finishPendingSafely(pendingResult: PendingResult) {
        try {
            pendingResult.finish()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error finishing pendingResult")
        }
    }
}
