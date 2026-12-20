package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.provider.Settings
import androidx.annotation.VisibleForTesting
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
    val readGlobalInt: (Context, String, Int) -> Int = { ctx, key, defaultVal ->
        readGlobalSettingInt(ctx, key, defaultVal)
    },
    val readSystemProperty: (String) -> String? = { prop ->
        readSystemPropertyViaReflection(prop)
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

private fun readSystemPropertyViaReflection(propertyName: String): String? {
    return try {
        val propClass = Class.forName("android.os.SystemProperties")
        val getMethod = propClass.getMethod("get", String::class.java)
        (getMethod.invoke(null, propertyName) as? String)?.trim()
    } catch (e: Exception) {
        Timber.tag(TAG).d(e, "SystemProperties.get(%s) unavailable", propertyName)
        null
    }
}

/**
 * Inspects OEM-specific permission-monitoring toggles (Realme/OPPO/OnePlus & Xiaomi/Redmi/POCO)
 * so the Silent Activation screen can guide the user directly to the required Developer Option
 * before pairing, or confirm the device is already ready.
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

        if (deps.isRealmeOrOppo()) {
            val globalFlag = try {
                deps.readGlobalInt(appCtx, KEY_DISABLE_PERMISSION_MONITOR, -1)
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading %s", KEY_DISABLE_PERMISSION_MONITOR)
                -1
            }
            if (globalFlag == 1) {
                return OemPreFlightInspection(
                    status = OemPreFlightStatus.READY,
                    oemType = OemPermissionType.REALME_OPPO_PERMISSION_MONITORING
                )
            }

            val propVal = try {
                deps.readSystemProperty(PROP_PERSIST_SYS_PERMISSION_ENABLE)?.trim()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading %s", PROP_PERSIST_SYS_PERMISSION_ENABLE)
                null
            }
            if (propVal != null && (propVal.equals("false", ignoreCase = true) || propVal == "0")) {
                return OemPreFlightInspection(
                    status = OemPreFlightStatus.READY,
                    oemType = OemPermissionType.REALME_OPPO_PERMISSION_MONITORING
                )
            }

            val explicitlyOff = globalFlag == 0 ||
                (propVal != null && (propVal.equals("true", ignoreCase = true) || propVal == "1"))

            return OemPreFlightInspection(
                status = if (explicitlyOff) OemPreFlightStatus.NEEDS_ACTION else OemPreFlightStatus.UNKNOWN,
                oemType = OemPermissionType.REALME_OPPO_PERMISSION_MONITORING
            )
        }

        if (deps.isXiaomi()) {
            val adbInputProp = try {
                deps.readSystemProperty(PROP_PERSIST_SECURITY_ADBINPUT)?.trim()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed reading %s", PROP_PERSIST_SECURITY_ADBINPUT)
                null
            }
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
}
