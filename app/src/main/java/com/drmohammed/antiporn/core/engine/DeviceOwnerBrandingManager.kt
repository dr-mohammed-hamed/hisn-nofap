package com.drmohammed.antiporn.core.engine

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * Applies and clears localized Android Enterprise Device Owner branding and support messages
 * ("Hisn Protection", lock screen info, short/long support messages).
 *
 * Compatibility invariants:
 * - API 26+ (Android 8.0+): calls [DevicePolicyManager.setOrganizationName].
 * - API 24+ (Android 7.0+): calls lock screen info, short support message (<= 200 chars),
 *   and long support message.
 * - Each step is isolated so an OEM restriction on one setter never blocks the others.
 */
object DeviceOwnerBrandingManager {

    private const val TAG = "AntiPorn_DoBranding"
    internal const val MAX_SHORT_SUPPORT_CHARS = 200

    @VisibleForTesting
    internal data class BrandingStrings(
        val organizationName: String,
        val lockScreenInfo: String,
        val shortSupportMessage: String,
        val longSupportMessage: String
    )

    @VisibleForTesting
    internal interface BrandingOperations {
        fun isDeviceOwner(): Boolean
        fun isProfileOwner(): Boolean = false
        fun getOrganizationName(): CharSequence? = null
        fun setOrganizationName(title: CharSequence?)
        fun getLockScreenInfo(): CharSequence? = null
        fun setLockScreenInfo(info: CharSequence?)
        fun getShortSupportMessage(): CharSequence? = null
        fun setShortSupportMessage(message: CharSequence?)
        fun getLongSupportMessage(): CharSequence? = null
        fun setLongSupportMessage(message: CharSequence?)
    }

    /**
     * Applies localized branding and support messages via [SafeDpmGateway].
     * Safe to invoke from background threads (e.g. ProtectionEngine, AdminReceiver).
     */
    fun applyBrandingBlocking(context: Context) {
        if (ProtectionTransitionGuard.isTeardownInProgress) return
        val appContext = context.applicationContext ?: context
        val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return
        val admin = SafeDpmGateway.getAdminComponent(appContext)
        val isDo = runSafelyValue { dpm.isDeviceOwnerApp(appContext.packageName) } ?: false
        val isPo = runSafelyValue { dpm.isProfileOwnerApp(appContext.packageName) } ?: false
        if (!isDo && !isPo) return

        val strings = BrandingStrings(
            organizationName = appContext.getString(R.string.do_branding_org_name),
            lockScreenInfo = appContext.getString(R.string.do_branding_lock_screen_info),
            shortSupportMessage = appContext.getString(R.string.do_branding_short_support_message),
            longSupportMessage = appContext.getString(R.string.do_branding_long_support_message)
        )
        val ops = object : BrandingOperations {
            override fun isDeviceOwner(): Boolean = isDo
            override fun isProfileOwner(): Boolean = isPo
            override fun getOrganizationName(): CharSequence? =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runSafelyValue { dpm.getOrganizationName(admin) }
                } else null
            override fun setOrganizationName(title: CharSequence?) {
                SafeDpmGateway.setOrganizationNameBlocking(appContext, title)
            }
            override fun getLockScreenInfo(): CharSequence? =
                runSafelyValue { dpm.deviceOwnerLockScreenInfo }
            override fun setLockScreenInfo(info: CharSequence?) {
                SafeDpmGateway.setDeviceOwnerLockScreenInfoBlocking(appContext, info)
            }
            override fun getShortSupportMessage(): CharSequence? =
                runSafelyValue { dpm.getShortSupportMessage(admin) }
            override fun setShortSupportMessage(message: CharSequence?) {
                SafeDpmGateway.setShortSupportMessageBlocking(appContext, message)
            }
            override fun getLongSupportMessage(): CharSequence? =
                runSafelyValue { dpm.getLongSupportMessage(admin) }
            override fun setLongSupportMessage(message: CharSequence?) {
                SafeDpmGateway.setLongSupportMessageBlocking(appContext, message)
            }
        }
        applyBrandingInternal(strings = strings, ops = ops, apiLevel = Build.VERSION.SDK_INT)
    }

    /**
     * Clears all branding and support messages directly via [dpm] during Device/Profile Owner teardown.
     * Every call is isolated in runSafely so teardown never aborts on OEM quirks.
     */
    fun clearBrandingWithDpm(
        dpm: DevicePolicyManager,
        admin: ComponentName,
        isDeviceOwner: Boolean,
        isProfileOwner: Boolean = false
    ) {
        val ops = object : BrandingOperations {
            override fun isDeviceOwner(): Boolean = isDeviceOwner
            override fun isProfileOwner(): Boolean = isProfileOwner
            override fun setOrganizationName(title: CharSequence?) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    dpm.setOrganizationName(admin, title)
                }
            }
            override fun setLockScreenInfo(info: CharSequence?) {
                dpm.setDeviceOwnerLockScreenInfo(admin, info)
            }
            override fun setShortSupportMessage(message: CharSequence?) {
                dpm.setShortSupportMessage(admin, message)
            }
            override fun setLongSupportMessage(message: CharSequence?) {
                dpm.setLongSupportMessage(admin, message)
            }
        }
        clearBrandingInternal(ops = ops, apiLevel = Build.VERSION.SDK_INT)
    }

    @VisibleForTesting
    internal fun applyBrandingInternal(
        strings: BrandingStrings,
        ops: BrandingOperations,
        apiLevel: Int
    ) {
        val isDo = ops.isDeviceOwner()
        val isPo = ops.isProfileOwner()
        if (!isDo && !isPo) return

        if (apiLevel >= Build.VERSION_CODES.O) {
            runSafely("setOrganizationName") {
                if (ops.getOrganizationName()?.toString() != strings.organizationName) {
                    ops.setOrganizationName(strings.organizationName)
                }
            }
        }
        if (isDo) {
            runSafely("setLockScreenInfo") {
                if (ops.getLockScreenInfo()?.toString() != strings.lockScreenInfo) {
                    ops.setLockScreenInfo(strings.lockScreenInfo)
                }
            }
        }
        runSafely("setShortSupportMessage") {
            val boundedShort = strings.shortSupportMessage.take(MAX_SHORT_SUPPORT_CHARS)
            if (ops.getShortSupportMessage()?.toString() != boundedShort) {
                ops.setShortSupportMessage(boundedShort)
            }
        }
        runSafely("setLongSupportMessage") {
            if (ops.getLongSupportMessage()?.toString() != strings.longSupportMessage) {
                ops.setLongSupportMessage(strings.longSupportMessage)
            }
        }
    }

    @VisibleForTesting
    internal fun clearBrandingInternal(
        ops: BrandingOperations,
        apiLevel: Int
    ) {
        val isDo = ops.isDeviceOwner()
        val isPo = ops.isProfileOwner()
        if (!isDo && !isPo) return

        if (apiLevel >= Build.VERSION_CODES.O) {
            runSafely("clearOrganizationName") { ops.setOrganizationName(null) }
        }
        if (isDo) {
            runSafely("clearLockScreenInfo") { ops.setLockScreenInfo(null) }
        }
        runSafely("clearShortSupportMessage") { ops.setShortSupportMessage(null) }
        runSafely("clearLongSupportMessage") { ops.setLongSupportMessage(null) }
    }

    private fun runSafely(step: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Device Owner branding step [%s] failed non-fatally", step)
        }
    }

    private inline fun <T> runSafelyValue(block: () -> T): T? {
        return try {
            block()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            null
        }
    }
}
