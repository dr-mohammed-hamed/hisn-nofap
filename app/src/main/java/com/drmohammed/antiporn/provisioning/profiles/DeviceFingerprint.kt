package com.drmohammed.antiporn.provisioning.profiles

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Locale

enum class RomFamily {
    OPLUS_COLOROS,
    OPLUS_REALME_UI,
    OPLUS_OXYGENOS,
    ONEPLUS_LEGACY_OXYGENOS,
    XIAOMI_MIUI,
    XIAOMI_HYPEROS,
    SAMSUNG_ONE_UI,
    HONOR_MAGICOS,
    HUAWEI_EMUI_HARMONY,
    VIVO_FUNTOUCH_ORIGIN,
    TRANSSION_HIOS_XOS,
    STOCK_AOSP
}

/**
 * Immutable runtime fingerprint of the device used by [ActivationProfileRegistry]
 * to select the highest-priority [DeviceActivationProfile].
 */
data class DeviceFingerprint(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val device: String,
    val sdkInt: Int,
    val romFamily: RomFamily,
    val romVersionRaw: String,
    val romMajorVersion: Int?,
    val socManufacturer: String,
    val boardPlatform: String,
    val settingsVersionName: String,
    val totalRamMb: Int,
    val systemBrandProp: String,
    val hasOplusRomProp: Boolean,
    val hasMiuiOrHyperOsProp: Boolean
) {
    val isLowRamDevice: Boolean
        get() = totalRamMb in 1..4096

    val isUnisocSoc: Boolean
        get() = socManufacturer.contains("spreadtrum") ||
            socManufacturer.contains("unisoc") ||
            boardPlatform.startsWith("ums") ||
            boardPlatform.startsWith("sp98") ||
            boardPlatform.startsWith("sc98")
}

object DeviceFingerprintCollector {

    private const val TAG = "Hisn_DevFingerprint"
    private const val SETTINGS_PKG = "com.android.settings"
    private val FIRST_INT_REGEX = Regex("\\d+")

    private val systemPropertiesGetMethod by lazy { loadSystemPropertiesGetMethod() }

    @SuppressLint("PrivateApi")
    private fun loadSystemPropertiesGetMethod() = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
    }.onFailure {
        Timber.tag(TAG).d(it, "SystemProperties.get unavailable")
    }.getOrNull()

    suspend fun collectAsync(context: Context?): DeviceFingerprint = withContext(Dispatchers.IO) {
        collect(context)
    }

    fun collect(
        context: Context?,
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
        model: String = Build.MODEL.orEmpty(),
        device: String = Build.DEVICE.orEmpty(),
        sdkInt: Int = Build.VERSION.SDK_INT,
        socManufacturer: String = readSocManufacturer(),
        propReader: (String) -> String? = ::readSystemProperty,
        settingsVersionProvider: (Context?) -> String = ::readSettingsVersionName,
        totalRamMbProvider: (Context?) -> Int = ::readTotalRamMb
    ): DeviceFingerprint {
        val m = manufacturer.trim().lowercase(Locale.ROOT)
        val b = brand.trim().lowercase(Locale.ROOT)
        val mod = model.trim()
        val dev = device.trim().lowercase(Locale.ROOT)
        val soc = socManufacturer.trim().lowercase(Locale.ROOT)
        val platform = propReader("ro.board.platform").orEmpty().trim().lowercase(Locale.ROOT)
        val sysBrand = propReader("ro.product.system.brand").orEmpty().trim().lowercase(Locale.ROOT)
        val settingsVer = settingsVersionProvider(context).trim()
        val ramMb = totalRamMbProvider(context)

        val oplusProp = firstNonBlank(
            propReader("ro.build.version.oplusrom"),
            propReader("ro.build.version.opporom"),
            propReader("ro.build.version.realmeui")
        )
        val hyperOsCode = propReader("ro.mi.os.version.code")?.trim().orEmpty()
        val hyperOsName = firstNonBlank(
            propReader("ro.mi.os.version.incremental"),
            propReader("ro.mi.os.version.name")
        )
        val miuiName = propReader("ro.miui.ui.version.name")?.trim().orEmpty()
        val oneUiRaw = propReader("ro.build.version.oneui")?.trim().orEmpty()
        val magicRaw = propReader("ro.build.version.magic")?.trim().orEmpty()
        val emuiRaw = propReader("ro.build.version.emui")?.trim().orEmpty()
        val vivoRaw = firstNonBlank(
            propReader("ro.vivo.os.version"),
            propReader("ro.vivo.os.name")
        )
        val transsionRaw = propReader("ro.os_product.version")?.trim().orEmpty()

        val hasOplusProp = oplusProp.isNotEmpty() || sysBrand == "oplus"
        val hasMiuiOrHyperOs = hyperOsCode.isNotEmpty() || hyperOsName.isNotEmpty() || miuiName.isNotEmpty()

        val isUnisoc = isUnisocChipset(soc, platform)
        val (romFamily, romRaw, romMajor) = classifyRom(
            m = m,
            b = b,
            sdkInt = sdkInt,
            oplusProp = oplusProp,
            hasOplusProp = hasOplusProp,
            hyperOsCode = hyperOsCode,
            hyperOsName = hyperOsName,
            miuiName = miuiName,
            oneUiRaw = oneUiRaw,
            magicRaw = magicRaw,
            emuiRaw = emuiRaw,
            vivoRaw = vivoRaw,
            transsionRaw = transsionRaw,
            settingsVer = settingsVer,
            isUnisoc = isUnisoc
        )

        return DeviceFingerprint(
            manufacturer = m,
            brand = b,
            model = mod,
            device = dev,
            sdkInt = sdkInt,
            romFamily = romFamily,
            romVersionRaw = romRaw,
            romMajorVersion = romMajor,
            socManufacturer = soc,
            boardPlatform = platform,
            settingsVersionName = settingsVer,
            totalRamMb = ramMb,
            systemBrandProp = sysBrand,
            hasOplusRomProp = hasOplusProp,
            hasMiuiOrHyperOsProp = hasMiuiOrHyperOs
        )
    }

    private fun classifyRom(
        m: String,
        b: String,
        sdkInt: Int,
        oplusProp: String,
        hasOplusProp: Boolean,
        hyperOsCode: String,
        hyperOsName: String,
        miuiName: String,
        oneUiRaw: String,
        magicRaw: String,
        emuiRaw: String,
        vivoRaw: String,
        transsionRaw: String,
        settingsVer: String,
        isUnisoc: Boolean
    ): Triple<RomFamily, String, Int?> {
        val isXiaomiBrand = containsAny(m, b, "xiaomi", "redmi", "poco")
        if (hyperOsCode.isNotEmpty() || hyperOsName.isNotEmpty()) {
            val major = parseLeadingInt(hyperOsName.removePrefix("OS").removePrefix("os"))
                ?: hyperOsCode.toIntOrNull()
            return Triple(RomFamily.XIAOMI_HYPEROS, hyperOsName.ifEmpty { hyperOsCode }, major)
        }
        if (miuiName.isNotEmpty() || isXiaomiBrand) {
            val major = parseLeadingInt(miuiName.removePrefix("V").removePrefix("v"))
            return Triple(RomFamily.XIAOMI_MIUI, miuiName, major)
        }

        if (oneUiRaw.isNotEmpty() || containsAny(m, b, "samsung")) {
            val numeric = oneUiRaw.toIntOrNull()
            val major = when {
                numeric != null && numeric <= 0 -> null
                numeric != null && numeric >= 10000 -> numeric / 10000
                else -> parseLeadingInt(oneUiRaw)
            }
            return Triple(RomFamily.SAMSUNG_ONE_UI, oneUiRaw, major)
        }

        val isOnePlus = containsAny(m, b, "oneplus")
        val isRealme = containsAny(m, b, "realme")
        val isOppo = containsAny(m, b, "oppo")
        if (isOnePlus && !hasOplusProp && sdkInt <= Build.VERSION_CODES.R) {
            return Triple(RomFamily.ONEPLUS_LEGACY_OXYGENOS, settingsVer, parseLeadingInt(settingsVer))
        }
        if (hasOplusProp || isOppo) {
            val family = when {
                isRealme -> RomFamily.OPLUS_REALME_UI
                isOnePlus -> RomFamily.OPLUS_OXYGENOS
                else -> RomFamily.OPLUS_COLOROS
            }
            val major = parseLeadingInt(oplusProp.removePrefix("V").removePrefix("v"))
                ?: parseLeadingInt(settingsVer)
            return Triple(family, oplusProp.ifEmpty { settingsVer }, major)
        }
        if (isRealme) {
            // Only Realme Unisoc editions are known to ship pure AOSP Settings without Oplus props.
            // Non-Unisoc Realme builds fail safe to OPLUS_REALME_UI if SELinux hides OEM props.
            val family = if (isUnisoc) RomFamily.STOCK_AOSP else RomFamily.OPLUS_REALME_UI
            return Triple(family, settingsVer, parseLeadingInt(settingsVer))
        }

        if (magicRaw.isNotEmpty()) {
            val clean = magicRaw.removePrefix("MagicOS_").removePrefix("MagicUI_")
            return Triple(RomFamily.HONOR_MAGICOS, magicRaw, parseLeadingInt(clean))
        }
        if (emuiRaw.isNotEmpty()) {
            val clean = emuiRaw.removePrefix("EmotionUI_").removePrefix("EMUI_")
            return Triple(RomFamily.HUAWEI_EMUI_HARMONY, emuiRaw, parseLeadingInt(clean))
        }
        if (containsAny(m, b, "honor")) {
            return Triple(RomFamily.HONOR_MAGICOS, magicRaw, null)
        }
        if (containsAny(m, b, "huawei")) {
            return Triple(RomFamily.HUAWEI_EMUI_HARMONY, emuiRaw, null)
        }
        if (vivoRaw.isNotEmpty() || containsAny(m, b, "vivo", "iqoo")) {
            return Triple(RomFamily.VIVO_FUNTOUCH_ORIGIN, vivoRaw, parseLeadingInt(vivoRaw))
        }
        if (transsionRaw.isNotEmpty() || containsAny(m, b, "tecno", "infinix", "itel")) {
            return Triple(RomFamily.TRANSSION_HIOS_XOS, transsionRaw, parseLeadingInt(transsionRaw))
        }

        return Triple(RomFamily.STOCK_AOSP, settingsVer, parseLeadingInt(settingsVer))
    }

    private fun isUnisocChipset(soc: String, platform: String): Boolean =
        soc.contains("spreadtrum") ||
            soc.contains("unisoc") ||
            platform.startsWith("ums") ||
            platform.startsWith("sp98") ||
            platform.startsWith("sc98")

    private fun containsAny(m: String, b: String, vararg tokens: String): Boolean =
        tokens.any { m.contains(it) || b.contains(it) }

    private fun firstNonBlank(vararg values: String?): String =
        values.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()

    private fun parseLeadingInt(raw: String): Int? =
        FIRST_INT_REGEX.find(raw)?.value?.toIntOrNull()

    private fun readSocManufacturer(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MANUFACTURER.orEmpty()
        } else {
            ""
        }

    private fun readSettingsVersionName(context: Context?): String {
        val ctx = context ?: return ""
        return runCatching {
            ctx.packageManager?.getPackageInfo(SETTINGS_PKG, 0)?.versionName.orEmpty()
        }.onFailure {
            Timber.tag(TAG).d(it, "Failed reading %s versionName", SETTINGS_PKG)
        }.getOrDefault("")
    }

    private fun readTotalRamMb(context: Context?): Int {
        val ctx = context ?: return 0
        return runCatching {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 0
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            (info.totalMem / (1024L * 1024L)).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        }.onFailure {
            Timber.tag(TAG).d(it, "Failed reading total device RAM")
        }.getOrDefault(0)
    }

    @SuppressLint("PrivateApi")
    internal fun readSystemProperty(key: String): String? = runCatching {
        (systemPropertiesGetMethod?.invoke(null, key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
    }.onFailure {
        Timber.tag(TAG).d(it, "SystemProperties.get(%s) unavailable", key)
    }.getOrNull()
}
