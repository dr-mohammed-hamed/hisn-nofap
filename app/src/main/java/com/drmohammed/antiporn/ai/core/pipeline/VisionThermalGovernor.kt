package com.drmohammed.antiporn.ai.core.pipeline

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.PowerManager
import timber.log.Timber

/**
 * Monitors device thermal headroom and battery-saver mode to scale scan intervals
 * and crop budgets gracefully under thermal pressure.
 */
class VisionThermalGovernor {

    enum class ThermalTier {
        NORMAL,
        WARM_OR_POWER_SAVE,
        HOT_THROTTLED
    }

    data class ThermalBudget(
        val tier: ThermalTier,
        val intervalMultiplier: Float,
        val maxCropsPerFrame: Int,
        val dropOptionalSweepStages: Boolean = false,
        val isCoverageDegraded: Boolean = false
    )

    @SuppressLint("InlinedApi")
    fun evaluate(context: Context): ThermalBudget = Companion.evaluate(context)

    companion object {
        private const val TAG = "VisionThermalGovernor"

        private val BUDGET_NORMAL = ThermalBudget(
            tier = ThermalTier.NORMAL,
            intervalMultiplier = 1.0f,
            maxCropsPerFrame = 2,
            dropOptionalSweepStages = false,
            isCoverageDegraded = false
        )
        private val BUDGET_WARM_OR_POWER_SAVE = ThermalBudget(
            tier = ThermalTier.WARM_OR_POWER_SAVE,
            intervalMultiplier = 1.5f,
            maxCropsPerFrame = 1,
            dropOptionalSweepStages = false,
            isCoverageDegraded = false
        )
        private val BUDGET_HOT_THROTTLED = ThermalBudget(
            tier = ThermalTier.HOT_THROTTLED,
            intervalMultiplier = 2.5f,
            maxCropsPerFrame = 1,
            dropOptionalSweepStages = true,
            isCoverageDegraded = true
        )

        @SuppressLint("InlinedApi")
        fun evaluate(context: Context): ThermalBudget {
            val pm = try {
                context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            } catch (e: Exception) {
                safeLogW("Failed acquiring PowerManager", e)
                null
            } ?: return BUDGET_NORMAL

            val isPowerSave = try {
                pm.isPowerSaveMode
            } catch (e: Exception) {
                safeLogW("Failed reading PowerManager.isPowerSaveMode", e)
                false
            }
            val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    pm.currentThermalStatus
                } catch (e: Exception) {
                    safeLogW("Failed reading PowerManager.currentThermalStatus", e)
                    PowerManager.THERMAL_STATUS_NONE
                }
            } else {
                PowerManager.THERMAL_STATUS_NONE
            }
            return evaluateStatus(thermalStatus, isPowerSave)
        }

        @SuppressLint("InlinedApi")
        internal fun evaluateStatus(thermalStatus: Int, isPowerSaveMode: Boolean): ThermalBudget {
            return when {
                thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> BUDGET_HOT_THROTTLED
                thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE || isPowerSaveMode -> BUDGET_WARM_OR_POWER_SAVE
                else -> BUDGET_NORMAL
            }
        }

        private fun safeLogW(msg: String, tr: Throwable) {
            try {
                Timber.tag(TAG).w(tr, msg)
            } catch (_: RuntimeException) {
            } catch (_: LinkageError) {
            }
        }
    }
}
