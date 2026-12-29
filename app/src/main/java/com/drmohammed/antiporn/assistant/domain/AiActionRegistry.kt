package com.drmohammed.antiporn.assistant.domain

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.ui.control.curfew.CurfewSettingsActivity
import com.drmohammed.antiporn.fortress.ui.FortressesListActivity
import com.drmohammed.antiporn.notification.router.NotificationActionRouter
import com.drmohammed.antiporn.pageshield.ui.PageShieldSettingsActivity
import com.drmohammed.antiporn.provisioning.ui.ProvisioningWizardActivity
import com.drmohammed.antiporn.telemetry.TelemetryCloudUploader
import com.drmohammed.antiporn.ui.accountability.RemoteAppManagerActivity
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.other.OtherSettingsActivity
import com.drmohammed.antiporn.ui.control.web.WebFilterSettingsActivity
import com.drmohammed.antiporn.ui.guide.AppGuideActivity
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
    REPORT_BUG;

    companion object {
        fun fromTagName(name: String): SafeAiAction? {
            return entries.firstOrNull { it.name == name.trim() }
        }
    }
}

data class ParsedAction(
    val action: SafeAiAction,
    val rawTag: String
)

sealed class ActionExecutionResult {
    data object Navigated : ActionExecutionResult()
    data class ReportUploaded(val referenceCode: String) : ActionExecutionResult()
    data class Failed(val reason: String) : ActionExecutionResult()
}

object AiActionRegistry {

    const val MAX_ACTIONS_PER_MESSAGE = 2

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
                parsed.add(ParsedAction(action = action, rawTag = match.value))
            }
        }

        val cleanedText = ACTION_TAG_REGEX.replace(rawText, "")
            .replace(Regex("[ \\t]+\\n"), "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()

        return cleanedText to parsed
    }

    fun toJsonArray(actions: List<ParsedAction>): String {
        val arr = JSONArray()
        actions.forEach { arr.put(it.action.name) }
        return arr.toString()
    }

    fun fromJsonArray(json: String): List<SafeAiAction> {
        return runCatching {
            val arr = JSONArray(json)
            val result = mutableListOf<SafeAiAction>()
            for (i in 0 until arr.length()) {
                val action = SafeAiAction.fromTagName(arr.optString(i))
                if (action != null && result.size < MAX_ACTIONS_PER_MESSAGE && !result.contains(action)) {
                    result.add(action)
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
            SafeAiAction.OPEN_VISION_AI -> Intent(context, MainActivity::class.java).apply {
                putExtra(NotificationActionRouter.EXTRA_NAVIGATE_TAB, NotificationActionRouter.TAB_SETTINGS)
            }
            SafeAiAction.REPORT_BUG -> Intent(context, MainActivity::class.java)
        }

        if (context !is Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return intent
    }
}
