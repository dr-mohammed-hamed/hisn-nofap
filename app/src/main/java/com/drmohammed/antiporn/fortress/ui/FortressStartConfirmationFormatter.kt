package com.drmohammed.antiporn.fortress.ui

import android.content.Context
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.fortress.model.FortressAppMode
import com.drmohammed.antiporn.fortress.model.FortressProfile
import org.jetbrains.annotations.VisibleForTesting

/**
 * Builds an accurate, localized confirmation message describing what will happen
 * when a [FortressProfile] starts.
 */
object FortressStartConfirmationFormatter {

    internal interface Strings {
        fun durationMinutes(minutes: Int): String
        fun durationHours(hours: Int): String
        fun durationHoursAndMinutes(hoursText: String, minutesText: String): String
        fun emergency(durationText: String, allowedCount: Int): String
        fun blockZero(durationText: String): String
        fun blockOne(appName: String, durationText: String): String
        fun blockMultiple(count: Int, durationText: String): String
        fun allowNetCut(allowedCount: Int, durationText: String): String
        fun allowNetCutWithBypass(allowedCount: Int, bypassCount: Int, durationText: String): String
        fun allowNoNet(allowedCount: Int, durationText: String): String
        fun kioskNote(): String
    }

    private class AndroidStrings(private val localized: Context) : Strings {
        private val res = localized.resources
        override fun durationMinutes(minutes: Int): String =
            res.getQuantityString(R.plurals.fortress_duration_minutes_plural, minutes, minutes)

        override fun durationHours(hours: Int): String =
            res.getQuantityString(R.plurals.fortress_duration_hours_plural, hours, hours)

        override fun durationHoursAndMinutes(hoursText: String, minutesText: String): String =
            localized.getString(R.string.fortress_duration_hours_and_minutes, hoursText, minutesText)

        override fun emergency(durationText: String, allowedCount: Int): String =
            res.getQuantityString(R.plurals.dialog_fortress_start_emergency_plural, allowedCount, durationText, allowedCount)

        override fun blockZero(durationText: String): String =
            localized.getString(R.string.dialog_fortress_start_block_zero, durationText)

        override fun blockOne(appName: String, durationText: String): String =
            localized.getString(R.string.dialog_fortress_start_block_one, appName, durationText)

        override fun blockMultiple(count: Int, durationText: String): String =
            res.getQuantityString(R.plurals.dialog_fortress_start_block_plural, count, count, durationText)

        override fun allowNetCut(allowedCount: Int, durationText: String): String =
            res.getQuantityString(R.plurals.dialog_fortress_start_allow_net_cut_plural, allowedCount, allowedCount, durationText)

        override fun allowNetCutWithBypass(allowedCount: Int, bypassCount: Int, durationText: String): String =
            res.getQuantityString(R.plurals.dialog_fortress_start_allow_net_cut_bypass_plural, allowedCount, allowedCount, bypassCount, durationText)

        override fun allowNoNet(allowedCount: Int, durationText: String): String =
            res.getQuantityString(R.plurals.dialog_fortress_start_allow_no_net_plural, allowedCount, allowedCount, durationText)

        override fun kioskNote(): String =
            localized.getString(R.string.dialog_fortress_start_kiosk_note)
    }

    fun format(
        context: Context,
        profile: FortressProfile,
        appNameResolver: (String) -> String?
    ): String {
        val localized = context.withAppLocale()
        return format(profile, appNameResolver, AndroidStrings(localized))
    }

    @VisibleForTesting
    internal fun format(
        profile: FortressProfile,
        appNameResolver: (String) -> String?,
        strings: Strings
    ): String {
        val normalized = profile.normalized()
        val durationText = formatDuration(normalized.durationMinutes, strings)

        val baseMessage = when {
            normalized.isEmergency -> {
                strings.emergency(durationText, normalized.allowedPackages.size)
            }
            normalized.appMode == FortressAppMode.BLOCK_LIST -> {
                val blocked = normalized.blockedPackages
                when (blocked.size) {
                    0 -> strings.blockZero(durationText)
                    1 -> {
                        val pkg = blocked.first()
                        val label = appNameResolver(pkg)?.takeIf { it.isNotBlank() } ?: pkg
                        strings.blockOne(label, durationText)
                    }
                    else -> strings.blockMultiple(blocked.size, durationText)
                }
            }
            normalized.isInternetCutEnabled -> {
                val allowedCount = normalized.allowedPackages.size
                val bypassCount = normalized.vpnBypassPackages.size
                if (bypassCount > 0) {
                    strings.allowNetCutWithBypass(allowedCount, bypassCount, durationText)
                } else {
                    strings.allowNetCut(allowedCount, durationText)
                }
            }
            else -> {
                strings.allowNoNet(normalized.allowedPackages.size, durationText)
            }
        }

        return if (normalized.isKioskModeEnabled) {
            "$baseMessage\n${strings.kioskNote()}"
        } else {
            baseMessage
        }
    }

    internal fun formatDuration(totalMinutes: Int, strings: Strings): String {
        val safeMinutes = totalMinutes.coerceAtLeast(1)
        val hours = safeMinutes / 60
        val minutes = safeMinutes % 60
        return when {
            hours == 0 -> strings.durationMinutes(minutes)
            minutes == 0 -> strings.durationHours(hours)
            else -> strings.durationHoursAndMinutes(
                strings.durationHours(hours),
                strings.durationMinutes(minutes)
            )
        }
    }
}
