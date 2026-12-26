package com.drmohammed.antiporn.notification

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class NotificationPrivacyStringsTest {

    private val notificationKeyRegex = Regex(
        "(notif|channel|dns_vpn_notification|ai_service_notification|ai_service_resume_prompt|curfew_vpn_notification|watchdog_notification|guardian_alert_|guardian_deactivation_|guardian_self_control_alert_|toast_guardian_deactivation_alert)",
        RegexOption.IGNORE_CASE
    )

    // UI settings labels and dedicated in-app-only alert cards are excluded; only OS-visible notifications & channels are audited
    private val inAppSettingsOnlyPrefixes = listOf(
        "notif_pref_",
        "notif_settings_",
        "settings_notifications_",
        "empty_notifications_",
        "confirm_clear_notifications_",
        "action_clear_notifications",
        "title_notification_center",
        "ota_beta_channel_"
    )

    // In-app UI card strings (OS notifications use dedicated notif_guardian_* keys)
    private val inAppOnlyKeys = setOf(
        "guardian_alert_a11y_tamper_title",
        "guardian_alert_a11y_tamper_msg",
        "guardian_alert_a11y_pending_title",
        "guardian_alert_a11y_pending_msg",
        "guardian_alert_a11y_pending_qr_title",
        "guardian_alert_a11y_pending_qr_msg",
        "guardian_alert_usage_access_pending_title",
        "guardian_alert_usage_access_pending_msg",
        "guardian_self_control_alert_msg",
        "guardian_self_control_alert_msg_no_time",
        "guardian_deactivation_alert_msg"
    )

    private val arabicDiacriticsRegex = Regex("[\\u064B-\\u065F\\u0670\\u0640]")

    private fun normalizeForMatch(input: String): String {
        return arabicDiacriticsRegex.replace(input, "")
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ة', 'ه')
            .lowercase()
    }

    private val forbiddenTerms = listOf(
        "إباحي", "اباحي", "إباحية", "اباحية",
        "العورات", "عورات", "غض البصر",
        "المكفول", "المُتابَع", "المشرف", "مشرفك",
        "التلاعب", "صفحة محظورة", "درع الكلمات", "المتصفحات المخفية",
        "شديد الخطورة", "فك حظر الطوارئ", "التقاط الشاشة",
        "porn", "adult content", "nsfw", "nudity", "vision guard",
        "ward", "guardian", "tamper", "high-risk", "high security risks",
        "blocked page", "word shield", "hidden browser"
    )

    @Test
    fun notificationAndChannelStrings_containNoEmbarrassingOrRevealingTerms() {
        val resourceFiles = listOf(
            "src/main/res/values/strings.xml",
            "src/main/res/values-ar/strings.xml",
            "src/main/res/values-en/strings.xml"
        ).map { rel ->
            File("app/$rel").takeIf { it.exists() } ?: File(rel)
        }

        val violations = mutableListOf<String>()
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        }

        val normalizedForbidden = forbiddenTerms.map { it to normalizeForMatch(it) }

        for (file in resourceFiles) {
            assertTrue("Missing resource file: ${file.absolutePath}", file.exists())
            val doc = factory.newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("string")
            for (i in 0 until nodes.length) {
                val elem = nodes.item(i)
                val key = elem.attributes?.getNamedItem("name")?.nodeValue ?: continue
                if (!notificationKeyRegex.containsMatchIn(key)) continue
                if (inAppSettingsOnlyPrefixes.any { key.startsWith(it) }) continue
                if (key in inAppOnlyKeys) continue

                val value = elem.textContent.orEmpty()
                val normalized = normalizeForMatch(value)
                for ((term, normTerm) in normalizedForbidden) {
                    if (normalized.contains(normTerm)) {
                        violations += "${file.path} -> $key contains forbidden term '$term': \"$value\""
                    }
                }
            }
        }

        assertTrue(
            "Found embarrassing/revealing terms in OS notification strings:\n" + violations.joinToString("\n"),
            violations.isEmpty()
        )
    }
}
