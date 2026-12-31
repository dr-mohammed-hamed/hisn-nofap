package com.drmohammed.antiporn.provisioning

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ProvisioningCopyParityTest {

    private val placeholderRegex = Regex("""%(\d+\$)?[sd]""")

    private fun resolveResFile(relativePath: String): File {
        val candidates = listOf(
            File("src/main/res/$relativePath"),
            File("app/src/main/res/$relativePath")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun parseStrings(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        return buildMap {
            for (i in 0 until nodes.length) {
                val node = nodes.item(i)
                val name = node.attributes?.getNamedItem("name")?.nodeValue ?: continue
                put(name, node.textContent.orEmpty())
            }
        }
    }

    private fun placeholders(text: String): List<String> =
        placeholderRegex.findAll(text).map { it.value }.sorted().toList()

    @Test
    fun phase4Strings_haveExactKeyAndPlaceholderParityAcrossAllThreeLocales() {
        val defaultStrings = parseStrings(resolveResFile("values/strings.xml"))
        val arStrings = parseStrings(resolveResFile("values-ar/strings.xml"))
        val enStrings = parseStrings(resolveResFile("values-en/strings.xml"))

        val phase4Keys = listOf(
            "a11y_onboarding_silent_upgrade_bullet_banking",
            "a11y_onboarding_silent_upgrade_bullet_vision",
            "banking_mode_hint_a11y_off",
            "card_banking_list_desc",
            "coach_notif_pairing_code_redirect",
            "dialog_danger_private_space_desc",
            "dialog_danger_private_space_preventive_desc",
            "dialog_danger_private_space_still_exists",
            "dialog_danger_samsung_and_private_space_preventive_desc",
            "dialog_danger_secondary_space_legacy_desc",
            "dialog_danger_xiaomi_and_private_space_preventive_desc",
            "dialog_danger_xiaomi_second_space_preventive_desc",
            "dialog_danger_xiaomi_second_space_preventive_title",
            "dialog_post_provision_dev_opts_msg",
            "do_silent_activation_desc_active",
            "do_silent_activation_status_active",
            "provisioning_account_label_payment_app",
            "provisioning_accounts_notif_public_desc",
            "provisioning_blocking_btn_confirm_selected_count",
            "provisioning_blocking_cat_work_profile_note",
            "provisioning_blocking_consent_checkbox",
            "provisioning_blocking_irreversible_warning",
            "provisioning_blocking_select_row",
            "provisioning_btn_hide_alternatives",
            "provisioning_btn_reopen_wireless_settings",
            "provisioning_btn_show_alternatives",
            "provisioning_completed_steps_all_ready",
            "provisioning_completed_steps_summary",
            "provisioning_connect_recovery_subtitle",
            "provisioning_connect_recovery_title",
            "provisioning_error_freeze_ledger_corrupt",
            "provisioning_error_profile_owner_conflict",
            "provisioning_error_remove_secondary_user_partial",
            "provisioning_error_remove_succeeded_promotion_failed",
            "provisioning_error_secondary_users_generic",
            "provisioning_error_unsupported_user",
            "provisioning_error_wrong_pairing_code",
            "provisioning_fast_path_btn_activate",
            "provisioning_fast_path_btn_enable_wireless",
            "provisioning_fast_path_desc_enable_wireless",
            "provisioning_fast_path_desc_ready",
            "provisioning_fast_path_title",
            "provisioning_fgs_start_failed",
            "provisioning_hint_mobile_data_always_on",
            "provisioning_hint_samsung_detailed_popup",
            "provisioning_hint_xiaomi_floating_notif",
            "provisioning_local_network_perm_denied",
            "provisioning_manual_ports_same_warning",
            "provisioning_notif_tips_title",
            "provisioning_oem_btn_already_enabled",
            "provisioning_oem_btn_jump_samsung_autoblocker",
            "provisioning_oem_coloros6_manual_scroll_hint",
            "provisioning_oem_dialog_samsung_autoblocker_desc",
            "provisioning_oem_samsung_autoblocker_desc",
            "provisioning_oem_samsung_autoblocker_title",
            "provisioning_open_app_settings",
            "provisioning_partial_success_adb_wifi_on",
            "provisioning_partial_success_btn_continue",
            "provisioning_partial_success_btn_finish_upgrade",
            "provisioning_partial_success_desc",
            "provisioning_partial_success_dns_failed",
            "provisioning_partial_success_missing_usage",
            "provisioning_partial_success_missing_wss",
            "provisioning_partial_success_title",
            "provisioning_prompt_ack_required_desc",
            "provisioning_prompt_busy_desc",
            "provisioning_prompt_busy_title",
            "provisioning_prompt_missing_port_desc",
            "provisioning_setup_cancel",
            "provisioning_setup_failed_subtitle",
            "provisioning_setup_failed_title",
            "provisioning_setup_retry",
            "provisioning_setup_shields_deferred_label",
            "provisioning_setup_shields_partial_note",
            "provisioning_zero_account_banner_desc",
            "provisioning_zero_account_banner_title",
            "silent_upgrade_connect_recovery_btn",
            "silent_upgrade_connect_recovery_desc",
            "silent_upgrade_connect_recovery_title",
            "silent_upgrade_dev_opts_btn_done",
            "silent_upgrade_dev_opts_btn_open_settings",
            "silent_upgrade_dev_opts_disable_failed_msg",
            "silent_upgrade_dev_opts_disable_failed_title",
            "silent_upgrade_dev_opts_disabled_toast",
            "silent_upgrade_dev_opts_kept_for_recovery",
            "silent_upgrade_dev_opts_notif_desc",
            "silent_upgrade_dev_opts_notif_title",
            "silent_upgrade_dev_opts_review_btn_keep",
            "silent_upgrade_dev_opts_review_btn_turn_off",
            "silent_upgrade_dev_opts_review_msg_both",
            "silent_upgrade_dev_opts_review_msg_dev_only",
            "silent_upgrade_dev_opts_review_msg_usb_only",
            "silent_upgrade_dev_opts_review_title",
            "silent_upgrade_disclosure_text",
            "silent_upgrade_fast_path_desc",
            "silent_upgrade_fast_path_title",
            "silent_upgrade_oem_card_realme_reboot_hint",
            "silent_upgrade_partial_success_manual_a11y",
            "silent_upgrade_prestep_realme_unknown_desc",
            "silent_upgrade_prestep_realme_unknown_title",
            "silent_upgrade_prestep_xiaomi_unknown_desc",
            "silent_upgrade_prestep_xiaomi_unknown_title",
            "silent_upgrade_prompt_stale_reopen_desc",
            "silent_upgrade_radar_manual_ready",
            "silent_upgrade_radar_ready",
            "toast_app_op_not_device_owner",
            "toast_app_op_package_not_found",
            "toast_app_op_verify_read_error",
            "toast_copy_failed",
            "toast_freeze_failed_error",
            "toast_open_link_failed",
            "toast_unfreeze_failed_error"
        )

        for (key in phase4Keys) {
            val vDefault = defaultStrings[key]
            val vAr = arStrings[key]
            val vEn = enStrings[key]
            assertTrue("Missing key $key in values/strings.xml", !vDefault.isNullOrBlank())
            assertTrue("Missing key $key in values-ar/strings.xml", !vAr.isNullOrBlank())
            assertTrue("Missing key $key in values-en/strings.xml", !vEn.isNullOrBlank())
            assertEquals("Default and AR should match for $key", vDefault, vAr)
            assertEquals("Placeholder mismatch for $key (ar vs en)", placeholders(vAr!!), placeholders(vEn!!))
        }
    }

    @Test
    fun genericUiStrings_excludeRegionalInstaPayAndNonSamsungSecureFolderLeaks() {
        val locales = listOf("values/strings.xml", "values-ar/strings.xml", "values-en/strings.xml")
        val noInstaPayKeys = listOf(
            "dialog_post_provision_dev_opts_msg",
            "card_banking_list_desc",
            "banking_mode_hint_a11y_off"
        )
        val noSecureFolderKeys = listOf(
            "dialog_danger_private_space_desc",
            "dialog_danger_private_space_still_exists",
            "provisioning_prompt_ack_required_desc",
            "dialog_danger_xiaomi_second_space_preventive_desc",
            "dialog_danger_xiaomi_and_private_space_preventive_desc",
            "dialog_danger_private_space_preventive_desc",
            "dialog_danger_secondary_space_legacy_desc",
            "provisioning_error_secondary_users_generic"
        )
        val noPrivateSpaceKeys = listOf(
            "dialog_danger_secondary_space_legacy_desc"
        )
        val noBenignCloneScareKeys = listOf(
            "dialog_danger_xiaomi_second_space_preventive_desc",
            "dialog_danger_xiaomi_and_private_space_preventive_desc"
        )

        for (path in locales) {
            val map = parseStrings(resolveResFile(path))
            for (key in noInstaPayKeys) {
                val text = map[key].orEmpty()
                assertFalse("$path:$key must not mention InstaPay", text.contains("InstaPay", ignoreCase = true))
                assertFalse("$path:$key must not mention إنستاباي", text.contains("إنستاباي"))
            }
            for (key in noSecureFolderKeys) {
                val text = map[key].orEmpty()
                assertFalse("$path:$key must not leak Secure Folder", text.contains("Secure Folder", ignoreCase = true))
                assertFalse("$path:$key must not leak المجلد الآمن", text.contains("المجلد الآمن"))
            }
            for (key in noPrivateSpaceKeys) {
                val text = map[key].orEmpty()
                assertFalse("$path:$key must not mention Private Space", text.contains("Private Space", ignoreCase = true))
                assertFalse("$path:$key must not mention المساحة الخاصة", text.contains("المساحة الخاصة"))
            }
            for (key in noBenignCloneScareKeys) {
                val text = map[key].orEmpty()
                assertFalse("$path:$key must not scare about WhatsApp clones", text.contains("WhatsApp", ignoreCase = true))
                assertFalse("$path:$key must not scare about واتساب", text.contains("واتساب"))
                assertFalse("$path:$key must not scare about Dual Apps", text.contains("Dual Apps", ignoreCase = true))
            }
        }
    }

    @Test
    fun blockingSecondaryUsersLayouts_disableCheckboxStateRestorationToPreventAutoSelection() {
        val itemXml = resolveResFile("layout/item_blocking_secondary_user.xml").readText()
        val dialogXml = resolveResFile("layout/dialog_blocking_secondary_users.xml").readText()
        assertTrue(
            "D04: item_blocking_secondary_user.xml must set android:saveEnabled=\"false\" on row checkbox",
            itemXml.contains("android:saveEnabled=\"false\"")
        )
        assertTrue(
            "D04: dialog_blocking_secondary_users.xml must set android:saveEnabled=\"false\" on consent checkbox",
            dialogXml.contains("android:saveEnabled=\"false\"")
        )
        assertFalse(
            "dialog_blocking_secondary_users.xml must not use parameterized format string in android:text",
            dialogXml.contains("android:text=\"@string/provisioning_blocking_btn_confirm_selected_count\"")
        )
    }

    @Test
    fun phase6Strings_haveExactKeyAndPlaceholderParityAcrossAllThreeLocales() {
        val defaultStrings = parseStrings(resolveResFile("values/strings.xml"))
        val arStrings = parseStrings(resolveResFile("values-ar/strings.xml"))
        val enStrings = parseStrings(resolveResFile("values-en/strings.xml"))

        val phase6Keys = listOf(
            "provisioning_fast_path_btn_manual_port",
            "provisioning_manual_port_toggle_hide",
            "provisioning_radar_discovery_denied",
            "provisioning_radar_discovery_unavailable",
            "provisioning_manual_port_ip_error",
            "provisioning_manual_port_invalid_format",
            "provisioning_code_error_too_long",
            "provisioning_code_error_invalid_chars",
            "provisioning_disabled_wifi_required",
            "provisioning_disabled_freeze_recovery",
            "provisioning_disabled_busy_self",
            "provisioning_disabled_busy_other",
            "provisioning_disabled_enter_code",
            "provisioning_disabled_code_incomplete",
            "provisioning_disabled_missing_pairing_port",
            "provisioning_disabled_missing_connect_port",
            "provisioning_stage_preparing",
            "provisioning_stage_pairing",
            "provisioning_stage_connect_discovery",
            "provisioning_stage_connecting",
            "provisioning_stage_verifying",
            "provisioning_stage_recovering",
            "provisioning_btn_cancel_operation",
            "provisioning_cancel_requested",
            "provisioning_non_cancellable_note",
            "provisioning_notif_action_manual_entry",
            "provisioning_notif_action_complete_connect",
            "provisioning_notif_discovery_denied_desc",
            "provisioning_screen_share_hint"
        )

        for (key in phase6Keys) {
            val vDefault = defaultStrings[key]
            val vAr = arStrings[key]
            val vEn = enStrings[key]
            assertTrue("Missing key $key in values/strings.xml", !vDefault.isNullOrBlank())
            assertTrue("Missing key $key in values-ar/strings.xml", !vAr.isNullOrBlank())
            assertTrue("Missing key $key in values-en/strings.xml", !vEn.isNullOrBlank())
            assertEquals("Default and AR must match for $key", vDefault, vAr)
            assertEquals("Placeholder mismatch for $key (ar vs en)", placeholders(vAr!!), placeholders(vEn!!))
        }
    }

    @Test
    fun u04_u05_pairingAndPortInputs_disableSaveStateEnforceLtrAndAvoidSilentXmlTruncation() {
        val layouts = mapOf(
            "layout/activity_provisioning_wizard.xml" to listOf(
                "etPairingCode",
                "etSplitPairingCode",
                "etManualPairingPort",
                "etSplitManualPairingPort",
                "etManualConnectPort",
                "etSplitManualConnectPort"
            ),
            "layout/activity_silent_activation_upgrade.xml" to listOf(
                "etPairingCode",
                "etManualPairingPort",
                "etManualConnectPort"
            )
        )

        for ((path, expectedIds) in layouts) {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(resolveResFile(path))
            val editTexts = doc.getElementsByTagName("com.google.android.material.textfield.TextInputEditText")
            val byId = buildMap {
                for (i in 0 until editTexts.length) {
                    val node = editTexts.item(i)
                    val idAttr = node.attributes?.getNamedItem("android:id")?.nodeValue ?: continue
                    put(idAttr.substringAfter("@+id/"), node)
                }
            }
            for (id in expectedIds) {
                val node = byId[id]
                assertTrue("Expected $id in $path", node != null)
                val attrs = node!!.attributes
                assertEquals(
                    "$path:$id must disable view state restoration (saveEnabled=false)",
                    "false",
                    attrs?.getNamedItem("android:saveEnabled")?.nodeValue
                )
                assertEquals(
                    "$path:$id must force LTR textDirection",
                    "ltr",
                    attrs?.getNamedItem("android:textDirection")?.nodeValue
                )
                val maxLen = attrs?.getNamedItem("android:maxLength")?.nodeValue?.toIntOrNull() ?: 0
                assertTrue(
                    "$path:$id maxLength ($maxLen) must exceed valid code/port length to prevent silent paste truncation",
                    maxLen >= 20
                )
                assertFalse(
                    "$path:$id must not use stripping android:inputType=\"number\"",
                    attrs?.getNamedItem("android:inputType")?.nodeValue == "number"
                )
            }
        }
    }
}
