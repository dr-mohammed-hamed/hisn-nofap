package com.drmohammed.antiporn.ui.accountability

import android.content.Intent
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.fortress.ui.FortressesListActivity
import com.drmohammed.antiporn.pageshield.ui.PageShieldSettingsActivity
import com.drmohammed.antiporn.ui.control.curfew.CurfewSettingsActivity
import com.drmohammed.antiporn.ui.control.gate.model.GuardianTargetLockMode
import com.drmohammed.antiporn.ui.control.gate.model.LockBadgeState
import com.drmohammed.antiporn.ui.control.gate.model.LockTargetIds
import com.drmohammed.antiporn.ui.control.gate.ui.HisnLockPillView
import com.drmohammed.antiporn.ui.control.other.OtherSettingsActivity
import com.drmohammed.antiporn.ui.control.web.WebFilterSettingsActivity
import com.drmohammed.antiporn.waqfa.ui.settings.WaqfaSettingsActivity
import com.drmohammed.antiporn.wordshield.ui.WordShieldSettingsActivity

/**
 * View binder responsible for binding the Guardian Control Hub's 4-group policy tiles,
 * live status summaries, read-only lock pills (hidden when unlocked), and Remote AI Shield trigger.
 */
internal class GuardianPolicyTilesViewBinder(
    private val activity: AppCompatActivity,
    private val stateProvider: () -> GuardianControlUiState,
    private val onLaunchSubScreen: (() -> Intent) -> Unit,
    private val onOpenAiShieldSheet: (GuardianControlUiState) -> Unit
) {

    fun setupListeners() {
        activity.findViewById<View>(R.id.tileFortresses)?.setOnClickListener {
            onLaunchSubScreen {
                val state = stateProvider()
                Intent(activity, FortressesListActivity::class.java).apply {
                    putExtra(FortressesListActivity.EXTRA_IS_REMOTE, true)
                    putExtra(FortressesListActivity.EXTRA_WARD_ID, state.wardId)
                    RemotePolicyHandoffCache.writeToIntent(this, state.currentPolicy, FortressesListActivity.EXTRA_POLICY_JSON)
                    putExtra(FortressesListActivity.EXTRA_WARD_ACTIVE_FORTRESS_ID, state.wardActiveFortressId)
                    putExtra(FortressesListActivity.EXTRA_WARD_ACTIVE_FORTRESS_ENDS_AT_WALL, state.wardActiveFortressEndsAtWall)
                }
            }
        }

        activity.findViewById<View>(R.id.tileCurfew)?.setOnClickListener {
            onLaunchSubScreen {
                val state = stateProvider()
                Intent(activity, CurfewSettingsActivity::class.java).apply {
                    putExtra(CurfewSettingsActivity.EXTRA_IS_REMOTE, true)
                    putExtra(CurfewSettingsActivity.EXTRA_WARD_ID, state.wardId)
                    RemotePolicyHandoffCache.writeToIntent(this, state.currentPolicy, CurfewSettingsActivity.EXTRA_POLICY_JSON)
                }
            }
        }

        activity.findViewById<View>(R.id.tileWebFilter)?.setOnClickListener {
            onLaunchSubScreen {
                val state = stateProvider()
                Intent(activity, WebFilterSettingsActivity::class.java).apply {
                    putExtra(WebFilterSettingsActivity.EXTRA_IS_REMOTE, true)
                    putExtra(WebFilterSettingsActivity.EXTRA_WARD_ID, state.wardId)
                    RemotePolicyHandoffCache.writeToIntent(this, state.currentPolicy, WebFilterSettingsActivity.EXTRA_POLICY_JSON)
                }
            }
        }

        activity.findViewById<View>(R.id.tileAppManager)?.setOnClickListener {
            onLaunchSubScreen {
                val state = stateProvider()
                Intent(activity, RemoteAppManagerActivity::class.java).apply {
                    putExtra(RemoteAppManagerActivity.EXTRA_IS_REMOTE, true)
                    putExtra(RemoteAppManagerActivity.EXTRA_WARD_ID, state.wardId)
                    putExtra(RemoteAppManagerActivity.EXTRA_WARD_NAME, state.wardName)
                }
            }
        }

        activity.findViewById<View>(R.id.tileWaqfa)?.setOnClickListener {
            onLaunchSubScreen {
                val state = stateProvider()
                Intent(activity, WaqfaSettingsActivity::class.java).apply {
                    putExtra(WaqfaSettingsActivity.EXTRA_IS_REMOTE, true)
                    putExtra(WaqfaSettingsActivity.EXTRA_WARD_ID, state.wardId)
                    RemotePolicyHandoffCache.writeToIntent(this, state.currentPolicy, WaqfaSettingsActivity.EXTRA_POLICY_JSON)
                }
            }
        }

        activity.findViewById<View>(R.id.tileAiShield)?.setOnClickListener {
            onOpenAiShieldSheet(stateProvider())
        }

        activity.findViewById<View>(R.id.tilePageShield)?.setOnClickListener {
            onLaunchSubScreen {
                val state = stateProvider()
                Intent(activity, PageShieldSettingsActivity::class.java).apply {
                    putExtra(PageShieldSettingsActivity.EXTRA_IS_REMOTE, true)
                    putExtra(PageShieldSettingsActivity.EXTRA_WARD_ID, state.wardId)
                    RemotePolicyHandoffCache.writeToIntent(this, state.currentPolicy, PageShieldSettingsActivity.EXTRA_POLICY_JSON)
                }
            }
        }

        activity.findViewById<View>(R.id.tileWordShield)?.setOnClickListener {
            onLaunchSubScreen {
                val state = stateProvider()
                Intent(activity, WordShieldSettingsActivity::class.java).apply {
                    putExtra(WordShieldSettingsActivity.EXTRA_IS_REMOTE, true)
                    putExtra(WordShieldSettingsActivity.EXTRA_WARD_ID, state.wardId)
                    RemotePolicyHandoffCache.writeToIntent(this, state.currentPolicy, WordShieldSettingsActivity.EXTRA_POLICY_JSON)
                }
            }
        }

        activity.findViewById<View>(R.id.tileOtherSettings)?.setOnClickListener {
            onLaunchSubScreen {
                val state = stateProvider()
                Intent(activity, OtherSettingsActivity::class.java).apply {
                    putExtra(OtherSettingsActivity.EXTRA_IS_REMOTE, true)
                    putExtra(OtherSettingsActivity.EXTRA_WARD_ID, state.wardId)
                    putExtra(OtherSettingsActivity.EXTRA_WARD_NAME, state.wardName)
                    RemotePolicyHandoffCache.writeToIntent(this, state.currentPolicy, OtherSettingsActivity.EXTRA_POLICY_JSON)
                }
            }
        }

        activity.findViewById<View>(R.id.tileSelfControlPermissions)?.setOnClickListener {
            onLaunchSubScreen {
                val state = stateProvider()
                Intent(activity, GuardianSelfControlSettingsActivity::class.java).apply {
                    putExtra(GuardianSelfControlSettingsActivity.EXTRA_WARD_ID, state.wardId)
                    RemotePolicyHandoffCache.writeToIntent(
                        this,
                        state.currentPolicy,
                        GuardianSelfControlSettingsActivity.EXTRA_POLICY_JSON
                    )
                }
            }
        }
    }

    fun renderSummaries(summaries: GuardianHubSummaries) {
        bindSummary(R.id.tvWebFilterStatus, summaries.webFilterSummary)
        bindSummary(R.id.tvAppManagerStatus, summaries.appManagerSummary)
        bindSummary(R.id.tvFortressesStatus, summaries.fortressesSummary)
        bindSummary(R.id.tvCurfewStatus, summaries.curfewSummary)
        bindSummary(R.id.tvWaqfaStatus, summaries.waqfaSummary)
        bindSummary(R.id.tvAiShieldStatus, summaries.aiShieldSummary)
        bindSummary(R.id.tvPageShieldStatus, summaries.pageShieldSummary)
        bindSummary(R.id.tvWordShieldStatus, summaries.wordShieldSummary)
        bindSummary(R.id.tvOtherSettingsStatus, summaries.otherSettingsSummary)
        bindSummary(R.id.tvSelfControlPermissionsStatus, summaries.selfControlPermissionsSummary)
    }

    fun renderLockPills(state: GuardianControlUiState) {
        val policy = state.currentPolicy
        val lockAll = !policy.isSelfControlAllowed
        bindLockPill(R.id.pillLockWebFilter, lockAll || !policy.selfControlWebAllowed, policy.guardianLockModeFor(LockTargetIds.PAGE_WEB_FILTER))
        bindLockPill(R.id.pillLockAppManager, lockAll || !policy.selfControlAppsAllowed, policy.guardianLockModeFor(LockTargetIds.PAGE_APP_MANAGER))
        bindLockPill(R.id.pillLockFortresses, lockAll || !policy.selfControlFortressesAllowed, policy.guardianLockModeFor(LockTargetIds.PAGE_FORTRESSES))
        bindLockPill(R.id.pillLockCurfew, lockAll || !policy.selfControlCurfewAllowed, policy.guardianLockModeFor(LockTargetIds.PAGE_CURFEW))
        bindLockPill(R.id.pillLockWaqfa, lockAll || !policy.selfControlWaqfaAllowed, policy.guardianLockModeFor(LockTargetIds.PAGE_WAQFA))
        bindLockPill(R.id.pillLockAiShield, lockAll, null)
        bindLockPill(R.id.pillLockPageShield, lockAll || !policy.selfControlPageShieldAllowed, policy.guardianLockModeFor(LockTargetIds.PAGE_PAGE_SHIELD))
        bindLockPill(R.id.pillLockWordShield, lockAll || !policy.selfControlWordShieldAllowed, policy.guardianLockModeFor(LockTargetIds.PAGE_WORD_SHIELD))
        bindLockPill(R.id.pillLockOtherSettings, lockAll || !policy.selfControlOtherSettingsAllowed, policy.guardianLockModeFor(LockTargetIds.PAGE_OTHER_SETTINGS))
    }

    private fun bindSummary(textViewId: Int, text: String) {
        if (text.isEmpty()) return
        activity.findViewById<TextView>(textViewId)?.text = text
    }

    private fun bindLockPill(
        pillId: Int,
        isSectionRestricted: Boolean,
        remoteLockMode: GuardianTargetLockMode?
    ) {
        val pill = activity.findViewById<HisnLockPillView>(pillId) ?: return
        pill.isClickable = false
        pill.isFocusable = false
        val badgeState = when {
            remoteLockMode == GuardianTargetLockMode.HARD_LOCKED -> LockBadgeState.GUARDIAN_HARD_LOCKED
            remoteLockMode == GuardianTargetLockMode.APPROVAL_REQUIRED -> LockBadgeState.GUARDIAN_APPROVAL_IDLE
            isSectionRestricted -> LockBadgeState.GUARDIAN_LOCKED
            else -> LockBadgeState.UNLOCKED
        }
        pill.bindState(
            state = badgeState,
            rule = null,
            animate = false,
            hideWhenUnlocked = true
        )
    }

    fun renderPolicyReadyState(policyReady: Boolean) {
        val tileAlpha = if (policyReady) 1.0f else 0.55f
        for (tileId in POLICY_TILE_IDS) {
            activity.findViewById<View>(tileId)?.let { tile ->
                tile.isEnabled = policyReady
                tile.alpha = tileAlpha
            }
        }
    }

    companion object {
        private val POLICY_TILE_IDS = intArrayOf(
            R.id.tileFortresses,
            R.id.tileCurfew,
            R.id.tileWebFilter,
            R.id.tileAppManager,
            R.id.tileWaqfa,
            R.id.tileAiShield,
            R.id.tilePageShield,
            R.id.tileWordShield,
            R.id.tileOtherSettings,
            R.id.tileSelfControlPermissions
        )
    }
}
