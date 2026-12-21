package com.drmohammed.antiporn.ui.control.gate

import android.app.Activity
import android.content.Context
import com.drmohammed.antiporn.R
import timber.log.Timber

private const val TAG = "SelfControlGate"

/**
 * Enumeration of distinct sections in the Self-Control panel that can be granularly controlled.
 */
enum class SelfControlSection {
    GENERAL,
    CURFEW,
    WEB_FILTER,
    APP_MANAGER,
    APP_GROUPS,
    WAQFA,
    PAGE_SHIELD,
    WORD_SHIELD,
    HIDDEN_BROWSER_SHIELD,
    NEW_APPS,
    FORTRESSES,
    FORTRESS_UNLOCK,
    OTHER_SETTINGS,
    LOCK_SETTINGS
}

enum class LocalAccessResult {
    ALLOWED,
    DENIED_BY_GUARDIAN,
    DENIED_BY_SELF_CONTROL_LOCK
}

/**
 * Pluggable barrier/gate interface controlling access to the Self-Control panel.
 *
 * Current implementation uses [OpenAccessGate] (direct immediate access),
 * but can be seamlessly substituted by future gates (e.g. QrCodeScanAccessGate,
 * DelayTimerAccessGate, PinAccessGate) without any refactoring of the activity or policies.
 */
interface SelfControlAccessGate {
    val gateId: String
    val displayNameResId: Int

    /**
     * Synchronously checks whether access is currently granted.
     */
    fun canAccess(context: Context): Boolean

    /**
     * Initiates the gate challenge/verification flow (e.g. prompting user or launching scanner).
     * Invokes [onGranted] when the challenge is successfully completed.
     */
    fun requestAccess(activity: Activity, onGranted: () -> Unit)
}

/**
 * Default gate granting direct, immediate access to the Self-Control panel without barriers.
 */
object OpenAccessGate : SelfControlAccessGate {
    override val gateId: String = "open"
    override val displayNameResId: Int = R.string.gate_open_title

    override fun canAccess(context: Context): Boolean {
        return SelfControlAccessGateRegistry.isSelfControlPermitted(context)
    }

    override fun requestAccess(activity: Activity, onGranted: () -> Unit) {
        if (canAccess(activity)) {
            onGranted.invoke()
        } else {
            val policy = try {
                com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(activity.applicationContext).getCurrentPolicy()
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "[SelfControlDiag] Failed to retrieve local policy in requestAccess")
                null
            }
            val msgRes = if (policy?.isSupervised == true && !policy.isSelfControlAllowed) {
                R.string.gate_access_denied_by_guardian
            } else {
                R.string.gate_access_denied
            }
            android.widget.Toast.makeText(activity, msgRes, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}

/**
 * Central registry managing the active [SelfControlAccessGate].
 */
object SelfControlAccessGateRegistry {
    @Volatile
    private var activeGate: SelfControlAccessGate = OpenAccessGate

    /**
     * Architectural toggle: indicates whether the self-control panel is accessible
     * even when the device is actively supervised by an external guardian.
     * Defaults to true as requested, but can be switched to false when strict isolation is desired.
     */
    @Volatile
    var isSelfControlAllowedWhenSupervised: Boolean = true

    /**
     * Synchronously checks whether self-control is permitted by policy and supervision rules,
     * independent of the active pluggable gate challenge.
     */
    fun isSelfControlPermitted(context: Context): Boolean {
        val policy = try {
            com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(context.applicationContext).getCurrentPolicy()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "[SelfControlDiag] Failed retrieving local policy in isSelfControlPermitted")
            null
        }

        val isSupervised = policy?.isSupervised == true || !policy?.guardianUid.isNullOrBlank()
        val isAllowed = policy?.isSelfControlAllowed ?: true
        val permitted = if (isSupervised) isAllowed else true

        Timber.tag(TAG).i(
            "[SelfControlDiag] isSelfControlPermitted evaluated: isSupervised=$isSupervised (policySupervised=${policy?.isSupervised}, hasGuardianUid=${!policy?.guardianUid.isNullOrBlank()}), isSelfControlAllowed=$isAllowed => PERMITTED=$permitted"
        )
        return permitted
    }

    /**
     * Synchronously checks whether a specific sub-section of self-control is permitted by policy.
     */
    fun isSectionPermitted(context: Context, section: SelfControlSection): Boolean {
        val policy = try {
            com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(context.applicationContext).getCurrentPolicy()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "[SelfControlDiag] Failed retrieving local policy in isSectionPermitted")
            null
        }
        val permitted = isSectionPermitted(policy, section)
        Timber.tag(TAG).i("[SelfControlDiag] isSectionPermitted evaluated for $section => PERMITTED=$permitted")
        return permitted
    }

    fun isSectionPermitted(policy: com.drmohammed.antiporn.core.model.DevicePolicyBundle?, section: SelfControlSection): Boolean {
        val isSupervised = policy?.isSupervised == true || !policy?.guardianUid.isNullOrBlank()
        if (!isSupervised) return true
        if (policy?.isSelfControlAllowed != true) return false

        return when (section) {
            SelfControlSection.GENERAL -> true
            SelfControlSection.CURFEW -> policy.selfControlCurfewAllowed
            SelfControlSection.WEB_FILTER -> policy.selfControlWebAllowed
            SelfControlSection.APP_MANAGER -> policy.selfControlAppsAllowed
            SelfControlSection.APP_GROUPS -> policy.selfControlAppsAllowed
            SelfControlSection.WAQFA -> policy.selfControlWaqfaAllowed
            SelfControlSection.PAGE_SHIELD -> policy.selfControlPageShieldAllowed
            SelfControlSection.WORD_SHIELD -> policy.selfControlWordShieldAllowed
            SelfControlSection.HIDDEN_BROWSER_SHIELD -> policy.selfControlHiddenBrowserAllowed
            SelfControlSection.NEW_APPS -> policy.selfControlNewAppsAllowed
            SelfControlSection.FORTRESSES -> policy.selfControlFortressesAllowed
            SelfControlSection.FORTRESS_UNLOCK -> policy.selfControlFortressUnlockAllowed
            SelfControlSection.OTHER_SETTINGS -> policy.selfControlOtherSettingsAllowed
            SelfControlSection.LOCK_SETTINGS -> policy.selfControlLockSettingsAllowed
        }
    }

    fun getActiveGate(): SelfControlAccessGate {
        val delegate = activeGate
        return object : SelfControlAccessGate {
            override val gateId: String get() = delegate.gateId
            override val displayNameResId: Int get() = delegate.displayNameResId

            override fun canAccess(context: Context): Boolean {
                val permitted = isSelfControlPermitted(context)
                val delegateAllowed = if (permitted) delegate.canAccess(context) else false
                Timber.tag(TAG).i(
                    "[SelfControlDiag] Gate (${delegate.gateId}) canAccess: permitted=$permitted, delegateAllowed=$delegateAllowed"
                )
                return permitted && delegateAllowed
            }

            override fun requestAccess(activity: Activity, onGranted: () -> Unit) {
                val permitted = isSelfControlPermitted(activity)
                Timber.tag(TAG).i("[SelfControlDiag] Gate (${delegate.gateId}) requestAccess: permitted=$permitted")
                if (!permitted) {
                    val policy = try {
                        com.drmohammed.antiporn.data.repository.PolicyRepository.getInstance(activity.applicationContext).getCurrentPolicy()
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "[SelfControlDiag] Failed to retrieve local policy in requestAccess")
                        null
                    }
                    val msgRes = if (policy?.isSupervised == true && !policy.isSelfControlAllowed) {
                        R.string.gate_access_denied_by_guardian
                    } else {
                        R.string.gate_access_denied
                    }
                    android.widget.Toast.makeText(activity, msgRes, android.widget.Toast.LENGTH_SHORT).show()
                    return
                }
                delegate.requestAccess(activity, onGranted)
            }
        }
    }

    fun setActiveGate(gate: SelfControlAccessGate) {
        activeGate = gate
    }

    fun checkLocalSectionAccess(context: Context, section: SelfControlSection): LocalAccessResult {
        if (!isSectionPermitted(context, section)) {
            return LocalAccessResult.DENIED_BY_GUARDIAN
        }
        val gate = activeGate
        val gateAllowed = if (gate is com.drmohammed.antiporn.ui.control.gate.engine.CompositeSelfControlAccessGate) {
            gate.canAccessSection(context, section)
        } else {
            gate.canAccess(context)
        }
        return if (gateAllowed) {
            LocalAccessResult.ALLOWED
        } else {
            LocalAccessResult.DENIED_BY_SELF_CONTROL_LOCK
        }
    }

    fun showLocalAccessDeniedToast(context: Context, result: LocalAccessResult) {
        val msgRes = when (result) {
            LocalAccessResult.ALLOWED -> return
            LocalAccessResult.DENIED_BY_GUARDIAN -> R.string.self_control_section_locked_by_guardian
            LocalAccessResult.DENIED_BY_SELF_CONTROL_LOCK -> R.string.gate_access_denied
        }
        android.widget.Toast.makeText(context, msgRes, android.widget.Toast.LENGTH_SHORT).show()
    }
}
