package com.drmohammed.antiporn.notification.router

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.accessibility.control.SilentActivationEligibility
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationGate
import com.drmohammed.antiporn.accessibility.ui.AccessibilityActivationOutcome
import com.drmohammed.antiporn.accessibility.ui.AccessibilityOnboardingBottomSheet
import com.drmohammed.antiporn.banking.BankingShortcutHelper
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.curfew.CurfewEnforcer
import com.drmohammed.antiporn.fortress.engine.EffectiveRestrictionResolver
import com.drmohammed.antiporn.notification.broadcast.BroadcastUrlValidator
import com.drmohammed.antiporn.notification.manager.AppNotificationManager
import com.drmohammed.antiporn.notification.model.InAppNotification
import com.drmohammed.antiporn.notification.model.NotificationActionType
import com.drmohammed.antiporn.ui.accountability.GuardianControlActivity
import com.drmohammed.antiporn.ui.accountability.RemoteAppManagerActivity
import com.drmohammed.antiporn.ui.control.gate.SelfControlAccessGateRegistry
import com.drmohammed.antiporn.ui.control.gate.SelfControlSection
import com.drmohammed.antiporn.ui.control.web.LocalDnsFallbackConsentActivity
import com.drmohammed.antiporn.ui.notification.AnnouncementBottomSheetDialogFragment
import com.drmohammed.antiporn.ui.notification.NotificationCenterActivity
import com.drmohammed.antiporn.plus.ui.HisnPlusActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Smart Action Router responsible for executing appropriate deep-linking
 * and screen navigation when in-app notifications are tapped.
 */
object NotificationActionRouter {

    internal data class ApprovalsHubRouteTarget(
        val wardId: String? = null,
        val targetPackage: String? = null,
        val targetLockId: String? = null
    )

    internal fun parseApprovalsHubPayload(payload: String?): ApprovalsHubRouteTarget {
        if (payload.isNullOrBlank()) return ApprovalsHubRouteTarget()
        return when {
            payload.startsWith(LOCK_PAYLOAD_PREFIX) -> {
                val parts = payload.split("|", limit = 3)
                ApprovalsHubRouteTarget(
                    wardId = parts.getOrNull(1)?.takeIf { it.isNotBlank() },
                    targetLockId = parts.getOrNull(2)?.takeIf { it.isNotBlank() }
                )
            }
            payload.contains("|") -> {
                val parts = payload.split("|", limit = 2)
                ApprovalsHubRouteTarget(
                    wardId = parts.getOrNull(0)?.takeIf { it.isNotBlank() },
                    targetPackage = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
                )
            }
            else -> ApprovalsHubRouteTarget(wardId = payload)
        }
    }

    private const val LOCK_PAYLOAD_PREFIX = "lock|"
    private const val TAG = "AntiPorn_NotifRouter"
    private val routerIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val openA11yActionInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var resolveA11yActionOverride: ((Context) -> AccessibilityActivationOutcome)? = null

    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var openA11yDispatcherOverride: kotlinx.coroutines.CoroutineDispatcher? = null

    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var openA11yMainDispatcherOverride: kotlinx.coroutines.CoroutineDispatcher? = null

    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var openA11ySettingsFallbackOverride: ((Context) -> Unit)? = null
    const val EXTRA_NAVIGATE_TAB = "extra_navigate_tab"
    const val TAB_HOME = 0
    const val TAB_ASSISTANT = 1
    const val TAB_SELF_CONTROL = 2
    const val TAB_ACCOUNTABILITY = 3
    const val TAB_SETTINGS = 4

    /**
     * Executes the navigation action associated with an in-app notification.
     */
    fun route(context: Context, notification: InAppNotification) {
        route(context, notification.actionType, notification.actionPayload)
    }

    /**
     * Dispatches navigation based on action type key and optional payload.
     */
    fun route(context: Context, actionTypeKey: String, payload: String?) {
        route(context, NotificationActionType.fromKey(actionTypeKey), payload)
    }

    /**
     * Dispatches navigation based on action type and optional payload.
     */
    fun route(context: Context, actionType: NotificationActionType, payload: String?) {
        Timber.tag(TAG).i("Routing notification action: ${actionType.key} with payload: $payload")
        when (actionType) {
            NotificationActionType.OPEN_SELF_APPROVALS,
            NotificationActionType.OPEN_CURFEW -> {
                val intent = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra(EXTRA_NAVIGATE_TAB, TAB_SELF_CONTROL)
                }
                context.startActivity(intent)
            }

            NotificationActionType.OPEN_APP_MANAGER -> {
                val pageTarget = com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds.pageTargetForSection(SelfControlSection.APP_MANAGER)
                val policy = runCatching {
                    com.drmohammed.antiporn.data.repository.PolicyRepository
                        .getInstance(context.applicationContext ?: context)
                        .getCurrentPolicy()
                }.onFailure {
                    timber.log.Timber.tag(TAG).w(it, "Failed loading current policy for OPEN_APP_MANAGER")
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
                val canOpenDirect = SelfControlAccessGateRegistry.isSectionPermitted(context, SelfControlSection.APP_MANAGER) &&
                    !isLocked
                val intent = if (canOpenDirect) {
                    Intent(context, RemoteAppManagerActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra(RemoteAppManagerActivity.EXTRA_IS_REMOTE, false)
                    }
                } else {
                    Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra(EXTRA_NAVIGATE_TAB, TAB_SELF_CONTROL)
                    }
                }
                context.startActivity(intent)
            }

            NotificationActionType.OPEN_APPROVALS_HUB -> {
                val target = parseApprovalsHubPayload(payload)
                val intent = Intent(context, com.drmohammed.antiporn.ui.accountability.GuardianApprovalsHubActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    target.wardId?.let {
                        putExtra(com.drmohammed.antiporn.ui.accountability.GuardianApprovalsHubActivity.EXTRA_WARD_ID, it)
                    }
                    target.targetPackage?.let {
                        putExtra(com.drmohammed.antiporn.ui.accountability.GuardianApprovalsHubActivity.EXTRA_TARGET_PACKAGE, it)
                    }
                    target.targetLockId?.let {
                        putExtra(com.drmohammed.antiporn.ui.accountability.GuardianApprovalsHubActivity.EXTRA_TARGET_LOCK_ID, it)
                    }
                }
                context.startActivity(intent)
            }

            NotificationActionType.OPEN_GUARDIAN_PANEL -> {
                if (payload != null && payload.contains("|")) {
                    route(context, NotificationActionType.OPEN_APPROVALS_HUB, payload)
                    return
                }
                val intent = Intent(context, GuardianControlActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    if (!payload.isNullOrBlank()) {
                        putExtra(GuardianControlActivity.EXTRA_WARD_ID, payload)
                        try {
                            val partner = com.drmohammed.antiporn.data.local.db.HisnRoomDatabase
                                .getInstance(context).partnerDao().getPartnerByIdAndRoleBlocking(
                                    payload,
                                    com.drmohammed.antiporn.data.local.db.entity.PartnerEntity.ROLE_WARD
                                )
                            if (partner != null && partner.displayName.isNotBlank()) {
                                putExtra(GuardianControlActivity.EXTRA_WARD_NAME, partner.displayName)
                            }
                        } catch (e: Exception) {
                            Timber.tag(TAG).w(e, "Failed pre-fetching ward name for notification route")
                        }
                    }
                }
                context.startActivity(intent)
            }

            NotificationActionType.OPEN_OTA -> {
                val intent = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra(EXTRA_NAVIGATE_TAB, TAB_SETTINGS)
                }
                context.startActivity(intent)
            }

            NotificationActionType.LAUNCH_APP -> {
                val packageName = payload
                if (!packageName.isNullOrBlank()) {
                    val isTempFrozen = AppFreezeLeaseManager.isTemporarilyFrozen(context, packageName)
                    val isBlockActive = CurfewEnforcer.isEffectiveBlockActive(context)
                    val isTargeted = isBlockActive &&
                        CurfewAppResolver.isPackageTargetedForSuspension(context, packageName)

                    if (isTempFrozen || isTargeted) {
                        Toast.makeText(
                            context,
                            R.string.notif_apps_suspended_title,
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
                        if (launchIntent != null) {
                            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            context.startActivity(launchIntent)
                        } else {
                            Toast.makeText(
                                context,
                                R.string.toast_open_app_failed,
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }

            NotificationActionType.APPROVE_LOCAL_DNS_FALLBACK -> {
                val intent = Intent(context, LocalDnsFallbackConsentActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    if (!payload.isNullOrBlank()) {
                        putExtra(LocalDnsFallbackConsentActivity.EXTRA_NET_ID, payload)
                    }
                }
                context.startActivity(intent)
            }

            NotificationActionType.OPEN_HISN_PLUS -> {
                val intent = Intent(context, HisnPlusActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                context.startActivity(intent)
            }

            NotificationActionType.OPEN_URL -> {
                val safeUrl = BroadcastUrlValidator.sanitizeHttpsUrl(payload)
                if (safeUrl == null) {
                    Timber.tag(TAG).w("Rejected unsafe or invalid broadcast URL")
                    return
                }
                val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)).apply {
                    if (context !is Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                runCatching {
                    context.startActivity(viewIntent)
                }.onFailure { error ->
                    Timber.tag(TAG).w(error, "No browser handler for URL; copying to clipboard")
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clipboard?.setPrimaryClip(ClipData.newPlainText("url", safeUrl))
                    Toast.makeText(
                        context,
                        R.string.announcement_link_copied_fallback,
                        Toast.LENGTH_LONG
                    ).show()
                }
            }

            NotificationActionType.OPEN_ANNOUNCEMENT -> {
                if (context is FragmentActivity) {
                    AnnouncementBottomSheetDialogFragment.show(context.supportFragmentManager, payload)
                } else {
                    val intent = Intent(context, NotificationCenterActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra(AppNotificationManager.EXTRA_ACTION_TYPE, NotificationActionType.OPEN_ANNOUNCEMENT.key)
                        putExtra(AppNotificationManager.EXTRA_ACTION_PAYLOAD, payload)
                    }
                    context.startActivity(intent)
                }
            }

            NotificationActionType.OPEN_ACCESSIBILITY_SETTINGS -> {
                if (!openA11yActionInFlight.compareAndSet(false, true)) return
                val appCtx = context.applicationContext ?: context
                val ioDisp = openA11yDispatcherOverride ?: Dispatchers.IO
                val mainDisp = openA11yMainDispatcherOverride ?: Dispatchers.Main
                routerIoScope.launch(ioDisp) {
                    try {
                        val outcome = resolveA11yActionOverride?.invoke(appCtx)
                            ?: resolveAccessibilityNotificationAction(appCtx)
                        if (outcome != AccessibilityActivationOutcome.REQUIRES_MANUAL_ACTIVATION) {
                            if (outcome == AccessibilityActivationOutcome.ENABLED_SILENTLY) {
                                withContext(mainDisp) {
                                    Toast.makeText(
                                        appCtx.withAppLocale(),
                                        R.string.a11y_onboarding_enabled_success_toast,
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                            return@launch
                        }
                        val isEligible = runCatching {
                            SilentActivationEligibility.isEligible(appCtx)
                        }.onFailure { error ->
                            Timber.tag(TAG).w(error, "Failed checking silent activation eligibility from notification action")
                        }.getOrDefault(false)
                        val launchToken = if (isEligible) {
                            runCatching { BankingShortcutHelper.getOrCreateLaunchToken(appCtx) }
                                .onFailure { error ->
                                    Timber.tag(TAG).w(error, "Failed generating launch token from notification action")
                                }
                                .getOrNull()
                        } else {
                            null
                        }
                        withContext(mainDisp) {
                            if (shouldLaunchOnboarding(isEligible, launchToken)) {
                                val onboardingIntent = Intent(appCtx, MainActivity::class.java).apply {
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                                    putExtra(
                                        MainActivity.EXTRA_OPEN_A11Y_ONBOARDING_REASON,
                                        AccessibilityOnboardingBottomSheet.REASON_GENERAL
                                    )
                                    putExtra(
                                        BankingShortcutHelper.EXTRA_LAUNCH_TOKEN,
                                        launchToken
                                    )
                                }
                                runCatching {
                                    appCtx.startActivity(onboardingIntent)
                                }.onFailure { error ->
                                    Timber.tag(TAG).w(error, "Failed opening MainActivity A11y onboarding from notification")
                                    openA11ySettingsFallbackOverride?.invoke(appCtx) ?: openSystemSettings(
                                        context = appCtx,
                                        action = Settings.ACTION_ACCESSIBILITY_SETTINGS,
                                        failureLog = "Failed opening Accessibility Settings from notification"
                                    )
                                }
                            } else {
                                openA11ySettingsFallbackOverride?.invoke(appCtx) ?: openSystemSettings(
                                    context = appCtx,
                                    action = Settings.ACTION_ACCESSIBILITY_SETTINGS,
                                    failureLog = "Failed opening Accessibility Settings from notification"
                                )
                            }
                        }
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Failed handling OPEN_ACCESSIBILITY_SETTINGS notification action")
                        withContext(mainDisp) {
                            openA11ySettingsFallbackOverride?.invoke(appCtx) ?: openSystemSettings(
                                context = appCtx,
                                action = Settings.ACTION_ACCESSIBILITY_SETTINGS,
                                failureLog = "Failed opening Accessibility Settings from notification"
                            )
                        }
                    } finally {
                        openA11yActionInFlight.set(false)
                    }
                }
            }

            NotificationActionType.OPEN_USAGE_ACCESS_SETTINGS -> {
                openSystemSettings(
                    context = context,
                    action = Settings.ACTION_USAGE_ACCESS_SETTINGS,
                    failureLog = "Failed opening Usage Access Settings from notification"
                )
            }

            NotificationActionType.NONE -> {
                // Informational notification, no navigation required
            }
        }
    }

    internal fun shouldLaunchOnboarding(isEligible: Boolean, launchToken: String?): Boolean =
        isEligible && !launchToken.isNullOrBlank()

    internal fun resolveAccessibilityNotificationAction(appCtx: Context): AccessibilityActivationOutcome =
        AccessibilityActivationGate.ensureActivatedOrRequireManual(
            context = appCtx,
            allowDirectEnableWhenPolicyNotRequired = false,
            source = "notification_action"
        )

    private fun openSystemSettings(context: Context, action: String, failureLog: String) {
        val intent = Intent(action).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure { error ->
            Timber.tag(TAG).w(error, failureLog)
            val fallbackIntent = Intent(Settings.ACTION_SETTINGS).apply {
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            runCatching { context.startActivity(fallbackIntent) }
        }
    }
}
