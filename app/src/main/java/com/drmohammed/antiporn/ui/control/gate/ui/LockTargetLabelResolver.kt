package com.drmohammed.antiporn.ui.control.gate.ui

import android.content.Context
import android.content.res.Configuration
import androidx.annotation.DrawableRes
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.repository.PolicyRepository
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Maps canonical [LockTargetIds] (`page:*` and `opt:*`) and [SelfControlLockType] entries
 * to localized Arabic/English labels, pill micro-labels, vector icon resources, and compact
 * tabular countdown text.
 */
object LockTargetLabelResolver {

    fun resolveTargetLabel(
        context: Context,
        targetId: String,
        policy: DevicePolicyBundle? = null
    ): String = when (targetId) {
        // Pages
        LockTargetIds.PAGE_WEB_FILTER -> context.getString(R.string.lock_target_page_web_filter)
        LockTargetIds.PAGE_HIDDEN_BROWSER -> context.getString(R.string.lock_target_page_hidden_browser)
        LockTargetIds.PAGE_CURFEW -> context.getString(R.string.lock_target_page_curfew)
        LockTargetIds.PAGE_FORTRESSES -> context.getString(R.string.lock_target_page_fortresses)
        LockTargetIds.PAGE_APP_MANAGER -> context.getString(R.string.lock_target_page_app_manager)
        LockTargetIds.PAGE_APP_GROUPS -> context.getString(R.string.lock_target_page_app_groups)
        LockTargetIds.PAGE_WAQFA -> context.getString(R.string.lock_target_page_waqfa)
        LockTargetIds.PAGE_WORD_SHIELD -> context.getString(R.string.lock_target_page_word_shield)
        LockTargetIds.PAGE_PAGE_SHIELD -> context.getString(R.string.lock_target_page_page_shield)
        LockTargetIds.PAGE_OTHER_SETTINGS -> context.getString(R.string.lock_target_page_other_settings)

        // Web Filter
        LockTargetIds.WEB_DNS -> context.getString(R.string.lock_target_web_dns)
        LockTargetIds.WEB_SITE_MODE -> context.getString(R.string.lock_target_web_site_mode)
        LockTargetIds.WEB_SITE_RULES -> context.getString(R.string.lock_target_web_site_rules)
        LockTargetIds.WEB_EXTERNAL_VPN -> context.getString(R.string.lock_target_web_external_vpn)
        LockTargetIds.WEB_INCOGNITO -> context.getString(R.string.lock_target_web_incognito)
        LockTargetIds.WEB_YOUTUBE_RESTRICTED -> context.getString(R.string.lock_target_web_youtube_restricted)
        LockTargetIds.WEB_FORCE_GOOGLE -> context.getString(R.string.lock_target_web_force_google)
        LockTargetIds.WEB_FULL_SYSTEM -> context.getString(R.string.lock_target_web_full_system)
        LockTargetIds.WEB_BLOCK_ADS -> context.getString(R.string.lock_target_web_block_ads)
        LockTargetIds.WEB_LOCAL_VPN_FALLBACK -> context.getString(R.string.lock_target_web_local_vpn_fallback)

        // Curfew
        LockTargetIds.CURFEW_MASTER -> context.getString(R.string.lock_target_curfew_master)
        LockTargetIds.CURFEW_SCHEDULE -> context.getString(R.string.lock_target_curfew_schedule)
        LockTargetIds.CURFEW_WEEKEND -> context.getString(R.string.lock_target_curfew_weekend)
        LockTargetIds.CURFEW_APP_MODE -> context.getString(R.string.lock_target_curfew_app_mode)
        LockTargetIds.CURFEW_INTERNET_KILL -> context.getString(R.string.lock_target_curfew_internet_kill)
        LockTargetIds.CURFEW_APPS -> context.getString(R.string.lock_target_curfew_apps)
        LockTargetIds.CURFEW_EARLY_UNLOCK -> context.getString(R.string.lock_target_curfew_early_unlock)

        // Fortresses
        LockTargetIds.FORTRESS_EMERGENCY -> context.getString(R.string.lock_target_fortress_emergency)
        LockTargetIds.FORTRESS_EARLY_UNLOCK -> context.getString(R.string.lock_target_fortress_early_unlock)

        // Apps & Groups
        LockTargetIds.APP_NEW_INSTALLS -> context.getString(R.string.lock_target_app_new_installs)
        LockTargetIds.APP_UNFREEZE_GLOBAL -> context.getString(R.string.lock_target_app_unfreeze_global)
        LockTargetIds.APP_SESSION_COOLDOWN -> context.getString(R.string.lock_target_app_session_cooldown)

        // Waqfa
        LockTargetIds.WAQFA_MASTER -> context.getString(R.string.lock_target_waqfa_master)
        LockTargetIds.WAQFA_APPS -> context.getString(R.string.lock_target_waqfa_apps)
        LockTargetIds.WAQFA_PAUSE_MODE -> context.getString(R.string.lock_target_waqfa_pause_mode)
        LockTargetIds.WAQFA_PROGRESSIVE_DELAY -> context.getString(R.string.lock_target_waqfa_progressive_delay)
        LockTargetIds.WAQFA_REASON_REQUIRED -> context.getString(R.string.lock_target_waqfa_reason_required)
        LockTargetIds.WAQFA_CUSTOM_DURATION -> context.getString(R.string.lock_target_waqfa_custom_duration)
        LockTargetIds.WAQFA_OPEN_SESSION -> context.getString(R.string.lock_target_waqfa_open_session)
        LockTargetIds.WAQFA_REACTION_COOLDOWN -> context.getString(R.string.lock_target_waqfa_reaction_cooldown)

        // Hidden Browser
        LockTargetIds.HB_MASTER -> context.getString(R.string.lock_target_hb_master)
        LockTargetIds.HB_APPS -> context.getString(R.string.lock_target_hb_apps)
        LockTargetIds.HB_REACTION -> context.getString(R.string.lock_target_hb_reaction)

        // Word Shield
        LockTargetIds.WS_MASTER -> context.getString(R.string.lock_target_ws_master)
        LockTargetIds.WS_WORDS -> context.getString(R.string.lock_target_ws_words)
        LockTargetIds.WS_REACTION -> context.getString(R.string.lock_target_ws_reaction)
        LockTargetIds.WS_SCOPE -> context.getString(R.string.lock_target_ws_scope)

        // Other Settings
        LockTargetIds.OTHER_DATETIME -> context.getString(R.string.lock_target_other_datetime)
        LockTargetIds.OTHER_TIMEZONE -> context.getString(R.string.lock_target_other_timezone)
        LockTargetIds.OTHER_CLEAR_DATA -> context.getString(R.string.lock_target_other_clear_data)
        LockTargetIds.OTHER_DUAL_APPS -> context.getString(R.string.lock_target_other_dual_apps)
        LockTargetIds.OTHER_TETHERING -> context.getString(R.string.lock_target_other_tethering)
        LockTargetIds.OTHER_KEEP_ALIVE -> context.getString(R.string.lock_target_other_keep_alive)
        LockTargetIds.OTHER_RECENTS_GUARD -> context.getString(R.string.lock_target_other_recents_guard)

        else -> resolveDynamicTargetLabel(context, targetId, policy)
    }

    fun resolveTargetLabelForLocale(
        context: Context,
        targetId: String,
        localeTag: String,
        policy: DevicePolicyBundle? = null
    ): String {
        val localized = createLocalizedContext(context, localeTag)
        return resolveTargetLabel(localized, targetId, policy)
    }

    fun resolveRequestedActionSummary(
        context: Context,
        targetId: String,
        localeTag: String? = null,
        policy: DevicePolicyBundle? = null
    ): String {
        val ctx = if (!localeTag.isNullOrBlank()) createLocalizedContext(context, localeTag) else context
        return when (targetId) {
            LockTargetIds.WEB_DNS -> ctx.getString(R.string.lock_action_summary_web_dns)
            LockTargetIds.WEB_SITE_MODE -> ctx.getString(R.string.lock_action_summary_web_site_mode)
            LockTargetIds.WEB_SITE_RULES -> ctx.getString(R.string.lock_action_summary_web_site_rules)
            LockTargetIds.CURFEW_SCHEDULE -> ctx.getString(R.string.lock_action_summary_curfew_schedule)
            LockTargetIds.CURFEW_WEEKEND -> ctx.getString(R.string.lock_action_summary_curfew_weekend)
            LockTargetIds.CURFEW_APP_MODE -> ctx.getString(R.string.lock_action_summary_curfew_app_mode)
            LockTargetIds.CURFEW_APPS -> ctx.getString(R.string.lock_action_summary_curfew_apps)
            LockTargetIds.OTHER_TIMEZONE -> ctx.getString(R.string.lock_action_summary_other_timezone)
            LockTargetIds.OTHER_CLEAR_DATA -> ctx.getString(R.string.lock_action_summary_other_clear_data)
            LockTargetIds.OTHER_DUAL_APPS -> ctx.getString(R.string.lock_action_summary_other_dual_apps)
            LockTargetIds.WAQFA_APPS -> ctx.getString(R.string.lock_action_summary_waqfa_apps)
            LockTargetIds.HB_APPS -> ctx.getString(R.string.lock_action_summary_hb_apps)
            LockTargetIds.WS_WORDS -> ctx.getString(R.string.lock_action_summary_ws_words)
            in DISABLE_ACTION_TARGETS -> ctx.getString(
                R.string.lock_action_summary_disable,
                resolveTargetLabel(ctx, targetId, policy)
            )
            else -> ctx.getString(
                R.string.lock_action_summary_default,
                resolveTargetLabel(ctx, targetId, policy)
            )
        }
    }

    private fun createLocalizedContext(context: Context, localeTag: String): Context {
        val base = context.applicationContext ?: context
        val config = Configuration(base.resources.configuration)
        config.setLocale(Locale.forLanguageTag(localeTag))
        return base.createConfigurationContext(config)
    }

    private val DISABLE_ACTION_TARGETS: Set<String> = setOf(
        LockTargetIds.WEB_EXTERNAL_VPN,
        LockTargetIds.WEB_INCOGNITO,
        LockTargetIds.WEB_YOUTUBE_RESTRICTED,
        LockTargetIds.WEB_FORCE_GOOGLE,
        LockTargetIds.WEB_FULL_SYSTEM,
        LockTargetIds.WEB_BLOCK_ADS,
        LockTargetIds.WEB_LOCAL_VPN_FALLBACK,
        LockTargetIds.CURFEW_MASTER,
        LockTargetIds.CURFEW_INTERNET_KILL,
        LockTargetIds.OTHER_DATETIME,
        LockTargetIds.OTHER_TETHERING,
        LockTargetIds.OTHER_KEEP_ALIVE,
        LockTargetIds.OTHER_RECENTS_GUARD,
        LockTargetIds.WAQFA_MASTER,
        LockTargetIds.HB_MASTER,
        LockTargetIds.WS_MASTER,
        LockTargetIds.APP_NEW_INSTALLS
    )

    private fun resolveDynamicTargetLabel(
        context: Context,
        targetId: String,
        policy: DevicePolicyBundle?
    ): String {
        return when {
            targetId.startsWith("opt:fortress:") -> {
                val id = targetId.removePrefix("opt:fortress:")
                val generic = context.getString(R.string.lock_target_fortress_generic)
                val effectivePolicy = policy ?: runCatching {
                    PolicyRepository.getInstance(context.applicationContext ?: context).getCurrentPolicy()
                }.getOrNull()
                val name = effectivePolicy?.fortressesConfig
                    ?.findById(id)
                    ?.resolveDisplayName(context)
                    ?.takeIf { it.isNotBlank() && it != id }
                if (name != null) "$generic: $name" else generic
            }
            targetId.startsWith("opt:app_group:") -> {
                val id = targetId.removePrefix("opt:app_group:")
                val generic = context.getString(R.string.lock_target_app_group_generic)
                val effectivePolicy = policy ?: runCatching {
                    PolicyRepository.getInstance(context.applicationContext ?: context).getCurrentPolicy()
                }.getOrNull()
                val name = effectivePolicy?.appTimerConfig
                    ?.appGroups
                    ?.firstOrNull { it.id == id }
                    ?.name
                    ?.takeIf { it.isNotBlank() }
                if (name != null) "$generic: $name" else generic
            }
            targetId.startsWith("opt:app:") -> {
                val suffix = targetId.removePrefix("opt:app:")
                val pkg = suffix.substringBefore(':')
                val aspect = suffix.substringAfter(':', "")
                val appLabel = resolveAppLabel(context, pkg)
                val aspectLabel = when (aspect) {
                    "freeze_247" -> context.getString(R.string.lock_target_app_freeze_247)
                    "daily_timer" -> context.getString(R.string.lock_target_app_daily_timer)
                    "session_limit" -> context.getString(R.string.lock_target_app_session_limit)
                    "schedule" -> context.getString(R.string.lock_target_app_schedule)
                    "curfew_allow" -> context.getString(R.string.lock_target_app_curfew_allow)
                    "protect" -> context.getString(R.string.lock_target_app_protect)
                    else -> ""
                }
                if (aspectLabel.isNotEmpty()) "$aspectLabel • $appLabel" else appLabel
            }
            else -> targetId
        }
    }

    private fun resolveAppLabel(context: Context, packageName: String): String {
        if (packageName.isBlank()) return packageName
        return runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
        }.getOrDefault(packageName)
    }

    fun resolveLockTypeName(context: Context, type: SelfControlLockType): String = when (type) {
        SelfControlLockType.TIME_LOCK_VAULT -> context.getString(R.string.lock_name_timelock)
        SelfControlLockType.DELAYED_UNLOCK -> context.getString(R.string.lock_name_delayed_unlock)
        SelfControlLockType.WILLPOWER_WINDOW -> context.getString(R.string.lock_name_willpower)
        SelfControlLockType.CHARGER -> context.getString(R.string.lock_name_charger)
        SelfControlLockType.MOTIVATIONAL_PARAGRAPH -> context.getString(R.string.lock_name_paragraph)
        SelfControlLockType.RANDOM_SECRET_CODE -> context.getString(R.string.lock_name_secret_code)
        SelfControlLockType.NFC_TAG -> context.getString(R.string.lock_name_nfc)
        SelfControlLockType.QR_CODE -> context.getString(R.string.lock_name_qr)
        SelfControlLockType.GUARDIAN_APPROVAL -> context.getString(R.string.lock_name_guardian_approval)
    }

    fun resolveLockTypeShortLabel(context: Context, type: SelfControlLockType): String = when (type) {
        SelfControlLockType.TIME_LOCK_VAULT -> context.getString(R.string.lock_pill_short_timelock)
        SelfControlLockType.DELAYED_UNLOCK -> context.getString(R.string.lock_pill_short_delay)
        SelfControlLockType.WILLPOWER_WINDOW -> context.getString(R.string.lock_pill_short_window)
        SelfControlLockType.CHARGER -> context.getString(R.string.lock_pill_short_charger)
        SelfControlLockType.MOTIVATIONAL_PARAGRAPH -> context.getString(R.string.lock_pill_short_paragraph)
        SelfControlLockType.RANDOM_SECRET_CODE -> context.getString(R.string.lock_pill_short_key)
        SelfControlLockType.NFC_TAG -> context.getString(R.string.lock_pill_short_nfc)
        SelfControlLockType.QR_CODE -> context.getString(R.string.lock_pill_short_qr)
        SelfControlLockType.GUARDIAN_APPROVAL -> context.getString(R.string.lock_pill_short_guardian_approval)
    }

    @DrawableRes
    fun resolveLockTypeIconRes(type: SelfControlLockType): Int = when (type) {
        SelfControlLockType.TIME_LOCK_VAULT -> R.drawable.ic_lock_hourglass
        SelfControlLockType.DELAYED_UNLOCK -> R.drawable.ic_lock_delay
        SelfControlLockType.WILLPOWER_WINDOW -> R.drawable.ic_lock_willpower
        SelfControlLockType.CHARGER -> R.drawable.ic_lock_charger
        SelfControlLockType.MOTIVATIONAL_PARAGRAPH -> R.drawable.ic_lock_paragraph
        SelfControlLockType.RANDOM_SECRET_CODE -> R.drawable.ic_lock_key
        SelfControlLockType.NFC_TAG -> R.drawable.ic_lock_nfc
        SelfControlLockType.QR_CODE -> R.drawable.ic_lock_qr
        SelfControlLockType.GUARDIAN_APPROVAL -> R.drawable.ic_shield_device_owner
    }

    fun formatCompactCountdown(context: Context, remainingMs: Long): String {
        val safeMs = remainingMs.coerceAtLeast(0L)
        val totalMinutes = TimeUnit.MILLISECONDS.toMinutes(safeMs)
        val days = totalMinutes / (24 * 60)
        val hours = totalMinutes / 60
        return when {
            days >= 1 -> context.getString(R.string.lock_compact_days, days)
            hours >= 1 -> context.getString(R.string.lock_compact_hours, hours)
            totalMinutes >= 1 -> context.getString(R.string.lock_compact_mins, totalMinutes)
            else -> context.getString(R.string.lock_compact_under_min)
        }
    }

    fun formatReadableDuration(context: Context, remainingMs: Long): String {
        val safeMs = remainingMs.coerceAtLeast(0L)
        val totalMinutes = TimeUnit.MILLISECONDS.toMinutes(safeMs)
        val days = totalMinutes / (24 * 60)
        val hours = (totalMinutes % (24 * 60)) / 60
        val mins = totalMinutes % 60
        return when {
            days > 0 -> context.getString(R.string.gate_duration_days_hours, days, hours)
            hours > 0 -> context.getString(R.string.gate_duration_hours_mins, hours, mins)
            else -> context.getString(R.string.gate_duration_mins, mins.coerceAtLeast(1))
        }
    }

    fun formatUnlockEta(
        context: Context,
        remainingMs: Long,
        nowWallMs: Long = System.currentTimeMillis()
    ): String {
        val safeRemaining = remainingMs.coerceAtLeast(0L)
        val targetMs = if (safeRemaining > Long.MAX_VALUE - nowWallMs) {
            Long.MAX_VALUE
        } else {
            nowWallMs + safeRemaining
        }
        val timeStr = android.text.format.DateFormat.getTimeFormat(context)
            .format(java.util.Date(targetMs))
        val nowCal = java.util.Calendar.getInstance().apply { timeInMillis = nowWallMs }
        val targetCal = java.util.Calendar.getInstance().apply { timeInMillis = targetMs }
        val sameDay = nowCal.get(java.util.Calendar.YEAR) == targetCal.get(java.util.Calendar.YEAR) &&
            nowCal.get(java.util.Calendar.DAY_OF_YEAR) == targetCal.get(java.util.Calendar.DAY_OF_YEAR)
        val tomorrowCal = (nowCal.clone() as java.util.Calendar).apply {
            add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        val isTomorrow = tomorrowCal.get(java.util.Calendar.YEAR) == targetCal.get(java.util.Calendar.YEAR) &&
            tomorrowCal.get(java.util.Calendar.DAY_OF_YEAR) == targetCal.get(java.util.Calendar.DAY_OF_YEAR)
        return when {
            sameDay -> context.getString(R.string.lock_eta_today, timeStr)
            isTomorrow -> context.getString(R.string.lock_eta_tomorrow, timeStr)
            else -> {
                val dateStr = android.text.format.DateFormat.getMediumDateFormat(context)
                    .format(java.util.Date(targetMs))
                context.getString(R.string.lock_eta_date_time_fmt, dateStr, timeStr)
            }
        }
    }
}
