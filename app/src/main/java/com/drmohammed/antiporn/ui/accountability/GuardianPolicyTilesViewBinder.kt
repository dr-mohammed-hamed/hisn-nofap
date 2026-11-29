package com.drmohammed.antiporn.ui.accountability

import android.content.Intent
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.repository.RemotePolicyHandoffCache
import com.drmohammed.antiporn.fortress.ui.FortressesListActivity
import com.drmohammed.antiporn.pageshield.ui.PageShieldSettingsActivity
import com.drmohammed.antiporn.ui.control.curfew.CurfewSettingsActivity
import com.drmohammed.antiporn.ui.control.other.OtherSettingsActivity
import com.drmohammed.antiporn.ui.control.web.WebFilterSettingsActivity
import com.drmohammed.antiporn.waqfa.ui.settings.WaqfaSettingsActivity
import com.drmohammed.antiporn.wordshield.ui.WordShieldSettingsActivity

/**
 * View binder responsible for binding the Guardian Control Hub's distributed
 * policy navigation tiles and toggling their enabled/alpha readiness state.
 */
internal class GuardianPolicyTilesViewBinder(
    private val activity: AppCompatActivity,
    private val stateProvider: () -> GuardianControlUiState,
    private val onLaunchSubScreen: (() -> Intent) -> Unit
) {

    fun setupListeners() {
        activity.findViewById<View>(R.id.tileFortresses)?.setOnClickListener {
            onLaunchSubScreen {
                val state = stateProvider()
                Intent(activity, FortressesListActivity::class.java).apply {
                    putExtra(FortressesListActivity.EXTRA_IS_REMOTE, true)
                    putExtra(FortressesListActivity.EXTRA_WARD_ID, state.wardId)
                    putExtra(FortressesListActivity.EXTRA_POLICY_JSON, state.currentPolicy.toJson())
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
                    putExtra(CurfewSettingsActivity.EXTRA_POLICY_JSON, state.currentPolicy.toJson())
                }
            }
        }

        activity.findViewById<View>(R.id.tileWebFilter)?.setOnClickListener {
            onLaunchSubScreen {
                val state = stateProvider()
                Intent(activity, WebFilterSettingsActivity::class.java).apply {
                    putExtra(WebFilterSettingsActivity.EXTRA_IS_REMOTE, true)
                    putExtra(WebFilterSettingsActivity.EXTRA_WARD_ID, state.wardId)
                    putExtra(WebFilterSettingsActivity.EXTRA_POLICY_JSON, state.currentPolicy.toJson())
                }
            }
        }

        activity.findViewById<View>(R.id.tileAppManager)?.setOnClickListener {
            onLaunchSubScreen {
                val state = stateProvider()
                Intent(activity, RemoteAppManagerActivity::class.java).apply {
                    putExtra(RemoteAppManagerActivity.EXTRA_IS_LOCAL, false)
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
                    putExtra(WaqfaSettingsActivity.EXTRA_POLICY_JSON, state.currentPolicy.toJson())
                }
            }
        }

        activity.findViewById<View>(R.id.tilePageShield)?.setOnClickListener {
            onLaunchSubScreen {
                val state = stateProvider()
                Intent(activity, PageShieldSettingsActivity::class.java).apply {
                    putExtra(PageShieldSettingsActivity.EXTRA_IS_REMOTE, true)
                    putExtra(PageShieldSettingsActivity.EXTRA_WARD_ID, state.wardId)
                    putExtra(PageShieldSettingsActivity.EXTRA_POLICY_JSON, state.currentPolicy.toJson())
                }
            }
        }

        activity.findViewById<View>(R.id.tileWordShield)?.setOnClickListener {
            onLaunchSubScreen {
                val state = stateProvider()
                Intent(activity, WordShieldSettingsActivity::class.java).apply {
                    putExtra(WordShieldSettingsActivity.EXTRA_IS_REMOTE, true)
                    putExtra(WordShieldSettingsActivity.EXTRA_WARD_ID, state.wardId)
                    putExtra(
                        RemotePolicyHandoffCache.EXTRA_POLICY_HANDOFF_TOKEN,
                        RemotePolicyHandoffCache.put(state.currentPolicy)
                    )
                    val json = state.currentPolicy.toJson()
                    if (json.length <= MAX_BINDER_JSON_CHARS) {
                        putExtra(WordShieldSettingsActivity.EXTRA_POLICY_JSON, json)
                    }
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
                    putExtra(OtherSettingsActivity.EXTRA_POLICY_JSON, state.currentPolicy.toJson())
                }
            }
        }

        activity.findViewById<View>(R.id.tileSelfControlPermissions)?.setOnClickListener {
            onLaunchSubScreen {
                val state = stateProvider()
                Intent(activity, GuardianSelfControlSettingsActivity::class.java).apply {
                    putExtra(GuardianSelfControlSettingsActivity.EXTRA_WARD_ID, state.wardId)
                    putExtra(GuardianSelfControlSettingsActivity.EXTRA_POLICY_JSON, state.currentPolicy.toJson())
                }
            }
        }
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
        private const val MAX_BINDER_JSON_CHARS = 100_000
        private val POLICY_TILE_IDS = intArrayOf(
            R.id.tileFortresses,
            R.id.tileCurfew,
            R.id.tileWebFilter,
            R.id.tileAppManager,
            R.id.tileWaqfa,
            R.id.tilePageShield,
            R.id.tileWordShield,
            R.id.tileOtherSettings,
            R.id.tileSelfControlPermissions
        )
    }
}
