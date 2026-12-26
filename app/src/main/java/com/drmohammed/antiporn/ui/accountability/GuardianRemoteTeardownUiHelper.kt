package com.drmohammed.antiporn.ui.accountability

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.core.model.DevicePolicyBundle
import com.drmohammed.antiporn.data.local.db.HisnRoomDatabase
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.drmohammed.antiporn.data.repository.completeGuardianSideTeardownCleanup
import com.drmohammed.antiporn.data.repository.isPendingGuardianTeardown
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Shared coordinator for Guardian-authorized remote Device Owner teardown
 * resume completion sync.
 */
class GuardianRemoteTeardownUiHelper {

    fun syncRemoteCompletionStateOnResume(
        activity: AppCompatActivity,
        wardId: String,
        wardName: String,
        onCompleted: () -> Unit
    ) {
        if (wardId.isBlank() || activity.isFinishing || activity.isDestroyed) return
        val appContext = activity.applicationContext
        val accountRepo = AccountabilityRepository.getInstance(appContext)
        activity.lifecycleScope.launch(Dispatchers.IO) {
            var completed = false
            try {
                val partnerDao = HisnRoomDatabase.getInstance(appContext).partnerDao()
                val partner = partnerDao.getPartnerByIdAndRole(wardId, PartnerEntity.ROLE_WARD)
                if (partner == null && !accountRepo.isPendingGuardianTeardown(wardId)) {
                    completed = true
                } else {
                    val snapshot = try {
                        FirebaseFirestore.getInstance()
                            .collection("policies")
                            .document(wardId)
                            .get()
                            .await()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        if (e is FirebaseFirestoreException &&
                            e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED &&
                            FirebaseAuth.getInstance().currentUser != null &&
                            (accountRepo.isPendingGuardianTeardown(wardId) || partner == null)
                        ) {
                            accountRepo.completeGuardianSideTeardownCleanup(wardId, wardName)
                            completed = true
                            null
                        } else {
                            throw e
                        }
                    }
                    if (!completed && snapshot != null && snapshot.exists() && snapshot.data != null) {
                        val policy = DevicePolicyBundle.fromMap(snapshot.data ?: emptyMap())
                        if (policy.deactivationStatus == DevicePolicyBundle.DEACTIVATION_STATUS_COMPLETED &&
                            (accountRepo.isPendingGuardianTeardown(wardId) || !policy.isSupervised)
                        ) {
                            accountRepo.completeGuardianSideTeardownCleanup(wardId, wardName)
                            completed = true
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).d(e, "Resume teardown completion check skipped")
            }
            if (completed) {
                withContext(Dispatchers.Main) {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        onCompleted()
                    }
                }
            }
        }
    }

    fun dismiss() {
        // DialogFragment lifecycle is managed by FragmentManager across rotation
    }

    companion object {
        private const val TAG = "GuardianTeardownUi"
    }
}
