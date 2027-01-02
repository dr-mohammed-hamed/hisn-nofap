package com.drmohammed.antiporn.assistant.domain

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.analytics.ui.AppGroupsActivity
import com.drmohammed.antiporn.analytics.ui.ScreenTimeAnalyticsActivity
import com.drmohammed.antiporn.fortress.ui.FortressesListActivity
import com.drmohammed.antiporn.hiddenbrowser.ui.HiddenBrowserShieldSettingsActivity
import com.drmohammed.antiporn.notification.router.NotificationActionRouter
import com.drmohammed.antiporn.pageshield.ui.PageShieldSettingsActivity
import com.drmohammed.antiporn.plus.ui.HisnPlusActivity
import com.drmohammed.antiporn.plus.ui.PlusCustomizationActivity
import com.drmohammed.antiporn.provisioning.ui.ProvisioningWizardActivity
import com.drmohammed.antiporn.telemetry.TelemetryCloudUploader
import com.drmohammed.antiporn.ui.accountability.RemoteAppManagerActivity
import com.drmohammed.antiporn.ui.control.curfew.CurfewSettingsActivity
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.gate.ui.SelfControlLockSettingsActivity
import com.drmohammed.antiporn.ui.control.other.OtherSettingsActivity
import com.drmohammed.antiporn.ui.control.web.WebFilterSettingsActivity
import com.drmohammed.antiporn.ui.guide.AppGuideActivity
import com.drmohammed.antiporn.ui.settings.NotificationSettingsActivity
import com.drmohammed.antiporn.waqfa.ui.settings.WaqfaSettingsActivity
import com.drmohammed.antiporn.wordshield.ui.WordShieldSettingsActivity
import org.json.JSONArray

/**
 * Strict whitelist-only registry of UI navigation & diagnostic actions the AI Assistant may suggest.
 *
 * ZERO-AGENCY RULE: Never invokes any DevicePolicyManager (DPM) or Policy mutation API.
 */
enum class SafeAiAction {
    OPEN_DO_WIZARD,
    OPEN_WEB_FILTER,
    OPEN_CURFEW,
    OPEN_FORTRESS,
    OPEN_WAQFA,
    OPEN_WORD_SHIELD,
    OPEN_PAGE_SHIELD,
    OPEN_OTHER_SETTINGS,
    OPEN_APP_GUIDE,
    OPEN_APP_MANAGER,
    OPEN_ACCOUNTABILITY,
    OPEN_BANKING_APPS,
    OPEN_VISION_AI,
    REPORT_BUG,
    OPEN_HISN_PLUS,
    OPEN_PLUS_STUDIO,
    OPEN_LOCK_VAULT,
    OPEN_HIDDEN_BROWSER,
    OPEN_APP_GROUPS,
    OPEN_SCREEN_TIME,
    OPEN_NOTIFICATION_SETTINGS,
    OPEN_OTA_UPDATES,
    OPEN_DIAGNOSTIC_LOGS,
    OPEN_APP_INFO_SETTINGS,
    OPEN_TELEGRAM_COMMUNITY;

    companion object {
        fun fromTagName(name: String): SafeAiAction? {
            return entries.firstOrNull { it.name == name.trim() }
        }
    }
}

data class ParsedAction(
    val action: SafeAiAction,
    val rawTag: String,
    val summary: String? = null
)

sealed class ActionExecutionResult {
    data object Navigated : ActionExecutionResult()
    data object TelegramLinkCopied : ActionExecutionResult()
    data class ReportUploaded(val referenceCode: String) : ActionExecutionResult()
    data class Failed(val reason: String) : ActionExecutionResult()
}

object AiActionRegistry {

    const val MAX_ACTIONS_PER_MESSAGE = 2
    const val TELEGRAM_COMMUNITY_URL = "https://t.me/hisn_org"
    const val MAX_REPORT_SUMMARY_CHARS = 240

    private val ACTION_TAG_REGEX = Regex("\\[\\[ACTION:([^\\]]+)\\]\\]")

    /**
     * Strips all `[[ACTION:...]]` tags from [rawText] and returns at most [MAX_ACTIONS_PER_MESSAGE]
     * unique whitelisted [ParsedAction]s. Unknown or malformed tags are stripped and ignored.
     */
    fun parseTags(rawText: String): Pair<String, List<ParsedAction>> {
        val parsed = mutableListOf<ParsedAction>()
        val seen = mutableSetOf<SafeAiAction>()

        ACTION_TAG_REGEX.findAll(rawText).forEach { match ->
            val rawCandidate = match.groupValues.getOrNull(1)?.trim().orEmpty()
            val candidateName = rawCandidate.substringBefore('|').trim()
            val action = SafeAiAction.fromTagName(candidateName)
            if (action != null && seen.add(action) && parsed.size < MAX_ACTIONS_PER_MESSAGE) {
                val summary = if (action == SafeAiAction.REPORT_BUG && rawCandidate.contains('|')) {
                    extractReportSummary(rawCandidate.substringAfter('|'))
                } else {
                    null
                }
                parsed.add(ParsedAction(action = action, rawTag = match.value, summary = summary))
            }
        }

        val cleanedText = ACTION_TAG_REGEX.replace(rawText, "")
            .replace(Regex("[ \\t]+\\n"), "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()

        return cleanedText to parsed
    }

    internal fun extractReportSummary(rawSuffix: String): String? {
        val cleanedSuffix = rawSuffix.trim()
        val value = if (cleanedSuffix.startsWith("summary=", ignoreCase = true)) {
            cleanedSuffix.substringAfter('=')
        } else {
            cleanedSuffix
        }
        return value
            .replace(Regex("[\\r\\n]+"), " ")
            .replace(Regex("[ \\t]{2,}"), " ")
            .trim()
            .take(MAX_REPORT_SUMMARY_CHARS)
            .takeIf { it.isNotBlank() }
    }

    fun toJsonArray(actions: List<ParsedAction>): String {
        val arr = JSONArray()
        actions.forEach { parsed ->
            val cleanSummary = parsed.summary
                ?.takeIf { parsed.action == SafeAiAction.REPORT_BUG && it.isNotBlank() }
            if (cleanSummary != null) {
                arr.put("${parsed.action.name}|$cleanSummary")
            } else {
                arr.put(parsed.action.name)
            }
        }
        return arr.toString()
    }

    fun fromJsonArray(json: String): List<SafeAiAction> {
        return fromJsonArrayWithDetails(json).map { it.action }
    }

    fun fromJsonArrayWithDetails(json: String): List<ParsedAction> {
        return runCatching {
            val arr = JSONArray(json)
            val result = mutableListOf<ParsedAction>()
            val seen = mutableSetOf<SafeAiAction>()
            for (i in 0 until arr.length()) {
                val entry = arr.optString(i).trim()
                if (entry.isEmpty()) continue
                val name = entry.substringBefore('|').trim()
                val action = SafeAiAction.fromTagName(name)
                if (action != null && result.size < MAX_ACTIONS_PER_MESSAGE && seen.add(action)) {
                    val summary = if (action == SafeAiAction.REPORT_BUG && entry.contains('|')) {
                        extractReportSummary(entry.substringAfter('|'))
                    } else {
                        null
                    }
                    result.add(
                        ParsedAction(
                            action = action,
                            rawTag = "[[ACTION:$name]]",
                            summary = summary
                        )
                    )
                }
            }
            result
        }.getOrDefault(emptyList())
    }

    suspend fun executeAction(
        context: Context,
        action: SafeAiAction,
        userNote: String? = null
    ): ActionExecutionResult {
        if (action == SafeAiAction.REPORT_BUG) {
            val result = TelemetryCloudUploader.uploadCurrentReport(
                context = context,
                trigger = TelemetryCloudUploader.UploadTrigger.MANUAL,
                userNote = userNote
            )
            return result.fold(
                onSuccess = { ActionExecutionResult.ReportUploaded(it.referenceCode) },
                onFailure = { ActionExecutionResult.Failed(it.message ?: "Upload failed") }
            )
        }

        if (action == SafeAiAction.OPEN_TELEGRAM_COMMUNITY) {
            return runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(TELEGRAM_COMMUNITY_URL)).apply {
                    if (context !is Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                context.startActivity(intent)
                ActionExecutionResult.Navigated
            }.getOrElse { err ->
                if (err is ActivityNotFoundException) {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clipboard?.setPrimaryClip(ClipData.newPlainText("Hisn Telegram", TELEGRAM_COMMUNITY_URL))
                    ActionExecutionResult.TelegramLinkCopied
                } else {
                    ActionExecutionResult.Failed(err.message ?: "Navigation failed")
                }
            }
        }

        return runCatching {
            val intent = buildNavigationIntent(context, action)
            context.startActivity(intent)
            ActionExecutionResult.Navigated
        }.getOrElse { err ->
            ActionExecutionResult.Failed(err.message ?: "Navigation failed")
        }
    }

    private fun canOpenSelfControlSection(context: Context, section: SelfControlSection): Boolean {
        val pageTarget = com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds.pageTargetForSection(section)
        val policy = runCatching {
            com.drmohammed.antiporn.data.repository.PolicyRepository
                .getInstance(context.applicationContext ?: context)
                .getCurrentPolicy()
        }.onFailure {
            timber.log.Timber.tag("AiActionRegistry").w(it, "Failed loading current policy for section %s", section.name)
        }.getOrNull()
        val isLocked = org.koin.core.context.GlobalContext.getOrNull()
            ?.getOrNull<com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore>()
            ?.let { store ->
                store.clearExpiredTimeLockIfElapsed()
                if (pageTarget != null && store.isV3Authoritative()) {
                    store.isTargetEffectivelyLocked(pageTarget, policy)
                } else {
                    store.hasAnyActiveLock() ||
                        (pageTarget != null && store.getEffectiveGuardianMode(pageTarget, policy) != null)
                }
            } ?: true
        return SelfControlAccessGateRegistry.isSectionPermitted(context, section) &&
            !isLocked
    }

    private fun selfControlTabIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java).apply {
            putExtra(NotificationActionRouter.EXTRA_NAVIGATE_TAB, NotificationActionRouter.TAB_SELF_CONTROL)
        }

    private fun settingsTabIntent(context: Context): Intent =
        Intent(context, MainActivity::class.java).apply {
            putExtra(NotificationActionRouter.EXTRA_NAVIGATE_TAB, NotificationActionRouter.TAB_SETTINGS)
        }

    private fun buildNavigationIntent(context: Context, action: SafeAiAction): Intent {
        val intent = when (action) {
            SafeAiAction.OPEN_DO_WIZARD -> Intent(context, ProvisioningWizardActivity::class.java)
            SafeAiAction.OPEN_WEB_FILTER ->
                if (canOpenSelfControlSection(context, SelfControlSection.WEB_FILTER)) {
                    Intent(context, WebFilterSettingsActivity::class.java)
                } else {
                    selfControlTabIntent(context)
                }
            SafeAiAction.OPEN_CURFEW ->
                if (canOpenSelfControlSection(context, SelfControlSection.CURFEW)) {
                    Intent(context, CurfewSettingsActivity::class.java)
                } else {
                    selfControlTabIntent(context)
                }
            SafeAiAction.OPEN_FORTRESS ->
                if (canOpenSelfControlSection(context, SelfControlSection.FORTRESSES)) {
                    Intent(context, FortressesListActivity::class.java)
                } else {
                    selfControlTabIntent(context)
                }
            SafeAiAction.OPEN_WAQFA ->
                if (canOpenSelfControlSection(context, SelfControlSection.WAQFA)) {
                    Intent(context, WaqfaSettingsActivity::class.java)
                } else {
                    selfControlTabIntent(context)
                }
            SafeAiAction.OPEN_WORD_SHIELD ->
                if (canOpenSelfControlSection(context, SelfControlSection.WORD_SHIELD)) {
                    Intent(context, WordShieldSettingsActivity::class.java)
                } else {
                    selfControlTabIntent(context)
                }
            SafeAiAction.OPEN_PAGE_SHIELD ->
                if (canOpenSelfControlSection(context, SelfControlSection.PAGE_SHIELD)) {
                    Intent(context, PageShieldSettingsActivity::class.java)
                } else {
                    selfControlTabIntent(context)
                }
            SafeAiAction.OPEN_OTHER_SETTINGS ->
                if (canOpenSelfControlSection(context, SelfControlSection.OTHER_SETTINGS)) {
                    Intent(context, OtherSettingsActivity::class.java)
                } else {
                    selfControlTabIntent(context)
                }
            SafeAiAction.OPEN_APP_GUIDE -> Intent(context, AppGuideActivity::class.java)
            SafeAiAction.OPEN_APP_MANAGER -> {
                if (canOpenSelfControlSection(context, SelfControlSection.APP_MANAGER)) {
                    Intent(context, RemoteAppManagerActivity::class.java).apply {
                        putExtra(RemoteAppManagerActivity.EXTRA_IS_REMOTE, false)
                    }
                } else {
                    selfControlTabIntent(context)
                }
            }
            SafeAiAction.OPEN_ACCOUNTABILITY -> Intent(context, MainActivity::class.java).apply {
                putExtra(NotificationActionRouter.EXTRA_NAVIGATE_TAB, NotificationActionRouter.TAB_ACCOUNTABILITY)
            }
            SafeAiAction.OPEN_BANKING_APPS,
            SafeAiAction.OPEN_VISION_AI,
            SafeAiAction.OPEN_OTA_UPDATES,
            SafeAiAction.OPEN_DIAGNOSTIC_LOGS -> settingsTabIntent(context)
            SafeAiAction.OPEN_HISN_PLUS -> Intent(context, HisnPlusActivity::class.java)
            SafeAiAction.OPEN_PLUS_STUDIO -> Intent(context, PlusCustomizationActivity::class.java)
            SafeAiAction.OPEN_LOCK_VAULT ->
                if (canOpenSelfControlSection(context, SelfControlSection.LOCK_SETTINGS)) {
                    Intent(context, SelfControlLockSettingsActivity::class.java)
                } else {
                    selfControlTabIntent(context)
                }
            SafeAiAction.OPEN_HIDDEN_BROWSER ->
                if (canOpenSelfControlSection(context, SelfControlSection.HIDDEN_BROWSER_SHIELD)) {
                    Intent(context, HiddenBrowserShieldSettingsActivity::class.java)
                } else {
                    selfControlTabIntent(context)
                }
            SafeAiAction.OPEN_APP_GROUPS ->
                if (canOpenSelfControlSection(context, SelfControlSection.APP_GROUPS)) {
                    Intent(context, AppGroupsActivity::class.java)
                } else {
                    selfControlTabIntent(context)
                }
            SafeAiAction.OPEN_SCREEN_TIME ->
                if (canOpenSelfControlSection(context, SelfControlSection.APP_GROUPS)) {
                    Intent(context, ScreenTimeAnalyticsActivity::class.java)
                } else {
                    selfControlTabIntent(context)
                }
            SafeAiAction.OPEN_NOTIFICATION_SETTINGS -> Intent(context, NotificationSettingsActivity::class.java)
            SafeAiAction.OPEN_APP_INFO_SETTINGS -> Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}")
            )
            SafeAiAction.OPEN_TELEGRAM_COMMUNITY -> Intent(
                Intent.ACTION_VIEW,
                Uri.parse(TELEGRAM_COMMUNITY_URL)
            )
            SafeAiAction.REPORT_BUG -> Intent(context, MainActivity::class.java)
        }

        if (context !is Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return intent
    }
}
