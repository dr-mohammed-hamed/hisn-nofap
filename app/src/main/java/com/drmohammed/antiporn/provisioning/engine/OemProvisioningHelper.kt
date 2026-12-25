package com.drmohammed.antiporn.provisioning.engine

import android.content.Context
import android.content.pm.LauncherApps
import android.os.Build
import android.os.UserManager
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.engine.SecondaryProfileDetector
import com.drmohammed.antiporn.core.engine.SecondaryProfileRiskClassifier
import com.drmohammed.antiporn.core.engine.SecondaryProfileRiskResult
import com.drmohammed.antiporn.provisioning.profiles.ActivationProfileRegistry
import com.drmohammed.antiporn.provisioning.profiles.OemFamily
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Locale

/**
 * OEM-specific detection and guidance helper.
 *
 * Inspects device manufacturer and OEM configurations to present
 * tailored instructions for Xiaomi, Samsung, and Realme/Oppo devices.
 * Adheres strictly to idiomatic Kotlin, < 250 lines, zero external libraries.
 */
object OemProvisioningHelper {

    private const val TAG = "AntiPorn_OemHelper"

    val manufacturer: String get() = Build.MANUFACTURER?.lowercase(Locale.ROOT) ?: ""
    val brand: String get() = Build.BRAND?.lowercase(Locale.ROOT) ?: ""

    fun isXiaomi(): Boolean =
        ActivationProfileRegistry.currentProfile().oemFamily == OemFamily.XIAOMI

    fun isSamsung(): Boolean =
        ActivationProfileRegistry.currentProfile().oemFamily == OemFamily.SAMSUNG

    fun isRealmeOrOppo(context: Context?): Boolean =
        ActivationProfileRegistry.currentProfile(context).requiresOplusPermissionMonitor

    fun isRealmeOrOppo(): Boolean = isRealmeOrOppo(null)

    fun isHonor(): Boolean =
        ActivationProfileRegistry.currentProfile().oemFamily == OemFamily.HONOR

    fun isHuawei(): Boolean =
        ActivationProfileRegistry.currentProfile().oemFamily == OemFamily.HUAWEI

    fun isTranssion(): Boolean =
        ActivationProfileRegistry.currentProfile().oemFamily == OemFamily.TRANSSION

    fun isVivoOrIqoo(): Boolean =
        ActivationProfileRegistry.currentProfile().oemFamily == OemFamily.VIVO_IQOO

    fun supportsOplusHighlight(context: Context? = null): Boolean =
        ActivationProfileRegistry.currentProfile(context).navigation.supportsHighlightNavigation

    /**
     * Checks if secondary users, work profiles, Samsung Knox Secure Folder,
     * or Android 15 Private Space are active on the device.
     */
    fun hasConflictingProfile(context: Context): Boolean {
        return try {
            val userManager = context.getSystemService(Context.USER_SERVICE) as? UserManager
            val profiles = userManager?.userProfiles ?: emptyList()
            if (profiles.size > 1) return true

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
                val launcherProfiles = launcherApps?.profiles ?: emptyList()
                if (launcherProfiles.size > 1) return true
            }

            if (SafeDpmGateway.isDeviceOwner(context)) {
                SecondaryProfileDetector.countSecondaryUsersAndProfiles(context).count > 0
            } else {
                false
            }
        } catch (t: Throwable) {
            Timber.tag(TAG).w(t, "Failed inspecting user profiles: ${t.message}")
            false
        }
    }

    fun hasHighRiskConflictingProfile(context: Context): Boolean =
        SecondaryProfileRiskClassifier.classify(context) is SecondaryProfileRiskResult.HighRisk

    fun requiresPreActivationDangerAck(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Boolean =
        isSamsung() || isXiaomi() || sdkInt >= Build.VERSION_CODES.VANILLA_ICE_CREAM || hasHighRiskConflictingProfile(context)

    fun isDangerConditionStillPresent(context: Context): Boolean =
        if (isSamsung()) hasConflictingProfile(context) else hasHighRiskConflictingProfile(context)

    fun checkSamsungMultiUser(context: Context): Boolean =
        isSamsung() && hasConflictingProfile(context)

    @StringRes
    fun getDevOptionsDialogDescription(): Int =
        resolveDevOptionsDialogDescription(ActivationProfileRegistry.currentProfile().oemFamily)

    @VisibleForTesting
    @StringRes
    internal fun resolveDevOptionsDialogDescription(family: OemFamily): Int = when (family) {
        OemFamily.XIAOMI -> R.string.dialog_enable_dev_desc_miui
        OemFamily.SAMSUNG -> R.string.dialog_enable_dev_desc_samsung
        OemFamily.OPLUS -> R.string.dialog_enable_dev_desc_oplus
        OemFamily.VIVO_IQOO -> R.string.dialog_enable_dev_desc_vivo
        else -> R.string.dialog_enable_dev_desc
    }

    data class OemWarning(
        @param:StringRes val titleRes: Int,
        @param:StringRes val descRes: Int,
        val isCritical: Boolean = false
    )

    data class DangerDialogCopy(
        @param:StringRes val titleRes: Int,
        @param:StringRes val descRes: Int,
        val showRecheckButton: Boolean
    )

    data class PreActivationRiskSnapshot(
        val requiresDangerAck: Boolean,
        val hasConflictingProfile: Boolean,
        val dangerDialogCopy: DangerDialogCopy
    )

    suspend fun inspectPreActivationRisk(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): PreActivationRiskSnapshot =
        withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext ?: context
            val samsung = isSamsung()
            val xiaomi = isXiaomi()
            val riskResult = SecondaryProfileRiskClassifier.classify(appCtx)
            val isHighRisk = riskResult is SecondaryProfileRiskResult.HighRisk
            val hasConflict = if (samsung) (hasConflictingProfile(appCtx) || isHighRisk) else isHighRisk
            val requiresApi35PrivateSpaceAck = sdkInt >= Build.VERSION_CODES.VANILLA_ICE_CREAM
            PreActivationRiskSnapshot(
                requiresDangerAck = samsung || xiaomi || requiresApi35PrivateSpaceAck || isHighRisk,
                hasConflictingProfile = hasConflict,
                dangerDialogCopy = buildDangerDialogStrings(
                    isSamsung = samsung,
                    isXiaomi = xiaomi,
                    hasConflict = hasConflict,
                    sdkInt = sdkInt
                )
            )
        }

    fun getDangerDialogStrings(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): DangerDialogCopy {
        val samsung = isSamsung()
        val riskResult = SecondaryProfileRiskClassifier.classify(context)
        val isHighRisk = riskResult is SecondaryProfileRiskResult.HighRisk
        val hasConflict = if (samsung) (hasConflictingProfile(context) || isHighRisk) else isHighRisk
        return buildDangerDialogStrings(
            isSamsung = samsung,
            isXiaomi = isXiaomi(),
            hasConflict = hasConflict,
            sdkInt = sdkInt
        )
    }

    @VisibleForTesting
    internal fun shouldTreatAsDangerConflict(
        isSamsung: Boolean,
        hasAnyConflictingProfile: Boolean,
        isHighRisk: Boolean
    ): Boolean = if (isSamsung) (hasAnyConflictingProfile || isHighRisk) else isHighRisk

    @VisibleForTesting
    internal fun buildDangerDialogStrings(
        isSamsung: Boolean,
        isXiaomi: Boolean,
        hasConflict: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): DangerDialogCopy {
        val isApi35Plus = sdkInt >= Build.VERSION_CODES.VANILLA_ICE_CREAM
        return when {
            isSamsung && hasConflict -> DangerDialogCopy(
                R.string.oem_samsung_multiuser_title,
                R.string.oem_samsung_multiuser_desc,
                showRecheckButton = true
            )
            isXiaomi && hasConflict -> DangerDialogCopy(
                R.string.oem_xiaomi_multiuser_title,
                R.string.oem_xiaomi_multiuser_desc,
                showRecheckButton = true
            )
            hasConflict -> DangerDialogCopy(
                R.string.dialog_danger_private_space_title,
                if (isApi35Plus) R.string.dialog_danger_private_space_desc
                else R.string.dialog_danger_secondary_space_legacy_desc,
                showRecheckButton = true
            )
            isSamsung && isApi35Plus -> DangerDialogCopy(
                R.string.dialog_danger_private_space_title,
                R.string.dialog_danger_samsung_and_private_space_preventive_desc,
                showRecheckButton = false
            )
            isSamsung -> DangerDialogCopy(
                R.string.dialog_danger_private_space_title,
                R.string.dialog_danger_samsung_preventive_desc,
                showRecheckButton = false
            )
            isXiaomi && isApi35Plus -> DangerDialogCopy(
                R.string.dialog_danger_xiaomi_second_space_preventive_title,
                R.string.dialog_danger_xiaomi_and_private_space_preventive_desc,
                showRecheckButton = false
            )
            isXiaomi -> DangerDialogCopy(
                R.string.dialog_danger_xiaomi_second_space_preventive_title,
                R.string.dialog_danger_xiaomi_second_space_preventive_desc,
                showRecheckButton = false
            )
            isApi35Plus -> DangerDialogCopy(
                R.string.dialog_danger_private_space_title,
                R.string.dialog_danger_private_space_preventive_desc,
                showRecheckButton = false
            )
            else -> DangerDialogCopy(
                R.string.dialog_danger_private_space_title,
                R.string.dialog_danger_secondary_space_legacy_desc,
                showRecheckButton = false
            )
        }
    }

    suspend fun getAllOemWarningsAsync(context: Context): List<OemWarning> =
        withContext(Dispatchers.IO) {
            getAllOemWarnings(context.applicationContext ?: context)
        }

    /**
     * Returns all applicable OEM pre-flight warnings without letting conflicting-profile
     * warnings shadow OPPO/Realme or Xiaomi permission-monitoring requirements.
     */
    fun getAllOemWarnings(context: Context): List<OemWarning> {
        val hasConflict = hasConflictingProfile(context)
        val (isOnlyClone, isBenignCloneOnly) = if (hasConflict) {
            try {
                val profiles = SecondaryProfileDetector.getSecondaryProfiles(context)
                val onlyClone = profiles.isNotEmpty() && profiles.all { it.profileType == SecondaryProfileDetector.ProfileType.CLONE_APP }
                val benignClone = SecondaryProfileRiskClassifier.classify(
                    context,
                    preloadedProfiles = profiles
                ) is SecondaryProfileRiskResult.BenignClonesOnly
                onlyClone to benignClone
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed classifying secondary profiles for OEM warnings")
                false to false
            }
        } else {
            false to false
        }
        return buildAllOemWarnings(
            hasConflictingProfile = hasConflict,
            isSamsung = isSamsung(),
            isXiaomi = isXiaomi(),
            isRealmeOrOppo = isRealmeOrOppo(),
            isOnlyCloneProfile = isOnlyClone,
            isBenignCloneOnly = isBenignCloneOnly
        )
    }

    @VisibleForTesting
    internal fun buildAllOemWarnings(
        hasConflictingProfile: Boolean,
        isSamsung: Boolean,
        isXiaomi: Boolean,
        isRealmeOrOppo: Boolean,
        isOnlyCloneProfile: Boolean = false,
        isBenignCloneOnly: Boolean = false,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): List<OemWarning> {
        val warnings = mutableListOf<OemWarning>()
        if (hasConflictingProfile) {
            warnings.add(
                when {
                    isSamsung -> OemWarning(
                        R.string.oem_samsung_multiuser_title,
                        R.string.oem_samsung_multiuser_desc,
                        isCritical = true
                    )
                    isBenignCloneOnly -> OemWarning(
                        R.string.oem_benign_clone_info_title,
                        R.string.oem_benign_clone_info_desc,
                        isCritical = false
                    )
                    isXiaomi -> OemWarning(
                        R.string.oem_xiaomi_multiuser_title,
                        R.string.oem_xiaomi_multiuser_desc,
                        isCritical = true
                    )
                    isOnlyCloneProfile -> OemWarning(
                        R.string.oem_clone_profile_warning_title,
                        R.string.oem_clone_profile_warning_desc,
                        isCritical = true
                    )
                    else -> OemWarning(
                        R.string.dialog_danger_private_space_title,
                        if (sdkInt >= Build.VERSION_CODES.VANILLA_ICE_CREAM) R.string.dialog_danger_private_space_desc
                        else R.string.dialog_danger_secondary_space_legacy_desc,
                        isCritical = true
                    )
                }
            )
        } else if (isSamsung) {
            warnings.add(
                OemWarning(
                    R.string.oem_samsung_preventive_title,
                    if (sdkInt >= Build.VERSION_CODES.VANILLA_ICE_CREAM) R.string.dialog_danger_samsung_and_private_space_preventive_desc
                    else R.string.oem_samsung_preventive_desc,
                    isCritical = true
                )
            )
        }
        if (isXiaomi) {
            warnings.add(OemWarning(R.string.oem_xiaomi_title, R.string.oem_xiaomi_desc, isCritical = false))
        }
        if (isRealmeOrOppo) {
            warnings.add(OemWarning(R.string.oem_realme_oppo_title, R.string.oem_realme_oppo_desc, isCritical = false))
        }
        return warnings
    }

    /**
     * Returns the primary OEM-specific pre-flight guidance warning, if applicable.
     */
    fun getOemWarning(context: Context): OemWarning? = getAllOemWarnings(context).firstOrNull()
}
