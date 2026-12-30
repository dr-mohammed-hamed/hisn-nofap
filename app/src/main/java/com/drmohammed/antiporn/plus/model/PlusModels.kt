package com.drmohammed.antiporn.plus.model

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

enum class PlusChannelType(val wireName: String) {
    INSTAPAY("INSTAPAY"),
    MOBILE_WALLET("MOBILE_WALLET"),
    OTHER("OTHER");

    companion object {
        fun fromWire(value: String?): PlusChannelType {
            val normalized = value?.trim()?.uppercase().orEmpty()
            return entries.firstOrNull { it.wireName == normalized } ?: OTHER
        }
    }
}

enum class PlusGiftMode(val wireName: String) {
    SELF("SELF"),
    DIRECT_CODE("DIRECT_CODE"),
    VAULT("VAULT");

    companion object {
        fun fromWire(value: String?): PlusGiftMode {
            val normalized = value?.trim()?.uppercase().orEmpty()
            return entries.firstOrNull { it.wireName == normalized } ?: SELF
        }
    }
}

data class PlusPlan(
    val id: String,
    val durationDays: Int,
    val priceEgp: Int,
    val monthlyEquivalentEgp: Int,
    val isDefault: Boolean,
    val enabled: Boolean,
    val titleAr: String,
    val titleEn: String,
    val subtitleAr: String,
    val subtitleEn: String,
    val badgeAr: String? = null,
    val badgeEn: String? = null,
    val allowCustomAmount: Boolean = false
) {
    val isPartnerPlan: Boolean
        get() = id.startsWith(PARTNER_PLAN_PREFIX)

    companion object {
        const val TRIAL_48H_ID = "trial_48h"
        const val PENDING_12H_ID = "pending_12h"
        const val PARTNER_PLAN_PREFIX = "partner_"
        const val PARTNER_500_ID = "partner_500"
        const val PARTNER_1000_ID = "partner_1000"
        const val PARTNER_CUSTOM_ID = "partner_custom"
        const val MIN_CUSTOM_AMOUNT_EGP = 10
        const val MAX_CUSTOM_AMOUNT_EGP = 100_000
    }
}

data class PlusPaymentChannel(
    val id: String,
    val type: PlusChannelType,
    val enabled: Boolean,
    val titleAr: String,
    val titleEn: String,
    val displayValue: String,
    val actionUrl: String? = null,
    val targetPackage: String? = null,
    val requiresBankingCloak: Boolean = false,
    val instructionsAr: String = "",
    val instructionsEn: String = ""
)

data class PlusTransparencyMeter(
    val enabled: Boolean = true,
    val monthLabelAr: String = "الشهر الحالي",
    val monthLabelEn: String = "Current Month",
    val coveragePercent: Int = 0,
    val activeSupportersCount: Int = 0,
    val noteAr: String = "",
    val noteEn: String = ""
)

data class PlusConfig(
    val schemaVersion: Int = 1,
    val updatedAtMs: Long = 0L,
    val plans: List<PlusPlan>,
    val transparencyMeter: PlusTransparencyMeter,
    val channels: List<PlusPaymentChannel>,
    val giftVaultEnabled: Boolean = true,
    val supportTelegramUrl: String? = null
) {
    fun enabledPlans(): List<PlusPlan> = plans.filter { it.enabled }
    fun defaultPlan(): PlusPlan? =
        enabledPlans().firstOrNull { it.isDefault } ?: enabledPlans().firstOrNull()
    fun enabledChannels(): List<PlusPaymentChannel> = channels.filter { it.enabled }

    companion object {
        const val DEFAULT_INSTAPAY_HANDLE = "mh22887565@instapay"
        const val DEFAULT_INSTAPAY_URL = "https://ipn.eg/S/mh22887565/instapay/4zd31u"
        const val INSTAPAY_PACKAGE = "com.egyptianbanks.instapay"
        const val DEFAULT_KOFI_URL = "https://ko-fi.com/dr_mohammed_hamed"
        const val DEFAULT_SUPPORT_TELEGRAM_URL = "https://t.me/hisn_org"

        fun defaultFallbackConfig(): PlusConfig = PlusDefaultConfig.build()

        fun fromJson(rawJson: String): PlusConfig? {
            if (rawJson.isBlank()) return null
            return try {
                val root = JSONObject(rawJson)
                val fallback = defaultFallbackConfig()
                val plans = parsePlans(root.optJSONArray("plans")).ifEmpty { fallback.plans }
                val channels = parseChannels(root.optJSONArray("channels")).ifEmpty { fallback.channels }
                val meter = parseMeter(root.optJSONObject("transparencyMeter"), fallback.transparencyMeter)
                PlusConfig(
                    schemaVersion = root.optInt("schemaVersion", 1),
                    updatedAtMs = root.optLong("updatedAtMs", 0L),
                    plans = plans,
                    transparencyMeter = meter,
                    channels = channels,
                    giftVaultEnabled = root.optBoolean("giftVaultEnabled", true),
                    supportTelegramUrl = if (root.has("supportTelegramUrl")) {
                        root.optNullableString("supportTelegramUrl")
                    } else {
                        DEFAULT_SUPPORT_TELEGRAM_URL
                    }
                )
            } catch (_: JSONException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun parsePlans(array: JSONArray?): List<PlusPlan> {
            if (array == null) return emptyList()
            val list = mutableListOf<PlusPlan>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                if (id.isEmpty()) continue
                val durationDays = obj.optInt("durationDays", 0)
                val priceEgp = obj.optInt("priceEgp", 0)
                if (durationDays <= 0 || priceEgp <= 0) continue
                list.add(
                    PlusPlan(
                        id = id,
                        durationDays = durationDays,
                        priceEgp = priceEgp,
                        monthlyEquivalentEgp = obj.optInt("monthlyEquivalentEgp", priceEgp),
                        isDefault = obj.optBoolean("isDefault", false),
                        enabled = obj.optBoolean("enabled", true),
                        titleAr = obj.optString("titleAr", id),
                        titleEn = obj.optString("titleEn", id),
                        subtitleAr = obj.optString("subtitleAr", ""),
                        subtitleEn = obj.optString("subtitleEn", ""),
                        badgeAr = obj.optNullableString("badgeAr"),
                        badgeEn = obj.optNullableString("badgeEn"),
                        allowCustomAmount = obj.optBoolean("allowCustomAmount", false)
                    )
                )
            }
            return list
        }

        private fun parseChannels(array: JSONArray?): List<PlusPaymentChannel> {
            if (array == null) return emptyList()
            val list = mutableListOf<PlusPaymentChannel>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                if (id.isEmpty()) continue
                list.add(
                    PlusPaymentChannel(
                        id = id,
                        type = PlusChannelType.fromWire(obj.optString("type")),
                        enabled = obj.optBoolean("enabled", true),
                        titleAr = obj.optString("titleAr", id),
                        titleEn = obj.optString("titleEn", id),
                        displayValue = obj.optString("displayValue", ""),
                        actionUrl = obj.optNullableString("actionUrl"),
                        targetPackage = obj.optNullableString("targetPackage"),
                        requiresBankingCloak = obj.optBoolean("requiresBankingCloak", false),
                        instructionsAr = obj.optString("instructionsAr", ""),
                        instructionsEn = obj.optString("instructionsEn", "")
                    )
                )
            }
            return list
        }

        private fun parseMeter(obj: JSONObject?, fallback: PlusTransparencyMeter): PlusTransparencyMeter {
            if (obj == null) return fallback
            return PlusTransparencyMeter(
                enabled = obj.optBoolean("enabled", fallback.enabled),
                monthLabelAr = obj.optString("monthLabelAr", fallback.monthLabelAr),
                monthLabelEn = obj.optString("monthLabelEn", fallback.monthLabelEn),
                coveragePercent = obj.optInt("coveragePercent", fallback.coveragePercent).coerceIn(0, 100),
                activeSupportersCount = obj.optInt("activeSupportersCount", fallback.activeSupportersCount).coerceAtLeast(0),
                noteAr = obj.optString("noteAr", fallback.noteAr),
                noteEn = obj.optString("noteEn", fallback.noteEn)
            )
        }
    }
}

data class PlusEntitlementTokenPayload(
    val version: Int,
    val licenseId: String,
    val installId: String,
    val planId: String,
    val tier: String,
    val issuedAtMs: Long,
    val expiresAtMs: Long,
    val epoch: Int
) {
    companion object {
        fun fromJson(rawJson: String): PlusEntitlementTokenPayload? {
            if (rawJson.isBlank()) return null
            return try {
                val obj = JSONObject(rawJson)
                val version = obj.optInt("v", -1)
                val licenseId = obj.optString("lid").trim()
                val installId = obj.optString("sub").trim()
                val planId = obj.optString("plan").trim()
                val tier = obj.optString("tier").trim()
                val issuedAtMs = obj.optLong("iat", -1L)
                val expiresAtMs = obj.optLong("exp", -1L)
                val epoch = obj.optInt("epoch", 1)
                if (licenseId.isEmpty() || installId.isEmpty() || planId.isEmpty() ||
                    issuedAtMs < 0L || expiresAtMs <= 0L
                ) {
                    return null
                }
                PlusEntitlementTokenPayload(
                    version = version,
                    licenseId = licenseId,
                    installId = installId,
                    planId = planId,
                    tier = tier,
                    issuedAtMs = issuedAtMs,
                    expiresAtMs = expiresAtMs,
                    epoch = epoch
                )
            } catch (_: JSONException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

data class PlusPendingRequestSummary(
    val requestId: String,
    val status: String,
    val planId: String,
    val giftMode: PlusGiftMode,
    val giftCode: String? = null,
    val rejectionReason: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("requestId", requestId)
        put("status", status)
        put("planId", planId)
        put("giftMode", giftMode.wireName)
        if (giftCode != null) put("giftCode", giftCode)
        if (rejectionReason != null) put("rejectionReason", rejectionReason)
    }

    companion object {
        fun fromJsonObject(obj: JSONObject?): PlusPendingRequestSummary? {
            if (obj == null) return null
            val requestId = obj.optString("requestId").trim()
            val status = obj.optString("status").trim().uppercase()
            if (requestId.isEmpty() || status.isEmpty()) return null
            return PlusPendingRequestSummary(
                requestId = requestId,
                status = status,
                planId = obj.optString("planId", ""),
                giftMode = PlusGiftMode.fromWire(obj.optString("giftMode")),
                giftCode = obj.optNullableString("giftCode"),
                rejectionReason = obj.optNullableString("rejectionReason")
            )
        }

        fun fromJson(rawJson: String?): PlusPendingRequestSummary? {
            if (rawJson.isNullOrBlank()) return null
            return try {
                fromJsonObject(JSONObject(rawJson))
            } catch (_: JSONException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

sealed interface PlusEntitlementState {
    data object Free : PlusEntitlementState

    data class Active(
        val token: String,
        val payload: PlusEntitlementTokenPayload,
        val inGracePeriod: Boolean,
        val daysRemaining: Int,
        val hoursRemaining: Int = daysRemaining * 24
    ) : PlusEntitlementState {
        val isTrial: Boolean get() = payload.planId == PlusPlan.TRIAL_48H_ID
        val isProvisionalPending: Boolean get() = payload.planId == PlusPlan.PENDING_12H_ID
    }

    data class PendingReview(
        val requestId: String,
        val planId: String,
        val giftMode: PlusGiftMode
    ) : PlusEntitlementState
}

data class PlusAccountSnapshot(
    val state: PlusEntitlementState = PlusEntitlementState.Free,
    val latestRequest: PlusPendingRequestSummary? = null,
    val giftVaultAvailable: Boolean = false,
    val lastSyncedAtMs: Long = 0L,
    val isRefreshing: Boolean = false,
    val trialEligible: Boolean = false,
    val trialJustExpired: Boolean = false
) {
    val isPlusActive: Boolean
        get() = state is PlusEntitlementState.Active

    val isPaidPlusActive: Boolean
        get() = (state as? PlusEntitlementState.Active)?.let { !it.isTrial && !it.isProvisionalPending } == true
}

enum class PlusConfigSource {
    FALLBACK,
    CACHE,
    REMOTE
}

data class PlusConfigSnapshot(
    val config: PlusConfig = PlusConfig.defaultFallbackConfig(),
    val source: PlusConfigSource = PlusConfigSource.FALLBACK,
    val isRefreshing: Boolean = false,
    val lastFetchedAtMs: Long = 0L
)

data class PlusMeterBaseline(
    val supportersCountAtSubmit: Int = -1,
    val configUpdatedAtSubmitMs: Long = -1L,
    val submittedAtMs: Long = 0L
)

private fun JSONObject.optNullableString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return optString(key).trim().takeIf { it.isNotEmpty() }
}
