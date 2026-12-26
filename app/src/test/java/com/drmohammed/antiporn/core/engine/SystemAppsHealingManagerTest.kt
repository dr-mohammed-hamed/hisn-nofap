package com.drmohammed.antiporn.core.engine

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ChangedPackages
import android.content.pm.FeatureInfo
import android.content.pm.InstrumentationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.PermissionGroupInfo
import android.content.pm.PermissionInfo
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.SharedLibraryInfo
import android.content.pm.VersionedPackage
import android.content.res.Resources
import android.content.res.XmlResourceParser
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.UserHandle
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [SystemAppsHealingManager] and OEM App Stores immunity.
 */
class SystemAppsHealingManagerTest {

    @Test
    fun testPreinstalledOemStores_containsMajorVendors() {
        val stores = SystemAppsHealingManager.PREINSTALLED_OEM_STORES
        assertTrue("Must include Samsung Galaxy Store", stores.contains("com.sec.android.app.samsungapps"))
        assertTrue("Must include Xiaomi GetApps", stores.contains("com.xiaomi.mipicks"))
        assertTrue("Must include Huawei AppGallery", stores.contains("com.huawei.appmarket"))
        assertTrue("Must include Oppo Market", stores.contains("com.oppo.market"))
        assertTrue("Must include Realme Market", stores.contains("com.heytap.market"))
        assertTrue("Must include Vivo App Store", stores.contains("com.vivo.appstore"))
        assertTrue("Must include Honor App Market", stores.contains("com.hihonor.appmarket"))
        assertTrue("Must include Transsion Palm Store", stores.contains("com.transsion.palmstore"))
    }

    @Test
    fun testAppPolicyRegistry_isAppStoreRecognizesOemStores() {
        assertTrue(AppPolicyRegistry.isAppStore("com.sec.android.app.samsungapps"))
        assertTrue(AppPolicyRegistry.isAppStore("com.xiaomi.mipicks"))
        assertTrue(AppPolicyRegistry.isAppStore("com.huawei.appmarket"))
        assertTrue(AppPolicyRegistry.isAppStore("com.oppo.market"))
        assertTrue(AppPolicyRegistry.isAppStore("com.heytap.market"))
        assertTrue(AppPolicyRegistry.isAppStore("com.vivo.appstore"))
        assertTrue(AppPolicyRegistry.isAppStore("com.hihonor.appmarket"))
        assertTrue(AppPolicyRegistry.isAppStore("com.transsion.palmstore"))
        assertTrue(AppPolicyRegistry.isAppStore("com.android.vending"))
        assertFalse(AppPolicyRegistry.isAppStore("com.android.chrome"))
    }

    @Test
    fun testHealingConcurrencyGuard_initialStateIsFalse() {
        assertFalse(SystemAppsHealingManager.isHealingRunning.get())
    }

    @Test
    fun testIsAppAlreadyEnabled_requiresLaunchIntentAndInstalledFlag() {
        val pkg = "com.sec.android.app.samsungapps"
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = null
        }

        val noLauncherPm = FakeStorePackageManager(
            pkg = pkg,
            enabled = true,
            installed = true,
            hasLauncher = false
        )
        assertFalse(
            "Galaxy Store without launch intent must not be treated as already enabled",
            SystemAppsHealingManager.isAppAlreadyEnabled(context, noLauncherPm, pkg)
        )

        val notInstalledPm = FakeStorePackageManager(
            pkg = pkg,
            enabled = true,
            installed = false,
            hasLauncher = true
        )
        assertFalse(
            "Galaxy Store without FLAG_INSTALLED must not be treated as already enabled",
            SystemAppsHealingManager.isAppAlreadyEnabled(context, notInstalledPm, pkg)
        )

        val healthyPm = FakeStorePackageManager(
            pkg = pkg,
            enabled = true,
            installed = true,
            hasLauncher = true
        )
        assertTrue(
            "Galaxy Store with launch intent, FLAG_INSTALLED, and enabled=true should be considered ready",
            SystemAppsHealingManager.isAppAlreadyEnabled(context, healthyPm, pkg)
        )
    }

    @Test
    fun testShouldSkipKnoxLockedGalaxyStoreHeal_requiresInstalledForUser0() {
        val pkg = "com.sec.android.app.samsungapps"

        val notInstalledPm = FakeStorePackageManager(
            pkg = pkg,
            enabled = true,
            installed = false,
            hasLauncher = false
        )
        assertFalse(
            "Must NOT skip enableSystemApp when FLAG_INSTALLED is absent",
            SystemAppsHealingManager.shouldSkipKnoxLockedGalaxyStoreHeal(notInstalledPm, pkg, isHidden = false)
        )

        val installedPm = FakeStorePackageManager(
            pkg = pkg,
            enabled = true,
            installed = true,
            hasLauncher = false
        )
        assertTrue(
            "Should skip enableSystemApp when FLAG_INSTALLED is set and not hidden",
            SystemAppsHealingManager.shouldSkipKnoxLockedGalaxyStoreHeal(installedPm, pkg, isHidden = false)
        )
        assertFalse(
            "Must NOT skip enableSystemApp when hidden",
            SystemAppsHealingManager.shouldSkipKnoxLockedGalaxyStoreHeal(installedPm, pkg, isHidden = true)
        )

        val explicitlyEnabledPm = FakeStorePackageManager(
            pkg = pkg,
            enabled = true,
            installed = true,
            hasLauncher = false,
            enabledSetting = PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        )
        assertTrue(
            "Should skip enableSystemApp when COMPONENT_ENABLED_STATE_ENABLED and FLAG_INSTALLED",
            SystemAppsHealingManager.shouldSkipKnoxLockedGalaxyStoreHeal(explicitlyEnabledPm, pkg, isHidden = false)
        )

        val disabledPm = FakeStorePackageManager(
            pkg = pkg,
            enabled = false,
            installed = true,
            hasLauncher = false,
            enabledSetting = PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        )
        assertFalse(
            "Must NOT skip enableSystemApp when COMPONENT_ENABLED_STATE_DISABLED",
            SystemAppsHealingManager.shouldSkipKnoxLockedGalaxyStoreHeal(disabledPm, pkg, isHidden = false)
        )
    }

    @Test
    fun testShouldSkipSystemDisabledStoreHeal_skipsInstalledUnhiddenDisabledStore() {
        val pkg = "com.xiaomi.mipicks"

        val disabledStates = listOf(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
        )
        for (state in disabledStates) {
            val disabledInstalledPm = FakeStorePackageManager(
                pkg = pkg,
                enabled = false,
                installed = true,
                hasLauncher = false,
                enabledSetting = state
            )
            assertTrue(
                "Should skip heal when installed, unhidden, and disabled (state=$state)",
                SystemAppsHealingManager.shouldSkipSystemDisabledStoreHeal(disabledInstalledPm, pkg, isHidden = false)
            )
            assertFalse(
                "Must NOT skip heal when hidden by Device Owner (state=$state)",
                SystemAppsHealingManager.shouldSkipSystemDisabledStoreHeal(disabledInstalledPm, pkg, isHidden = true)
            )

            val notInstalledPm = FakeStorePackageManager(
                pkg = pkg,
                enabled = false,
                installed = false,
                hasLauncher = false,
                enabledSetting = state
            )
            assertFalse(
                "Must NOT skip heal when FLAG_INSTALLED is absent (state=$state)",
                SystemAppsHealingManager.shouldSkipSystemDisabledStoreHeal(notInstalledPm, pkg, isHidden = false)
            )
        }

        val defaultStatePm = FakeStorePackageManager(
            pkg = pkg,
            enabled = true,
            installed = true,
            hasLauncher = false,
            enabledSetting = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        )
        assertFalse(
            "Must NOT skip heal when enabledSetting is DEFAULT",
            SystemAppsHealingManager.shouldSkipSystemDisabledStoreHeal(defaultStatePm, pkg, isHidden = false)
        )

        val enabledStatePm = FakeStorePackageManager(
            pkg = pkg,
            enabled = true,
            installed = true,
            hasLauncher = false,
            enabledSetting = PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        )
        assertFalse(
            "Must NOT skip heal when enabledSetting is ENABLED",
            SystemAppsHealingManager.shouldSkipSystemDisabledStoreHeal(enabledStatePm, pkg, isHidden = false)
        )
    }

    @Suppress("OVERRIDE_DEPRECATION")
    private class FakeStorePackageManager(
        private val pkg: String,
        private val enabled: Boolean,
        private val installed: Boolean,
        private val hasLauncher: Boolean,
        private val enabledSetting: Int = COMPONENT_ENABLED_STATE_DEFAULT
    ) : PackageManager() {
        override fun getLaunchIntentForPackage(packageName: String): Intent? =
            if (packageName == pkg && hasLauncher) Intent() else null

        override fun getApplicationInfo(packageName: String, flags: Int): ApplicationInfo {
            if (packageName != pkg) throw NameNotFoundException(packageName)
            return ApplicationInfo().apply {
                this.packageName = pkg
                this.enabled = this@FakeStorePackageManager.enabled
                this.flags = if (installed) ApplicationInfo.FLAG_INSTALLED else 0
            }
        }

        override fun getApplicationEnabledSetting(packageName: String): Int = enabledSetting
        override fun getPackageInfo(packageName: String, flags: Int): PackageInfo = throw NameNotFoundException(packageName)
        override fun getPackageInfo(packageName: String, flags: PackageInfoFlags): PackageInfo = throw NameNotFoundException(packageName)
        override fun getPackageInfo(versionedPackage: VersionedPackage, flags: Int): PackageInfo = throw NameNotFoundException(versionedPackage.packageName)
        override fun getPackageGids(packageName: String): IntArray = throw NameNotFoundException(packageName)
        override fun getPackageGids(packageName: String, flags: Int): IntArray = throw NameNotFoundException(packageName)
        override fun getPackageUid(packageName: String, flags: Int): Int = throw NameNotFoundException(packageName)
        override fun currentToCanonicalPackageNames(packageNames: Array<out String>): Array<String> = emptyArray()
        override fun canonicalToCurrentPackageNames(packageNames: Array<out String>): Array<String> = emptyArray()
        override fun getLeanbackLaunchIntentForPackage(packageName: String): Intent? = null
        override fun getPermissionInfo(permName: String, flags: Int): PermissionInfo = throw NameNotFoundException(permName)
        override fun queryPermissionsByGroup(permissionGroup: String?, flags: Int): List<PermissionInfo> = emptyList()
        override fun getPermissionGroupInfo(groupName: String, flags: Int): PermissionGroupInfo = throw NameNotFoundException(groupName)
        override fun getAllPermissionGroups(flags: Int): List<PermissionGroupInfo> = emptyList()
        override fun getActivityInfo(component: ComponentName, flags: Int): ActivityInfo = throw NameNotFoundException()
        override fun getReceiverInfo(component: ComponentName, flags: Int): ActivityInfo = throw NameNotFoundException()
        override fun getServiceInfo(component: ComponentName, flags: Int): ServiceInfo = throw NameNotFoundException()
        override fun getProviderInfo(component: ComponentName, flags: Int): ProviderInfo = throw NameNotFoundException()
        override fun getInstalledPackages(flags: Int): List<PackageInfo> = emptyList()
        override fun getPackagesHoldingPermissions(permissions: Array<out String>, flags: Int): List<PackageInfo> = emptyList()
        override fun checkPermission(permName: String, packageName: String): Int = PERMISSION_DENIED
        override fun isPermissionRevokedByPolicy(permName: String, packageName: String): Boolean = false
        override fun addPermission(info: PermissionInfo): Boolean = false
        override fun addPermissionAsync(info: PermissionInfo): Boolean = false
        override fun removePermission(permName: String) {}
        override fun checkSignatures(packageName1: String, packageName2: String): Int = SIGNATURE_NO_MATCH
        override fun checkSignatures(uid1: Int, uid2: Int): Int = SIGNATURE_NO_MATCH
        override fun getPackagesForUid(uid: Int): Array<String>? = null
        override fun getNameForUid(uid: Int): String? = null
        override fun getInstalledApplications(flags: Int): List<ApplicationInfo> = emptyList()
        override fun isInstantApp(): Boolean = false
        override fun isInstantApp(packageName: String): Boolean = false
        override fun getInstantAppCookieMaxBytes(): Int = 0
        override fun getInstantAppCookie(): ByteArray = byteArrayOf()
        override fun clearInstantAppCookie() {}
        override fun updateInstantAppCookie(cookie: ByteArray?) {}
        override fun getSystemSharedLibraryNames(): Array<String>? = null
        override fun getSharedLibraries(flags: Int): List<SharedLibraryInfo> = emptyList()
        override fun getChangedPackages(sequenceNumber: Int): ChangedPackages? = null
        override fun getSystemAvailableFeatures(): Array<FeatureInfo> = emptyArray()
        override fun hasSystemFeature(featureName: String): Boolean = false
        override fun hasSystemFeature(featureName: String, version: Int): Boolean = false
        override fun resolveActivity(intent: Intent, flags: Int): ResolveInfo? = null
        override fun queryIntentActivities(intent: Intent, flags: Int): List<ResolveInfo> = emptyList()
        override fun queryIntentActivityOptions(caller: ComponentName?, specifics: Array<out Intent>?, intent: Intent, flags: Int): List<ResolveInfo> = emptyList()
        override fun queryBroadcastReceivers(intent: Intent, flags: Int): List<ResolveInfo> = emptyList()
        override fun resolveService(intent: Intent, flags: Int): ResolveInfo? = null
        override fun queryIntentServices(intent: Intent, flags: Int): List<ResolveInfo> = emptyList()
        override fun queryIntentContentProviders(intent: Intent, flags: Int): List<ResolveInfo> = emptyList()
        override fun resolveContentProvider(authority: String, flags: Int): ProviderInfo? = null
        override fun queryContentProviders(processName: String?, uid: Int, flags: Int): List<ProviderInfo> = emptyList()
        override fun getInstrumentationInfo(className: ComponentName, flags: Int): InstrumentationInfo = throw NameNotFoundException()
        override fun queryInstrumentation(targetPackage: String, flags: Int): List<InstrumentationInfo> = emptyList()
        override fun getDrawable(packageName: String, resid: Int, appInfo: ApplicationInfo?): Drawable? = null
        override fun getActivityIcon(activityName: ComponentName): Drawable = throw NameNotFoundException()
        override fun getActivityIcon(intent: Intent): Drawable = throw NameNotFoundException()
        override fun getActivityBanner(activityName: ComponentName): Drawable? = null
        override fun getActivityBanner(intent: Intent): Drawable? = null
        override fun getDefaultActivityIcon(): Drawable = throw UnsupportedOperationException()
        override fun getApplicationIcon(info: ApplicationInfo): Drawable = throw UnsupportedOperationException()
        override fun getApplicationIcon(packageName: String): Drawable = throw NameNotFoundException(packageName)
        override fun getApplicationBanner(info: ApplicationInfo): Drawable? = null
        override fun getApplicationBanner(packageName: String): Drawable? = null
        override fun getActivityLogo(activityName: ComponentName): Drawable? = null
        override fun getActivityLogo(intent: Intent): Drawable? = null
        override fun getApplicationLogo(info: ApplicationInfo): Drawable? = null
        override fun getApplicationLogo(packageName: String): Drawable? = null
        override fun getUserBadgedIcon(drawable: Drawable, user: UserHandle): Drawable = drawable
        override fun getUserBadgedDrawableForDensity(drawable: Drawable, user: UserHandle, badgeLocation: Rect?, badgeDensity: Int): Drawable = drawable
        override fun getUserBadgedLabel(label: CharSequence, user: UserHandle): CharSequence = label
        override fun getText(packageName: String, resid: Int, appInfo: ApplicationInfo?): CharSequence? = null
        override fun getXml(packageName: String, resid: Int, appInfo: ApplicationInfo?): XmlResourceParser? = null
        override fun getApplicationLabel(info: ApplicationInfo): CharSequence = ""
        override fun getResourcesForActivity(activityName: ComponentName): Resources = throw NameNotFoundException()
        override fun getResourcesForApplication(app: ApplicationInfo): Resources = throw NameNotFoundException()
        override fun getResourcesForApplication(packageName: String): Resources = throw NameNotFoundException(packageName)
        override fun verifyPendingInstall(id: Int, verificationCode: Int) {}
        override fun extendVerificationTimeout(id: Int, verificationCodeAtTimeout: Int, millisecondsToDelay: Long) {}
        override fun setInstallerPackageName(targetPackage: String, installerPackageName: String?) {}
        override fun getInstallerPackageName(packageName: String): String? = null
        override fun addPackageToPreferred(packageName: String) {}
        override fun removePackageFromPreferred(packageName: String) {}
        override fun getPreferredPackages(flags: Int): List<PackageInfo> = emptyList()
        override fun addPreferredActivity(filter: IntentFilter, match: Int, set: Array<out ComponentName>?, activity: ComponentName) {}
        override fun clearPackagePreferredActivities(packageName: String) {}
        override fun getPreferredActivities(outFilters: MutableList<IntentFilter>, outActivities: MutableList<ComponentName>, packageName: String?): Int = 0
        override fun setComponentEnabledSetting(componentName: ComponentName, newState: Int, flags: Int) {}
        override fun getComponentEnabledSetting(componentName: ComponentName): Int = COMPONENT_ENABLED_STATE_DEFAULT
        override fun setApplicationEnabledSetting(packageName: String, newState: Int, flags: Int) {}
        override fun isSafeMode(): Boolean = false
        override fun setApplicationCategoryHint(packageName: String, categoryHint: Int) {}
        override fun getPackageInstaller(): PackageInstaller = throw UnsupportedOperationException()
        override fun canRequestPackageInstalls(): Boolean = false
    }
}
