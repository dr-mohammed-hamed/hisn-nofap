package com.drmohammed.antiporn.waqfa.data

import android.content.Context
import timber.log.Timber
import com.drmohammed.antiporn.core.security.SensitiveTextFieldCipher
import com.drmohammed.antiporn.core.time.TrustedTimeProvider
import com.drmohammed.antiporn.data.local.db.HisnRoomDatabase
import com.drmohammed.antiporn.waqfa.model.WaqfaIntentType
import com.drmohammed.antiporn.waqfa.model.WaqfaSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * مستودع إدارة بيانات جلسات «وَقْفَة».
 * يمثل نقطة الحقيقة الواحدة لبيانات الجلسات بين قاعدة بيانات Room والمحرك.
 */
class WaqfaRepository(
    private val waqfaDao: WaqfaDao,
    private val context: Context
) {

    suspend fun startSession(
        packageName: String,
        appName: String,
        intentType: WaqfaIntentType,
        reasonOrFeeling: String?,
        durationMinutes: Int
    ): WaqfaSession = withContext(Dispatchers.IO) {
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(context)
        val plannedEnd = if (durationMinutes <= 0) 0L else nowTrusted + (durationMinutes * 60_000L)

        val session = WaqfaSession(
            sessionId = UUID.randomUUID().toString(),
            packageName = packageName,
            appName = appName,
            intentType = intentType,
            reasonOrFeeling = reasonOrFeeling?.trim()?.takeIf { it.isNotBlank() },
            durationMinutes = durationMinutes,
            startedAtTrustedMs = nowTrusted,
            plannedEndAtTrustedMs = plannedEnd,
            isActive = true,
            remainingActiveMs = if (durationMinutes <= 0) 0L else durationMinutes * 60_000L,
            pausedAtTrustedMs = null
        )

        // استبدال الجلسة النشطة السابقة وإدراج الجديدة ذرياً داخل عملية Transaction واحدة
        val encryptedEntity = WaqfaSessionEntity.fromDomain(session).let { entity ->
            entity.copy(
                reasonOrFeeling = SensitiveTextFieldCipher.encryptNullable(context, entity.reasonOrFeeling)
            )
        }
        val rowId = waqfaDao.replaceActiveSessionAtomic(
            packageName = packageName,
            actualEndMs = nowTrusted,
            closeAction = WaqfaSession.ACTION_USER_EARLY_EXIT,
            newSession = encryptedEntity
        )
        Timber.tag(TAG).i("Started new Waqfa session #%d for %s (%d min, %s)", rowId, packageName, durationMinutes, intentType.name)
        session.copy(id = rowId)
    }

    suspend fun endSession(
        sessionId: Long,
        endAction: String
    ): Unit = withContext(Dispatchers.IO) {
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(context)
        waqfaDao.markSessionCompleted(sessionId, nowTrusted, endAction)
        Timber.tag(TAG).i("Ended Waqfa session #%d with action: %s", sessionId, endAction)
    }

    suspend fun updateSessionBudgetState(
        sessionId: Long,
        remainingActiveMs: Long,
        pausedAtTrustedMs: Long?,
        plannedEndAtTrustedMs: Long
    ): Unit = withContext(Dispatchers.IO) {
        waqfaDao.updateActiveBudgetState(sessionId, remainingActiveMs, pausedAtTrustedMs, plannedEndAtTrustedMs)
    }

    suspend fun updateSessionExtended(
        sessionId: Long,
        newPlannedEndMs: Long,
        newDurationMinutes: Int,
        newRemainingActiveMs: Long
    ): Unit = withContext(Dispatchers.IO) {
        waqfaDao.updateExtensionState(sessionId, newPlannedEndMs, newDurationMinutes, newRemainingActiveMs, 1)
    }

    suspend fun endActiveSessionForPackage(
        packageName: String,
        endAction: String
    ): Unit = withContext(Dispatchers.IO) {
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(context)
        waqfaDao.markActiveSessionsCompletedForPackage(packageName, nowTrusted, endAction)
        Timber.tag(TAG).i("Ended active Waqfa sessions for %s with action: %s", packageName, endAction)
    }

    suspend fun getActiveSession(packageName: String): WaqfaSession? = withContext(Dispatchers.IO) {
        waqfaDao.getActiveSession(packageName)?.toDecryptedDomain()
    }

    fun getActiveSessionBlocking(packageName: String): WaqfaSession? {
        return waqfaDao.getActiveSessionBlocking(packageName)?.toDecryptedDomain()
    }

    suspend fun getAllActiveSessions(): List<WaqfaSession> = withContext(Dispatchers.IO) {
        waqfaDao.getAllActiveSessions().map { it.toDecryptedDomain() }
    }

    fun getAllActiveSessionsBlocking(): List<WaqfaSession> {
        return waqfaDao.getAllActiveSessionsBlocking().map { it.toDecryptedDomain() }
    }

    suspend fun endAllActiveSessions(endAction: String): Unit = withContext(Dispatchers.IO) {
        val nowTrusted = TrustedTimeProvider.currentTimeMillis(context)
        waqfaDao.markAllActiveSessionsCompleted(nowTrusted, endAction)
    }

    fun getRecentSessions(limit: Int = 50): Flow<List<WaqfaSession>> {
        return waqfaDao.getRecentSessions(limit).map { list ->
            list.map { it.toDecryptedDomain() }
        }
    }

    private fun WaqfaSessionEntity.toDecryptedDomain(): WaqfaSession {
        val decryptedReason = SensitiveTextFieldCipher.decryptNullable(context, reasonOrFeeling)
            ?.takeIf { it.isNotBlank() }
        return copy(reasonOrFeeling = decryptedReason).toDomain()
    }

    companion object {
        private const val TAG = "AntiPorn_WaqfaRepo"

        @Volatile
        private var instance: WaqfaRepository? = null

        fun getInstance(context: Context): WaqfaRepository {
            return instance ?: synchronized(this) {
                instance ?: run {
                    val db = HisnRoomDatabase.getInstance(context)
                    WaqfaRepository(db.waqfaDao(), context.applicationContext).also { instance = it }
                }
            }
        }
    }
}
