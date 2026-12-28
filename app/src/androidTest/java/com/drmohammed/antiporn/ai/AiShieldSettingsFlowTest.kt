package com.drmohammed.antiporn.ai

import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.databinding.BottomSheetAiShieldSettingsBinding
import com.drmohammed.antiporn.ui.settings.AiShieldSettingsBottomSheet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AiShieldSettingsFlowTest {

    @Test
    fun newRemoteInstance_preservesScalarArgumentsWithoutFullPolicyBundle() {
        val sheet = AiShieldSettingsBottomSheet.newRemoteInstance(
            wardId = "ward-scalar-1",
            initialEnabled = true,
            initialSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
            initialProtectionLevel = DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM
        )
        val args = sheet.arguments
        assertNotNull(args)
        assertEquals(true, args?.getBoolean("arg_is_remote", false))
        assertEquals("ward-scalar-1", args?.getString("arg_ward_id"))
        assertEquals(true, args?.getBoolean("arg_initial_enabled", false))
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_QUIET,
            args?.getString("arg_initial_sensitivity")
        )
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_MAXIMUM,
            args?.getString("arg_initial_protection_level")
        )
        assertTrue(args?.containsKey("arg_initial_policy_json") != true)
    }

    @Test
    fun newRemoteInstance_normalizesProtectionLevelAndSensitivity() {
        val sheet = AiShieldSettingsBottomSheet.newRemoteInstance(
            wardId = "ward-norm",
            initialEnabled = false,
            initialSensitivity = "  strict ",
            initialProtectionLevel = " strict "
        )
        val args = sheet.arguments
        assertNotNull(args)
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_SENSITIVITY_STRICT,
            args?.getString("arg_initial_sensitivity")
        )
        assertEquals(
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT,
            args?.getString("arg_initial_protection_level")
        )
    }

    @Test
    fun newRemoteInstance_preservesUnsupportedFutureProtectionLevelWithoutCoercion() {
        val sheet = AiShieldSettingsBottomSheet.newRemoteInstance(
            wardId = "ward-future",
            initialEnabled = true,
            initialSensitivity = DevicePolicyBundle.SCREEN_AI_SENSITIVITY_BALANCED,
            initialProtectionLevel = "FUTURE_V9"
        )
        assertEquals("FUTURE_V9", sheet.arguments?.getString("arg_initial_protection_level"))
    }

    @Test
    fun bottomSheetLayout_inflatesWithLtrDiagnosticsValueAndFormattedResources() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val targetContext = instrumentation.targetContext
        val themedContext = ContextThemeWrapper(targetContext, R.style.Theme_Antiporn)
        var inflatedTextDirection = View.TEXT_DIRECTION_INHERIT
        instrumentation.runOnMainSync {
            val binding = BottomSheetAiShieldSettingsBinding.inflate(LayoutInflater.from(themedContext))
            inflatedTextDirection = binding.tvDiagEffectiveLevelValue.textDirection
        }

        assertEquals(View.TEXT_DIRECTION_LTR, inflatedTextDirection)
        val diagLabel = targetContext.getString(R.string.ai_diagnostics_protection_level_label)
        assertFalse("Diagnostics label must not end with colon: '$diagLabel'", diagLabel.endsWith(":"))
        val formattedEffective = targetContext.getString(
            R.string.ai_diagnostics_effective_level_format,
            DevicePolicyBundle.SCREEN_AI_PROTECTION_LEVEL_STRICT,
            "NONE"
        )
        assertEquals("STRICT / NONE", formattedEffective)
    }

    @Test
    fun aiProfileSummaryString_fitsWithin40CharsAcrossAllNineCombinations() {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val levels = listOf(
            targetContext.getString(R.string.ai_protection_level_balanced),
            targetContext.getString(R.string.ai_protection_level_strict),
            targetContext.getString(R.string.ai_protection_level_maximum)
        )
        val sensitivities = listOf(
            targetContext.getString(R.string.ai_sensitivity_quiet_short),
            targetContext.getString(R.string.ai_sensitivity_balanced_short),
            targetContext.getString(R.string.ai_sensitivity_strict_short)
        )
        for (level in levels) {
            for (sens in sensitivities) {
                val summary = targetContext.getString(
                    R.string.self_control_summary_ai_shield_profile,
                    level,
                    sens
                )
                assertTrue("AI profile summary exceeds 40 chars: '$summary'", summary.length <= 40)
            }
        }
    }
}
