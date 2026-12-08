package com.drmohammed.antiporn.shields

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Translucent trampoline Activity launched by the pinned Galaxy Store home-screen shortcut.
 * Validates the launch token and enforces Curfew/Fortress/DPM checks off the main thread
 * before invoking [GalaxyStoreLauncher].
 */
class GalaxyStoreLauncherActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleLaunchIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    private fun handleLaunchIntent(launchIntent: Intent?) {
        val app = applicationContext
        val token = launchIntent?.getStringExtra(GalaxyStoreShortcutHelper.EXTRA_LAUNCH_TOKEN)
        if (!GalaxyStoreShortcutHelper.isValidLaunchToken(app, token)) {
            Timber.tag(TAG).e("Unauthorized Galaxy Store launcher attempt: invalid or missing security token")
            finish()
            applyZeroTransition()
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastLaunchTimeMs < DEBOUNCE_WINDOW_MS) {
            Timber.tag(TAG).d("Ignoring rapid duplicate Galaxy Store launcher attempt within debounce window")
            finish()
            applyZeroTransition()
            return
        }
        lastLaunchTimeMs = now

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val result = GalaxyStoreLauncher.launchNow(app)
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    when (result.outcome) {
                        GalaxyStoreLaunchOutcome.LAUNCHED -> Unit
                        GalaxyStoreLaunchOutcome.BLOCKED_BY_CURFEW ->
                            Toast.makeText(app, R.string.toast_galaxy_store_blocked_by_curfew, Toast.LENGTH_SHORT).show()
                        GalaxyStoreLaunchOutcome.NOT_INSTALLED ->
                            Toast.makeText(app, R.string.toast_galaxy_store_not_installed, Toast.LENGTH_SHORT).show()
                        GalaxyStoreLaunchOutcome.FAILED ->
                            Toast.makeText(app, R.string.toast_galaxy_store_launch_failed, Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed launching Galaxy Store from pinned shortcut")
                withContext(NonCancellable + Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(app, R.string.toast_galaxy_store_launch_failed, Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        finish()
                        applyZeroTransition()
                    }
                }
            }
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
        private const val TAG = "GalaxyStoreLauncherActivity"
        private const val DEBOUNCE_WINDOW_MS = 1000L

        @Volatile
        private var lastLaunchTimeMs = 0L
    }
}
