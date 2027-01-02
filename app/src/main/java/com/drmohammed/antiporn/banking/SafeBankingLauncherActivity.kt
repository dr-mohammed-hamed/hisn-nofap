package com.drmohammed.antiporn.banking

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import java.util.concurrent.atomic.AtomicBoolean
import timber.log.Timber

/**
 * نشاط وسيط شفاف لتشغيل تطبيق البنك بأمان وبدون وميض أو واجهة مستخدم.
 * يتم استدعاؤه من اختصار سطح المكتب أو ودجت التطبيق، فيقوم بتفعيل التخفي،
 * إطلاق تطبيق البنك المعتمد مع مهلة تسكين غير متزامنة، ثم إنهاء نفسه فوراً.
 */
class SafeBankingLauncherActivity : Activity() {

    private val finishedOnce = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val finishTimeoutRunnable = Runnable { finishSafelyOnce() }
    @Volatile
    private var activeRestoreSeq: Long = 0L
    @Volatile
    private var isRestoreInFlight: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!handleLauncherIntent(intent)) {
            finishSafelyOnce()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (!isAuthorizedIntent(applicationContext, intent)) {
            Timber.tag(TAG).w("Ignoring unauthorized onNewIntent (restoreInFlight=%b)", isRestoreInFlight)
            if (shouldFinishOnUnauthorizedNewIntent(isRestoreInFlight)) {
                finishSafelyOnce()
            }
            return
        }
        setIntent(intent)
        if (!handleLauncherIntent(intent)) {
            finishSafelyOnce()
        }
    }

    override fun onDestroy() {
        isRestoreInFlight = false
        activeRestoreSeq++
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /**
     * Returns `true` when finishing is deferred asynchronously (valid post-banking A11y restore).
     */
    private fun handleLauncherIntent(intent: Intent?): Boolean {
        if (intent?.action == BankingCloakManager.ACTION_OPEN_A11Y_AFTER_BANKING) {
            val token = intent.getStringExtra(BankingShortcutHelper.EXTRA_LAUNCH_TOKEN)
            if (!BankingShortcutHelper.isValidLaunchToken(applicationContext, token)) {
                Timber.tag(TAG).e("Unauthorized a11y restore attempt: invalid or missing security token")
                return false
            }
            Timber.tag(TAG).i("Handling direct notification tap to restore Accessibility after banking")
            val seq = ++activeRestoreSeq
            isRestoreInFlight = true
            mainHandler.removeCallbacks(finishTimeoutRunnable)
            mainHandler.postDelayed(finishTimeoutRunnable, A11Y_RESTORE_FINISH_TIMEOUT_MS)
            return try {
                BankingCloakManager.handleOpenAccessibilityAfterBanking(
                    context = this,
                    onComplete = { postFinishIfCurrentOnMain(seq) }
                )
                true
            } catch (e: Exception) {
                isRestoreInFlight = false
                Timber.tag(TAG).e(e, "Failed handling post-banking a11y restore")
                false
            }
        }

        // Invalidate any in-flight restore callback if an authorized non-restore intent arrives via onNewIntent
        isRestoreInFlight = false
        activeRestoreSeq++
        mainHandler.removeCallbacks(finishTimeoutRunnable)

        if (intent?.action == Intent.ACTION_VIEW || intent?.action == Intent.ACTION_MAIN) {
            val targetPackage = resolveAuthorizedTargetPackage(applicationContext, intent)
            if (targetPackage == null) {
                val rawPkg = intent.getStringExtra(EXTRA_PACKAGE_NAME)
                Timber.tag(TAG).e(
                    "Unauthorized launcher attempt rejected (fail-closed): missing/invalid security token or non-whitelisted package=%s",
                    rawPkg
                )
                return false
            }

            val now = SystemClock.elapsedRealtime()
            if (shouldDebounceAuthorizedLaunch(now, lastLaunchTimeMs)) {
                Timber.tag(TAG).d("Ignoring rapid duplicate launcher attempt within debounce window")
                return false
            }
            lastLaunchTimeMs = now

            // نمرر applicationContext مع مهلة تسكين 250ms لضمان اكتمال فصل الخدمة في النظام
            BankingCloakManager.launchSafely(
                context = applicationContext,
                targetPackage = targetPackage,
                settlingDelayMs = BankingCloakManager.DEFAULT_SETTLING_DELAY_MS
            )
        }
        return false
    }

    private fun postFinishIfCurrentOnMain(seq: Long) {
        mainHandler.post {
            if (seq == activeRestoreSeq) {
                isRestoreInFlight = false
                finishSafelyOnce()
            }
        }
    }

    private fun finishSafelyOnce() {
        isRestoreInFlight = false
        mainHandler.removeCallbacks(finishTimeoutRunnable)
        if (finishedOnce.compareAndSet(false, true) && !isFinishing && !isDestroyed) {
            finish()
            applyZeroTransition()
        }
    }

    private fun applyZeroTransition() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private const val TAG = "AntiPorn_SafeBankLaunch"
        const val EXTRA_PACKAGE_NAME = "com.drmohammed.antiporn.extra.BANKING_PACKAGE"
        private const val DEBOUNCE_WINDOW_MS = 1000L
        private const val A11Y_RESTORE_FINISH_TIMEOUT_MS = 3_000L
        @Volatile
        private var lastLaunchTimeMs = 0L

        @VisibleForTesting
        internal fun shouldFinishOnUnauthorizedNewIntent(isRestoreInFlight: Boolean): Boolean =
            !isRestoreInFlight

        @VisibleForTesting
        internal fun shouldDebounceAuthorizedLaunch(nowMs: Long, lastLaunchMs: Long): Boolean =
            (nowMs - lastLaunchMs) < DEBOUNCE_WINDOW_MS

        /**
         * Fail-closed authorization check for any incoming launcher or restore intent.
         */
        @VisibleForTesting
        internal fun isAuthorizedIntent(context: Context, intent: Intent?): Boolean {
            if (intent == null) return false
            return when (intent.action) {
                BankingCloakManager.ACTION_OPEN_A11Y_AFTER_BANKING -> {
                    val token = intent.getStringExtra(BankingShortcutHelper.EXTRA_LAUNCH_TOKEN)
                    BankingShortcutHelper.isValidLaunchToken(context, token)
                }
                Intent.ACTION_VIEW, Intent.ACTION_MAIN -> resolveAuthorizedTargetPackage(context, intent) != null
                else -> false
            }
        }

        /**
         * Fail-closed authorization check for banking launcher intents.
         * Requires a valid per-install launch token AND a non-blank whitelisted banking package.
         */
        @VisibleForTesting
        internal fun resolveAuthorizedTargetPackage(context: Context, intent: Intent?): String? {
            if (intent == null) return null
            if (intent.action != Intent.ACTION_VIEW && intent.action != Intent.ACTION_MAIN) return null
            val targetPackage = intent.getStringExtra(EXTRA_PACKAGE_NAME)
            val token = intent.getStringExtra(BankingShortcutHelper.EXTRA_LAUNCH_TOKEN)
            val isValidToken = BankingShortcutHelper.isValidLaunchToken(context, token)
            if (!isValidToken || targetPackage.isNullOrBlank() || !BankingAppRegistry.isAllowed(targetPackage)) {
                return null
            }
            return targetPackage
        }
    }
}
