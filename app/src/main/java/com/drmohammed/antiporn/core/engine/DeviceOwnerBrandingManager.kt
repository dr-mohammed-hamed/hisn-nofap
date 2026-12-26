package com.drmohammed.antiporn.core.engine

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.plus.data.PlusAppearanceStore
import com.drmohammed.antiporn.plus.domain.PlusEntitlementManager
import com.drmohammed.antiporn.plus.model.PlusAppearancePrefs
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import kotlinx.coroutines.CancellationException
import org.koin.core.context.GlobalContext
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
    internal const val MAX_CUSTOM_ORG_NAME_CHARS = 64
    internal const val MAX_CUSTOM_LOCK_INFO_CHARS = 120

    @VisibleForTesting
    internal data class BrandingStrings(
        val organizationName: String,
        val lockScreenInfo: String?,
        val shortSupportMessage: String,
        val longSupportMessage: String
    )

    @VisibleForTesting
    internal interface BrandingOperations {
        fun isDeviceOwner(): Boolean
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
        val shouldAbort = {
            ProtectionTransitionGuard.isTeardownInProgress ||
                com.drmohammed.antiporn.provisioning.engine.DeviceOwnerPromoter.isPromotionActive
        }
        if (shouldAbort()) return
        val appContext = context.applicationContext ?: context
        val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return
        val admin = SafeDpmGateway.getAdminComponent(appContext)
        val isDo = runSafelyValue { dpm.isDeviceOwnerApp(appContext.packageName) } ?: false
        if (!isDo) return

        val strings = resolveBrandingStrings(appContext)
        val ops = object : BrandingOperations {
            override fun isDeviceOwner(): Boolean = isDo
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
        applyBrandingInternal(
            strings = strings,
            ops = ops,
            apiLevel = Build.VERSION.SDK_INT,
            shouldAbort = shouldAbort
        )
    }

    /**
     * Clears all branding and support messages directly via [dpm] during Device Owner teardown.
     * Every call is isolated in runSafely so teardown never aborts on OEM quirks.
     */
    fun clearBrandingWithDpm(
        dpm: DevicePolicyManager,
        admin: ComponentName,
        isDeviceOwner: Boolean
    ) {
        val ops = object : BrandingOperations {
            override fun isDeviceOwner(): Boolean = isDeviceOwner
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
        apiLevel: Int,
        shouldAbort: () -> Boolean = { false }
    ) {
        if (!ops.isDeviceOwner() || shouldAbort()) return

        if (apiLevel >= Build.VERSION_CODES.O && !shouldAbort()) {
            runSafely("setOrganizationName") {
                if (ops.getOrganizationName()?.toString() != strings.organizationName) {
                    ops.setOrganizationName(strings.organizationName)
                }
            }
        }
        if (!shouldAbort()) {
            runSafely("setLockScreenInfo") {
                if (ops.getLockScreenInfo()?.toString() != strings.lockScreenInfo) {
                    ops.setLockScreenInfo(strings.lockScreenInfo)
                }
            }
        }
        if (!shouldAbort()) {
            runSafely("setShortSupportMessage") {
                val boundedShort = strings.shortSupportMessage.take(MAX_SHORT_SUPPORT_CHARS)
                if (ops.getShortSupportMessage()?.toString() != boundedShort) {
                    ops.setShortSupportMessage(boundedShort)
                }
            }
        }
        if (!shouldAbort()) {
            runSafely("setLongSupportMessage") {
                if (ops.getLongSupportMessage()?.toString() != strings.longSupportMessage) {
                    ops.setLongSupportMessage(strings.longSupportMessage)
                }
            }
        }
    }

    @VisibleForTesting
    internal fun clearBrandingInternal(
        ops: BrandingOperations,
        apiLevel: Int
    ) {
        if (!ops.isDeviceOwner()) return

        if (apiLevel >= Build.VERSION_CODES.O) {
            runSafely("clearOrganizationName") { ops.setOrganizationName(null) }
        }
        runSafely("clearLockScreenInfo") { ops.setLockScreenInfo(null) }
        runSafely("clearShortSupportMessage") { ops.setShortSupportMessage(null) }
        runSafely("clearLongSupportMessage") { ops.setLongSupportMessage(null) }
    }

    @VisibleForTesting
    internal fun resolveBrandingStrings(context: Context): BrandingStrings {
        val defaultOrgName = context.getString(R.string.do_branding_org_name)
        val defaultLockInfo = context.getString(R.string.do_branding_lock_screen_info)
        val defaultShortSupport = context.getString(R.string.do_branding_short_support_message)
        val defaultLongSupport = context.getString(R.string.do_branding_long_support_message)

        val koin = runSafelyValue { GlobalContext.getOrNull() }
        val isPlusActive = runSafelyValue {
            koin?.getOrNull<PlusEntitlementManager>()?.isPlusActiveNow()
        } ?: false
        val prefs = runSafelyValue {
            koin?.getOrNull<PlusAppearanceStore>()?.currentPrefs()
        } ?: PlusAppearancePrefs()

        return resolveBrandingStrings(
            defaultOrgName = defaultOrgName,
            defaultLockInfo = defaultLockInfo,
            defaultShortSupport = defaultShortSupport,
            defaultLongSupport = defaultLongSupport,
            isPlusActive = isPlusActive,
            prefs = prefs
        )
    }

    @VisibleForTesting
    internal fun resolveBrandingStrings(
        defaultOrgName: String,
        defaultLockInfo: String,
        defaultShortSupport: String,
        defaultLongSupport: String,
        isPlusActive: Boolean,
        prefs: PlusAppearancePrefs
    ): BrandingStrings {
        val orgName = if (isPlusActive && !prefs.customDoOrgName.isNullOrBlank()) {
            prefs.customDoOrgName.trim().take(MAX_CUSTOM_ORG_NAME_CHARS)
        } else {
            defaultOrgName
        }
        val lockInfo: String? = if (!isPlusActive) {
            defaultLockInfo
        } else if (prefs.hideDoLockScreenInfo) {
            null
        } else if (!prefs.customDoLockScreenInfo.isNullOrBlank()) {
            prefs.customDoLockScreenInfo.trim().take(MAX_CUSTOM_LOCK_INFO_CHARS)
        } else {
            defaultLockInfo
        }
        return BrandingStrings(
            organizationName = orgName,
            lockScreenInfo = lockInfo,
            shortSupportMessage = defaultShortSupport,
            longSupportMessage = defaultLongSupport
        )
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
