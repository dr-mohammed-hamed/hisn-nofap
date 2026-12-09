package com.drmohammed.antiporn.waqfa.engine

import android.content.Context
import timber.log.Timber
import com.drmohammed.antiporn.core.freeze.AppFreezeLeaseManager
import com.drmohammed.antiporn.waqfa.data.WaqfaRepository
import com.drmohammed.antiporn.waqfa.model.WaqfaSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * معالج استعادة حالة نظام «وَقْفَة» بعد إعادة تشغيل الهاتف (Boot Recovery).
 * يضمن فك تجميد التطبيقات التي انقضت مدة تهدئتها، وإعادة جدولة منبهات التهدئة المتبقية.
 */
object WaqfaBootHandler {

    private const val TAG = "AntiPorn_WaqfaBoot"

    suspend fun onBoot(context: Context): Unit = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        Timber.tag(TAG).i("WaqfaBootHandler reconciling active cooldowns and sessions on boot...")

        try {
            // 1. فحص ومعالجة التطبيقات المجمدة في التهدئة عبر محرك التجميد الموحد
            AppFreezeLeaseManager.onBoot(appContext)

            // 2. فحص الجلسات النشطة في قاعدة البيانات
            val repository = WaqfaRepository.getInstance(appContext)
            val activeSessions = repository.getAllActiveSessions()
            for (session in activeSessions) {
                // Device reboot resets monotonic elapsedRealtime and returns the user to the lock/home screen,
                // so any pre-boot active Waqfa session is cleanly closed.
                repository.endSession(session.id, WaqfaSession.ACTION_USER_EARLY_EXIT)
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error in WaqfaBootHandler.onBoot")
        }
    }
}
