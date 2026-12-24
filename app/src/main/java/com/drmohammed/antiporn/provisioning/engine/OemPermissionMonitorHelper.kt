package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.provisioning.profiles.ActivationProfileRegistry
import com.drmohammed.antiporn.provisioning.profiles.DeviceFingerprintCollector
import com.drmohammed.antiporn.provisioning.profiles.specs.SamsungProfiles
import kotlinx.coroutines.CancellationException
import timber.log.Timber

enum class OemPreFlightStatus {
    NOT_APPLICABLE,
    READY,
    NEEDS_ACTION,
    UNKNOWN
}

data class OemPreFlightInspection(
    val status: OemPreFlightStatus,
    val oemType: OemPermissionType?
)

internal data class OemPermissionMonitorDeps(
    val isRealmeOrOppo: () -> Boolean = { OemProvisioningHelper.isRealmeOrOppo() },
    val isXiaomi: () -> Boolean = { OemProvisioningHelper.isXiaomi() },
    val isSamsungAutoBlockerSupported: (Context) -> Boolean = {
        ActivationProfileRegistry.currentProfile(it).checksSamsungAutoBlocker
    },
    val readGlobalInt: (Context, String, Int) -> Int = { ctx, key, defaultVal ->
        readGlobalSettingInt(ctx, key, defaultVal)
    },
    val readSecureInt: (Context, String, Int) -> Int = { ctx, key, defaultVal ->
        readSecureSettingInt(ctx, key, defaultVal)
    },
    val readSystemProperty: (String) -> String? = { prop ->
        DeviceFingerprintCollector.readSystemProperty(prop)
    }
)

private const val TAG = "AntiPorn_OemPermMon"
private const val KEY_DISABLE_PERMISSION_MONITOR = "disable_permission_monitor"
private const val PROP_PERSIST_SYS_PERMISSION_ENABLE = "persist.sys.permission.enable"
private const val PROP_PERSIST_SECURITY_ADBINPUT = "persist.security.adbinput"

private fun readGlobalSettingInt(context: Context, key: String, defaultVal: Int): Int {
    val resolver = context.contentResolver ?: return defaultVal
    return try {
        Settings.Global.getInt(resolver, key, defaultVal)
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading Settings.Global key=%s", key)
        defaultVal
    }
}

private fun readSecureSettingInt(context: Context, key: String, defaultVal: Int): Int {
    val resolver = context.contentResolver ?: return defaultVal
    return try {
        Settings.Secure.getInt(resolver, key, defaultVal)
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading Settings.Secure key=%s", key)
        defaultVal
    }
}

/**
 * Inspects OEM-specific permission-monitoring toggles (Realme/OPPO/OnePlus, Xiaomi/Redmi/POCO,
 * and Samsung Auto Blocker) so activation guidance can direct the user to the required setting
 * before pairing or auto-hide when already ready.
 */
object OemPermissionMonitorHelper {

    @VisibleForTesting
    internal var deps: OemPermissionMonitorDeps = OemPermissionMonitorDeps()

    @VisibleForTesting
    internal fun resetForTesting() {
        deps = OemPermissionMonitorDeps()
    }

    fun inspect(context: Context): OemPreFlightInspection {
        val appCtx = runCatching { context.applicationContext }.getOrNull() ?: context
        // Ensure the profile cache is enriched with context once before evaluating OEM predicates.
        ActivationProfileRegistry.currentProfile(appCtx)

        if (deps.isSamsungAutoBlockerSupported(appCtx)) {
            val blockedAdb = readSafe {
                deps.readSecureInt(appCtx, SamsungProfiles.SECURE_KEY_RAMPART_BLOCKED_ADB_CMD, -1)
            }
            val mainSwitch = readSafe {
                deps.readSecureInt(appCtx, SamsungProfiles.SECURE_KEY_RAMPART_MAIN_SWITCH, -1)
            }
            return when {
                blockedAdb == 1 || mainSwitch == 1 -> OemPreFlightInspection(
                    status = OemPreFlightStatus.NEEDS_ACTION,
                    oemType = OemPermissionType.SAMSUNG_AUTO_BLOCKER
                )
                blockedAdb == null || mainSwitch == null -> OemPreFlightInspection(
                    status = OemPreFlightStatus.UNKNOWN,
                    oemType = OemPermissionType.SAMSUNG_AUTO_BLOCKER
                )
                blockedAdb == 0 && (mainSwitch == 0 || mainSwitch == -1) -> OemPreFlightInspection(
                    status = OemPreFlightStatus.READY,
                    oemType = OemPermissionType.SAMSUNG_AUTO_BLOCKER
                )
                else -> OemPreFlightInspection(
                    status = OemPreFlightStatus.NOT_APPLICABLE,
                    oemType = null
                )
            }
        }

        if (deps.isRealmeOrOppo()) {
            val propVal = readSafe { deps.readSystemProperty(PROP_PERSIST_SYS_PERMISSION_ENABLE)?.trim() }
            if (propVal != null && (propVal.equals("false", ignoreCase = true) || propVal == "0")) {
                return OemPreFlightInspection(
                    status = OemPreFlightStatus.READY,
                    oemType = OemPermissionType.REALME_OPPO_PERMISSION_MONITORING
                )
            }

            // Secondary legacy fallback only; Oplus Settings.apk stores live state behind OplusActivityManager.
            val globalFlag = readSafe { deps.readGlobalInt(appCtx, KEY_DISABLE_PERMISSION_MONITOR, -1) } ?: -1
            if (globalFlag == 1) {
                return OemPreFlightInspection(
                    status = OemPreFlightStatus.READY,
                    oemType = OemPermissionType.REALME_OPPO_PERMISSION_MONITORING
                )
            }

            val explicitlyOff = (propVal != null && (propVal.equals("true", ignoreCase = true) || propVal == "1")) ||
                globalFlag == 0

            return OemPreFlightInspection(
                status = if (explicitlyOff) OemPreFlightStatus.NEEDS_ACTION else OemPreFlightStatus.UNKNOWN,
                oemType = OemPermissionType.REALME_OPPO_PERMISSION_MONITORING
            )
        }

        if (deps.isXiaomi()) {
            val adbInputProp = readSafe { deps.readSystemProperty(PROP_PERSIST_SECURITY_ADBINPUT)?.trim() }
            if (adbInputProp != null && (adbInputProp == "1" || adbInputProp.equals("true", ignoreCase = true))) {
                return OemPreFlightInspection(
                    status = OemPreFlightStatus.READY,
                    oemType = OemPermissionType.XIAOMI_SECURITY_SETTINGS
                )
            }

            val explicitlyOff = adbInputProp != null &&
                (adbInputProp == "0" || adbInputProp.equals("false", ignoreCase = true))

            return OemPreFlightInspection(
                status = if (explicitlyOff) OemPreFlightStatus.NEEDS_ACTION else OemPreFlightStatus.UNKNOWN,
                oemType = OemPermissionType.XIAOMI_SECURITY_SETTINGS
            )
        }

        return OemPreFlightInspection(
            status = OemPreFlightStatus.NOT_APPLICABLE,
            oemType = null
        )
    }

    fun isPermissionMonitoringAlreadyDisabled(context: Context): Boolean =
        inspect(context).status == OemPreFlightStatus.READY

    private inline fun <T> readSafe(block: () -> T): T? = try {
        block()
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "Failed reading OEM pre-flight state")
        null
    }
}
