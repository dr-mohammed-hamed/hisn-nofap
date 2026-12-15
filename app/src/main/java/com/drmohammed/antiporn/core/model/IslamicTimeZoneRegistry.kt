package com.drmohammed.antiporn.core.model

import androidx.appcompat.app.AppCompatDelegate
import timber.log.Timber
import java.util.Locale
import java.util.TimeZone

/**
 * Curated registry of GMT time zones mapped to major Islamic and Arab cities.
 * Enables the guardian to easily adjust ward devices to their local time zone
 * without risking manual time-skipping or tampering with security timers.
 */
object IslamicTimeZoneRegistry {

    private const val TAG = "AntiPorn_TzRegistry"

    data class TimeZoneOption(
        val id: String,
        val gmtOffsetLabel: String,
        val majorCities: String,
        val ianaTimeZoneId: String,
        val majorCitiesEn: String
    ) {
        fun getLiveOffsetLabel(): String {
            return try {
                val tz = TimeZone.getTimeZone(ianaTimeZoneId)
                val now = com.drmohammed.antiporn.core.time.TrustedTimeProvider.currentTimeMillis()
                val offsetMs = tz.getOffset(now)
                val offsetHours = offsetMs / 3_600_000
                val offsetMins = kotlin.math.abs((offsetMs % 3_600_000) / 60_000)
                if (offsetMins == 0) {
                    val sign = if (offsetHours >= 0) "+$offsetHours" else "$offsetHours"
                    "GMT$sign"
                } else {
                    val sign = if (offsetHours >= 0) "+$offsetHours" else "$offsetHours"
                    String.format(java.util.Locale.US, "GMT%s:%02d", sign, offsetMins)
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed computing live offset for %s; using static label", ianaTimeZoneId)
                gmtOffsetLabel
            }
        }

        fun localizedMajorCities(useEnglish: Boolean = isEnglishActive()): String {
            return if (useEnglish) majorCitiesEn else majorCities
        }

        fun primaryCity(useEnglish: Boolean = isEnglishActive()): String {
            val cities = localizedMajorCities(useEnglish)
            return cities.split("/").firstOrNull()?.trim().orEmpty().ifEmpty { cities }
        }

        fun displayText(useEnglish: Boolean): String {
            return "${getLiveOffsetLabel()} (${localizedMajorCities(useEnglish)})"
        }

        private fun isEnglishActive(): Boolean {
            val appLang = try {
                val locales = AppCompatDelegate.getApplicationLocales()
                if (!locales.isEmpty) locales.get(0)?.language else null
            } catch (e: RuntimeException) {
                Timber.tag(TAG).d(e, "AppCompatDelegate locales unavailable; falling back to default locale")
                null
            } catch (e: LinkageError) {
                Timber.tag(TAG).d(e, "AppCompatDelegate locales unlinked in host JVM; falling back to default locale")
                null
            }
            val lang = appLang?.takeIf { it.isNotBlank() } ?: Locale.getDefault().language.orEmpty()
            val normalized = lang.trim().lowercase(Locale.ROOT)
            return normalized == "en" || normalized.startsWith("en-") || normalized.startsWith("en_")
        }

        val displayText: String
            get() = displayText(isEnglishActive())

        override fun toString(): String = displayText
    }

    private val OPTIONS: List<TimeZoneOption> = listOf(
        TimeZoneOption(
            id = "Africa/Cairo",
            gmtOffsetLabel = "GMT+2",
            majorCities = "القاهرة / القدس الشريف / طرابلس / الخرطوم / عمّان / بيروت / دمشق",
            ianaTimeZoneId = "Africa/Cairo",
            majorCitiesEn = "Cairo / Jerusalem / Tripoli / Khartoum / Amman / Beirut / Damascus"
        ),
        TimeZoneOption(
            id = "Asia/Riyadh",
            gmtOffsetLabel = "GMT+3",
            majorCities = "مكة المكرمة / المدينة المنورة / الرياض / إسطنبول / بغداد / صنعاء / الدوحة",
            ianaTimeZoneId = "Asia/Riyadh",
            majorCitiesEn = "Makkah / Madinah / Riyadh / Istanbul / Baghdad / Sanaa / Doha"
        ),
        TimeZoneOption(
            id = "Africa/Algiers",
            gmtOffsetLabel = "GMT+1",
            majorCities = "الجزائر / تونس / الرباط",
            ianaTimeZoneId = "Africa/Algiers",
            majorCitiesEn = "Algiers / Tunis / Rabat"
        ),
        TimeZoneOption(
            id = "Africa/Casablanca",
            gmtOffsetLabel = "GMT+0",
            majorCities = "الدار البيضاء / نواكشوط / لندن",
            ianaTimeZoneId = "Africa/Casablanca",
            majorCitiesEn = "Casablanca / Nouakchott / London"
        ),
        TimeZoneOption(
            id = "Asia/Dubai",
            gmtOffsetLabel = "GMT+4",
            majorCities = "دبي / أبوظبي / مسقط / باكو",
            ianaTimeZoneId = "Asia/Dubai",
            majorCitiesEn = "Dubai / Abu Dhabi / Muscat / Baku"
        ),
        TimeZoneOption(
            id = "Asia/Karachi",
            gmtOffsetLabel = "GMT+5",
            majorCities = "إسلام آباد / كراتشي / طشقند",
            ianaTimeZoneId = "Asia/Karachi",
            majorCitiesEn = "Islamabad / Karachi / Tashkent"
        ),
        TimeZoneOption(
            id = "Asia/Dhaka",
            gmtOffsetLabel = "GMT+6",
            majorCities = "دكا / ألماتي",
            ianaTimeZoneId = "Asia/Dhaka",
            majorCitiesEn = "Dhaka / Almaty"
        ),
        TimeZoneOption(
            id = "Asia/Jakarta",
            gmtOffsetLabel = "GMT+7",
            majorCities = "جاكرتا / سومطرة",
            ianaTimeZoneId = "Asia/Jakarta",
            majorCitiesEn = "Jakarta / Sumatra"
        ),
        TimeZoneOption(
            id = "Asia/Kuala_Lumpur",
            gmtOffsetLabel = "GMT+8",
            majorCities = "كوالالمبور / بروناي",
            ianaTimeZoneId = "Asia/Kuala_Lumpur",
            majorCitiesEn = "Kuala Lumpur / Brunei"
        ),
        TimeZoneOption(
            id = "America/New_York",
            gmtOffsetLabel = "GMT-5",
            majorCities = "نيويورك / مونتريال",
            ianaTimeZoneId = "America/New_York",
            majorCitiesEn = "New York / Montreal"
        ),
        TimeZoneOption(
            id = "America/Los_Angeles",
            gmtOffsetLabel = "GMT-8",
            majorCities = "كاليفورنيا / فانكوفر",
            ianaTimeZoneId = "America/Los_Angeles",
            majorCitiesEn = "California / Vancouver"
        )
    )

    private val AVAILABLE_ZONE_IDS: Set<String> by lazy {
        TimeZone.getAvailableIDs().toSet()
    }

    fun getAllOptions(): List<TimeZoneOption> = OPTIONS

    fun getDefaultOption(): TimeZoneOption = OPTIONS[0]

    fun findByIanaId(ianaId: String?): TimeZoneOption {
        if (ianaId.isNullOrBlank()) return getDefaultOption()
        return OPTIONS.firstOrNull {
            it.ianaTimeZoneId.equals(ianaId, ignoreCase = true) ||
                it.id.equals(ianaId, ignoreCase = true) ||
                it.gmtOffsetLabel.equals(ianaId, ignoreCase = true)
        } ?: getDefaultOption()
    }

    fun findById(id: String?): TimeZoneOption = findByIanaId(id)

    fun detectCurrentDeviceOption(): TimeZoneOption {
        return try {
            val currentTz = TimeZone.getDefault()
            val localId = currentTz.id
            val exact = OPTIONS.firstOrNull {
                it.ianaTimeZoneId.equals(localId, ignoreCase = true) || it.id.equals(localId, ignoreCase = true)
            }
            if (exact != null) return exact

            val now = com.drmohammed.antiporn.core.time.TrustedTimeProvider.currentTimeMillis()
            val currentOffset = currentTz.getOffset(now)
            OPTIONS.firstOrNull {
                TimeZone.getTimeZone(it.ianaTimeZoneId).getOffset(now) == currentOffset
            } ?: getDefaultOption()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed detecting current device timezone; falling back to default")
            getDefaultOption()
        }
    }

    fun isValidIanaId(ianaId: String?): Boolean {
        if (ianaId.isNullOrBlank()) return false
        if (OPTIONS.any { it.ianaTimeZoneId.equals(ianaId, ignoreCase = true) || it.id.equals(ianaId, ignoreCase = true) }) {
            return true
        }
        return AVAILABLE_ZONE_IDS.contains(ianaId)
    }
}
