package com.drmohammed.antiporn.pageshield.engine

import android.content.Context
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.telemetry.SafeDpmGateway
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * معالج استعادة حالة تجميد «درع الصفحات» بعد إعادة تشغيل الهاتف (Boot Recovery).
 */
object PageShieldBootHandler {

    private const val TAG = "AntiPorn_PageShieldBoot"

    suspend fun onBoot(context: Context): Unit = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext ?: context
        Timber.tag(TAG).i("PageShieldBootHandler reconciling active freezes on boot...")

        try {
            com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager.onBoot(appContext)
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error reconciling PageShield on boot")
        }
    }
}
