package com.drmohammed.antiporn.ui.control.curfew

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.drmohammed.antiporn.core.policy.AppPolicyRegistry
import com.drmohammed.antiporn.curfew.CurfewAppResolver
import com.drmohammed.antiporn.curfew.CurfewConfig
import com.drmohammed.antiporn.data.model.InstalledAppDto
import com.drmohammed.antiporn.data.repository.AppInventoryManager
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import timber.log.Timber

internal data class CurfewPickerLoadResult(
    val visibleItems: List<CurfewAppPickerBottomSheet.CurfewAppItem>,
    val hiddenRunPackages: Set<String>,
    val hiddenNetPackages: Set<String>
)

internal object CurfewPickerDataHelper {

    private const val TAG = "CurfewPickerDataHelper"

    suspend fun loadLocalApps(
        appContext: Context,
        initialWhitelist: Set<String>,
        initialVpnBypass: Set<String>,
        customBlacklist: Set<String>,
        isBlockMode: Boolean
    ): CurfewPickerLoadResult {
        val safeContext = appContext.applicationContext
        val criticalPackages = CurfewAppResolver.resolveCoreSystemCriticalPackages(safeContext)
        val installed = AppInventoryManager.getInstance(safeContext).getInstalledApps()
        return partitionVisibleAndHidden(
            installedApps = installed,
            initialWhitelist = initialWhitelist,
            initialVpnBypass = initialVpnBypass,
            isBlockMode = isBlockMode,
            isRestricted = { pkg ->
                isPackageRestricted(pkg, safeContext.packageName, criticalPackages, customBlacklist)
            }
        )
    }

    suspend fun loadRemoteApps(
        appContext: Context,
        wardId: String,
        initialWhitelist: Set<String>,
        initialVpnBypass: Set<String>,
        customBlacklist: Set<String>,
        isBlockMode: Boolean
    ): CurfewPickerLoadResult {
        val safeContext = appContext.applicationContext
        val criticalPackages = CurfewAppResolver.resolveCoreSystemCriticalPackages(safeContext)
        val inventoryDoc = fetchRemoteInventoryDoc(wardId)
        val rawApps = (inventoryDoc?.get("apps") as? List<*>) ?: emptyList<Any?>()
        val parsedApps = rawApps.mapNotNull { raw ->
            @Suppress("UNCHECKED_CAST")
            (raw as? Map<String, Any?>)?.let { InstalledAppDto.fromMap(it) }
        }.filter { it.packageName.isNotBlank() }

        return partitionVisibleAndHidden(
            installedApps = parsedApps,
            initialWhitelist = initialWhitelist,
            initialVpnBypass = initialVpnBypass,
            isBlockMode = isBlockMode,
            isRestricted = { pkg ->
                isPackageRestricted(pkg, safeContext.packageName, criticalPackages, customBlacklist)
            }
        )
    }

    private suspend fun fetchRemoteInventoryDoc(wardId: String): DocumentSnapshot? {
        val firestore = FirebaseFirestore.getInstance()
        return try {
            firestore.collection("inventories").document(wardId).get().await()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.tag(TAG).w(e, "Network fetch failed for ward inventory (%s), trying cache", wardId)
            try {
                firestore.collection("inventories").document(wardId).get(Source.CACHE).await()
            } catch (cacheEx: Exception) {
                if (cacheEx is CancellationException) throw cacheEx
                Timber.tag(TAG).w(cacheEx, "Failed to fetch ward inventory from cache")
                null
            }
        }
    }

    @VisibleForTesting
    internal fun partitionVisibleAndHidden(
        installedApps: List<InstalledAppDto>,
        initialWhitelist: Set<String>,
        initialVpnBypass: Set<String>,
        isBlockMode: Boolean,
        isRestricted: (String) -> Boolean
    ): CurfewPickerLoadResult {
        val seenPackages = mutableSetOf<String>()
        val visibleItems = mutableListOf<CurfewAppPickerBottomSheet.CurfewAppItem>()

        for (app in installedApps) {
            val pkg = app.packageName
            if (seenPackages.contains(pkg) || isRestricted(pkg)) continue
            seenPackages.add(pkg)

            val isRun = initialWhitelist.contains(pkg)
            val isNet = !isBlockMode && isRun && initialVpnBypass.contains(pkg)
            visibleItems.add(
                CurfewAppPickerBottomSheet.CurfewAppItem(
                    packageName = pkg,
                    appName = app.appName.ifBlank { pkg },
                    isRunAllowed = isRun,
                    isNetAllowed = isNet
                )
            )
        }

        visibleItems.sortBy { it.appName.lowercase() }

        val hiddenRunPackages = (initialWhitelist - seenPackages)
            .filterNot(isRestricted)
            .toSet()
        val hiddenNetPackages = if (isBlockMode) {
            emptySet()
        } else {
            (initialVpnBypass - seenPackages).intersect(hiddenRunPackages)
        }

        return CurfewPickerLoadResult(
            visibleItems = visibleItems,
            hiddenRunPackages = hiddenRunPackages,
            hiddenNetPackages = hiddenNetPackages
        )
    }

    internal fun isPackageRestricted(
        pkg: String,
        selfPackageName: String,
        criticalPackages: Set<String>,
        customBlacklist: Set<String>
    ): Boolean {
        if (pkg.isBlank()) return true
        if (pkg == selfPackageName) return true
        if (criticalPackages.contains(pkg)) return true
        if (AppPolicyRegistry.isImmune(pkg)) return true
        if (customBlacklist.contains(pkg)) return true
        if (CurfewConfig.KNOWN_APP_STORES.contains(pkg)) return true
        if (CurfewConfig.CURFEW_SEARCH_APPS.contains(pkg)) return true
        return false
    }
}
