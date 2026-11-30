package com.drmohammed.antiporn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import com.drmohammed.antiporn.core.engine.ProtectionEngine
import com.drmohammed.antiporn.shields.AppSuspensionShield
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

        val isDeviceOwner = ProtectionEngine.isDeviceOwner(context)
        Timber.tag(TAG).w("[STATIC_RECEIVER] onReceive: action=$action | package=$packageName | isDeviceOwner=$isDeviceOwner")

        when (action) {
            Intent.ACTION_PACKAGE_ADDED -> {
                if (packageName.isNullOrBlank()) return
                com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache.invalidate()
                com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache.invalidate()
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
                com.drmohammed.antiporn.accessibility.filter.LauncherPackageCache.invalidate()
                com.drmohammed.antiporn.wordshield.engine.InstalledBrowsersCache.invalidate()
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

            AppSuspensionShield.ACTION_UNINSTALL_STATUS -> {
                val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                val pkgName = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME) ?: "unknown"
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
                when (status) {
                    PackageInstaller.STATUS_SUCCESS ->
                        Timber.tag(TAG).i("[UNINSTALL_SUCCESS] Silent uninstall succeeded for $pkgName")
                    PackageInstaller.STATUS_PENDING_USER_ACTION ->
                        Timber.tag(TAG).w("[UNINSTALL_PENDING] Silent uninstall requires user action for $pkgName")
                    else ->
                        Timber.tag(TAG).w("[UNINSTALL_FAILED] Silent uninstall failed for $pkgName (status: $status, msg: $message)")
                }
            }
        }
    }

    private fun finishPendingSafely(pendingResult: PendingResult) {
        try {
            pendingResult.finish()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error finishing pendingResult")
        }
    }
}
