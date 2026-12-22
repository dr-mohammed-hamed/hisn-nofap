package com.drmohammed.antiporn.provisioning.coach.data

import android.annotation.SuppressLint
import android.os.Build
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

data class OemRomInfo(
    val oemBrand: String,
    val romSkin: String
)

/**
 * Reads OEM brand and ROM skin safely on [Dispatchers.IO] without requiring extra permissions.
 * Falls back cleanly to `"Stock"` if system properties are unavailable or restricted.
 */
object OemRomDetector {

    private val KNOWN_BRANDS = setOf(
        "xiaomi", "redmi", "poco",
        "samsung",
        "oppo", "realme", "oneplus",
        "honor", "huawei",
        "vivo", "iqoo",
        "infinix", "tecno", "itel",
        "google", "motorola"
    )

    suspend fun detect(): OemRomInfo = withContext(Dispatchers.IO) {
        resolveOemInfo(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            brand = Build.BRAND.orEmpty(),
            propReader = ::readSystemProperty
        )
    }

    @VisibleForTesting
    internal fun resolveOemInfo(
        manufacturer: String,
        brand: String,
        propReader: (String) -> String?
    ): OemRomInfo {
        val normBrand = normalizeBrand(brand, manufacturer)
        val skin = detectRomSkin(normBrand, propReader)
        return OemRomInfo(oemBrand = normBrand, romSkin = skin)
    }

    private fun normalizeBrand(brand: String, manufacturer: String): String {
        val b = brand.trim().lowercase(Locale.ROOT)
        val m = manufacturer.trim().lowercase(Locale.ROOT)
        return when {
            b in KNOWN_BRANDS -> b
            m in KNOWN_BRANDS -> m
            b.isNotBlank() -> b.take(32)
            m.isNotBlank() -> m.take(32)
            else -> "unknown"
        }
    }

    private fun detectRomSkin(brand: String, propReader: (String) -> String?): String {
        fun prop(key: String): String? = propReader(key)?.trim()?.takeIf { it.isNotEmpty() }

        prop("ro.mi.os.version.name")?.let { raw ->
            return formatHyperOs(raw)
        }
        prop("ro.miui.ui.version.name")?.let { raw ->
            val clean = raw.removePrefix("V").removePrefix("v").trim()
            return if (clean.isNotEmpty()) "MIUI $clean" else "MIUI"
        }
        prop("ro.build.version.oneui")?.let { raw ->
            return formatOneUi(raw)
        }
        val oplus = prop("ro.build.version.oplusrom") ?: prop("ro.build.version.opporom")
        if (oplus != null) {
            val clean = oplus.removePrefix("V").removePrefix("v").trim()
            val prefix = when (brand) {
                "realme" -> "Realme UI"
                "oneplus" -> "OxygenOS"
                else -> "ColorOS"
            }
            return if (clean.isNotEmpty()) "$prefix $clean" else prefix
        }
        prop("ro.build.version.magic")?.let { raw ->
            val clean = raw.removePrefix("MagicOS_").removePrefix("MagicUI_").trim()
            return if (clean.isNotEmpty()) "MagicOS $clean" else "MagicOS"
        }
        prop("ro.build.version.emui")?.let { raw ->
            val clean = raw.removePrefix("EmotionUI_").removePrefix("EMUI_").trim()
            return if (clean.isNotEmpty()) "EMUI $clean" else "EMUI"
        }
        prop("ro.vivo.os.version")?.let { raw ->
            return if (raw.contains("Origin", ignoreCase = true)) raw.take(32) else "FuntouchOS $raw".take(32)
        }
        prop("ro.os_product.version")?.let { raw ->
            val prefix = if (brand == "tecno") "HiOS" else "XOS"
            return "$prefix $raw".take(32)
        }
        return "Stock"
    }

    private fun formatHyperOs(raw: String): String {
        val cleaned = raw
            .removePrefix("OS")
            .removePrefix("os")
            .removePrefix("HyperOS")
            .trim()
        return when {
            raw.startsWith("HyperOS", ignoreCase = true) -> raw.take(32)
            cleaned.isNotEmpty() -> "HyperOS $cleaned".take(32)
            else -> "HyperOS"
        }
    }

    private fun formatOneUi(raw: String): String {
        val numeric = raw.toIntOrNull()
        if (numeric != null && numeric >= 10000) {
            val major = numeric / 10000
            val minor = (numeric % 10000) / 100
            return "One UI $major.$minor"
        }
        return "One UI $raw".take(32)
    }

    @SuppressLint("PrivateApi")
    private fun readSystemProperty(key: String): String? = runCatching {
        val clazz = Class.forName("android.os.SystemProperties")
        val method = clazz.getMethod("get", String::class.java)
        (method.invoke(null, key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
    }.onFailure {
        timber.log.Timber.tag("Hisn_OemRomDetector").d(it, "Unable to read system property %s", key)
    }.getOrNull()
}
