package com.drmohammed.antiporn.ota.repository

import android.content.Context
import timber.log.Timber
import java.io.File

/**
 * Purges obsolete OTA APK binaries and transient .tmp artifacts from the internal cache directory.
 */
internal object OtaCachePurger {

    private const val TAG = "AntiPorn_OtaRepo"

    fun purge(context: Context, excludeVersionCode: Long?): Int {
        var deletedCount = 0
        try {
            val otaCacheDir = File(context.cacheDir, "ota")
            if (!otaCacheDir.exists() || !otaCacheDir.isDirectory) {
                return 0
            }
            val files = otaCacheDir.listFiles() ?: return 0
            for (file in files) {
                if (file.isFile && (file.extension.equals("apk", ignoreCase = true) || file.extension.equals("tmp", ignoreCase = true))) {
                    if (excludeVersionCode != null && file.name.startsWith("antiporn_update_${excludeVersionCode}.apk", ignoreCase = true)) {
                        continue
                    }
                    if (file.delete()) {
                        deletedCount++
                        Timber.tag(TAG).d("Purged OTA cache file: %s", file.name)
                    } else {
                        Timber.tag(TAG).w("Failed to delete OTA cache file: %s", file.name)
                    }
                }
            }
            if (deletedCount > 0) {
                Timber.tag(TAG).i("OTA cache purge completed: removed %d obsolete package(s)", deletedCount)
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error during OTA cache purge")
        }
        return deletedCount
    }
}
