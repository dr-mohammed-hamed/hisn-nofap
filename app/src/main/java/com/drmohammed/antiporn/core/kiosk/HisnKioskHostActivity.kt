package com.drmohammed.antiporn.core.kiosk

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityHisnKioskHostBinding
import com.drmohammed.antiporn.fortress.engine.FortressSessionController
import com.drmohammed.antiporn.notification.router.NotificationActionRouter
import com.drmohammed.antiporn.ui.accountability.AppIconResolver
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Calm, dignified Device Owner Kiosk (LockTask) host activity with live countdown,
 * emergency dialer access, and a mini-launcher for allowed apps.
 */
class HisnKioskHostActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHisnKioskHostBinding
    private lateinit var appsAdapter: KioskAllowedAppsAdapter
    private var isFinishingSafely = false
    private var isExiting = false
    private var lastLoadedPackages: Set<String>? = null
    private var appLabelJob: kotlinx.coroutines.Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityHisnKioskHostBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyInsets()
        setupBackProtection()
        setupAppsGrid()
        setupButtons()

        val initialConfig = HisnKioskController.getActiveConfig(this)
        if (initialConfig == null) {
            safeStopLockTaskAndFinish()
            return
        }
        bindConfig(initialConfig)
        observeKioskState()
    }

    override fun onResume() {
        super.onResume()
        if (isFinishingSafely || isFinishing || isDestroyed) return
        val config = HisnKioskController.getActiveConfig(this)
        if (config == null) {
            safeStopLockTaskAndFinish()
            return
        }
        if (isConfigExpired(config)) {
            verifyAndMaybeExitExpired(config)
            return
        }
        bindConfig(config)
        ensureLockTaskStarted()
    }

    override fun onDestroy() {
        appLabelJob?.cancel()
        appLabelJob = null
        super.onDestroy()
    }

    private fun ensureLockTaskStarted() {
        if (KioskLockTaskGateway.isInLockTaskMode(this)) return
        val started = runCatching {
            startLockTask()
            true
        }.onFailure { error ->
            Timber.tag(TAG).w(error, "startLockTask failed; scheduling single retry")
        }.getOrDefault(false)
        if (!started) {
            binding.root.post {
                if (isFinishingSafely || isFinishing || isDestroyed) return@post
                if (KioskLockTaskGateway.isInLockTaskMode(this)) return@post
                runCatching { startLockTask() }
                    .onFailure { error ->
                        Timber.tag(TAG).e(error, "startLockTask retry failed")
                        Toast.makeText(
                            this,
                            R.string.kiosk_toast_lock_task_failed,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
            }
        }
    }

    private fun applyInsets() {
        val basePadStart = binding.root.paddingStart
        val basePadTop = binding.root.paddingTop
        val basePadEnd = binding.root.paddingEnd
        val basePadBottom = binding.root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPaddingRelative(
                basePadStart + bars.left,
                basePadTop + bars.top,
                basePadEnd + bars.right,
                basePadBottom + bars.bottom
            )
            insets
        }
    }

    private fun setupBackProtection() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (HisnKioskController.getActiveConfig(this@HisnKioskHostActivity) == null) {
                        safeStopLockTaskAndFinish()
                    }
                }
            }
        )
    }

    private fun setupAppsGrid() {
        appsAdapter = KioskAllowedAppsAdapter { pkg ->
            val launched = runCatching {
                val launchIntent = packageManager.getLaunchIntentForPackage(pkg) ?: return@runCatching false
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launchIntent)
                true
            }.onFailure { error ->
                Timber.tag(TAG).w(error, "Failed launching allowed kiosk app: %s", pkg)
            }.getOrDefault(false)
            if (!launched && !isFinishing && !isDestroyed) {
                Toast.makeText(this, R.string.kiosk_toast_app_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
        binding.rvKioskAllowedApps.apply {
            layoutManager = GridLayoutManager(this@HisnKioskHostActivity, 4)
            adapter = appsAdapter
        }
    }

    private fun setupButtons() {
        binding.btnKioskEmergencyCall.setOnClickListener {
            val launched = launchEmergencyDialer()
            if (!launched && !isFinishing && !isDestroyed) {
                Toast.makeText(this, R.string.kiosk_toast_dialer_unavailable, Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnKioskEarlyUnlock.setOnClickListener {
            runCatching {
                val intent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(
                        NotificationActionRouter.EXTRA_NAVIGATE_TAB,
                        NotificationActionRouter.TAB_SELF_CONTROL
                    )
                }
                startActivity(intent)
            }.onFailure { error ->
                Timber.tag(TAG).w(error, "Failed opening MainActivity for early unlock")
            }
        }
    }

    private fun launchEmergencyDialer(): Boolean {
        return runCatching {
            val dialIntent = Intent(Intent.ACTION_DIAL).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(dialIntent)
            true
        }.onFailure { error ->
            Timber.tag(TAG).w(error, "Failed launching emergency dialer")
        }.getOrDefault(false)
    }

    private fun observeKioskState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    HisnKioskController.activeConfigFlow.collect { config ->
                        if (config == null) {
                            if (HisnKioskController.getActiveConfig(applicationContext) == null) {
                                safeStopLockTaskAndFinish()
                            }
                        } else {
                            bindConfig(config)
                        }
                    }
                }

                launch {
                    while (isActive) {
                        val config = HisnKioskController.getActiveConfig(applicationContext)
                        if (config == null) {
                            safeStopLockTaskAndFinish()
                            break
                        }
                        val remainingMs = computeRemainingMs(config)
                        binding.tvKioskCountdown.text = formatRemaining(remainingMs)
                        if (config.endElapsedMs > 0L && remainingMs <= 0L) {
                            verifyAndMaybeExitExpired(config)
                            break
                        }
                        delay(1_000L)
                    }
                }
            }
        }
    }

    private fun verifyAndMaybeExitExpired(config: KioskConfig) {
        if (isExiting || isFinishingSafely) return
        isExiting = true
        val app = applicationContext
        lifecycleScope.launch {
            val shouldExit = withContext(Dispatchers.IO + NonCancellable) {
                if (config.ownerTag == KioskConfig.OWNER_FORTRESS) {
                    val active = FortressSessionController.getActiveSession(app)
                    if (active != null && active.fortressId == config.sessionId && active.remainingMs > 0L) {
                        HisnKioskController.updateActiveTiming(
                            context = app,
                            ownerTag = KioskConfig.OWNER_FORTRESS,
                            sessionId = active.fortressId,
                            endElapsedMs = active.endElapsedMs,
                            endWallMs = active.endWallMs
                        )
                        return@withContext false
                    }
                }
                HisnKioskController.exitKiosk(
                    context = app,
                    reason = "timer_expired",
                    ownerTagFilter = config.ownerTag,
                    clearIfOrphaned = true
                )
                true
            }
            if (isFinishing || isDestroyed) return@launch
            if (shouldExit) {
                safeStopLockTaskAndFinish()
            } else {
                isExiting = false
                HisnKioskController.getActiveConfig(this@HisnKioskHostActivity)?.let {
                    bindConfig(it)
                    ensureLockTaskStarted()
                }
            }
        }
    }

    private fun bindConfig(config: KioskConfig) {
        binding.tvKioskTitle.text = config.title.ifBlank {
            getString(R.string.kiosk_badge_full_power)
        }
        binding.tvKioskCountdown.text = formatRemaining(computeRemainingMs(config))
        binding.btnKioskEarlyUnlock.isVisible = config.canEarlyExit
        binding.btnKioskEmergencyCall.isVisible = config.allowEmergencyDialer

        val filteredPackages = config.allowedPackages
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != packageName }
            .toSet()

        if (filteredPackages == lastLoadedPackages) return
        lastLoadedPackages = filteredPackages

        if (filteredPackages.isEmpty()) {
            appLabelJob?.cancel()
            binding.layoutKioskAllowedAppsSection.visibility = View.GONE
            binding.spacerKioskWhenNoApps.visibility = View.VISIBLE
            appsAdapter.submitList(emptyList())
            return
        }

        val pm = packageManager
        appLabelJob?.cancel()
        appLabelJob = lifecycleScope.launch {
            val resolvedItems = withContext(Dispatchers.IO) {
                filteredPackages
                    .filter { pkg -> pm.getLaunchIntentForPackage(pkg) != null }
                    .map { pkg -> KioskAppItem(packageName = pkg, label = resolveAppLabel(pkg)) }
                    .sortedBy { it.label.lowercase(Locale.ROOT) }
            }
            if (isFinishing || isDestroyed || isFinishingSafely) return@launch
            val hasApps = resolvedItems.isNotEmpty()
            binding.layoutKioskAllowedAppsSection.visibility = if (hasApps) View.VISIBLE else View.GONE
            binding.spacerKioskWhenNoApps.visibility = if (hasApps) View.GONE else View.VISIBLE
            appsAdapter.submitList(resolvedItems)
        }
    }

    private fun resolveAppLabel(pkg: String): String {
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString().trim()
                .ifEmpty { pkg.substringAfterLast('.') }
        } catch (_: PackageManager.NameNotFoundException) {
            pkg.substringAfterLast('.')
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "Unexpected error resolving kiosk app label for %s", pkg)
            pkg.substringAfterLast('.')
        }
    }

    private fun isConfigExpired(config: KioskConfig): Boolean {
        return config.endElapsedMs > 0L && SystemClock.elapsedRealtime() >= config.endElapsedMs
    }

    private fun computeRemainingMs(config: KioskConfig): Long {
        return if (config.endElapsedMs > 0L) {
            (config.endElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        } else {
            0L
        }
    }

    private fun formatRemaining(remainingMs: Long): String {
        val totalSeconds = (remainingMs / 1_000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    private fun safeStopLockTaskAndFinish() {
        if (isFinishingSafely) return
        isFinishingSafely = true
        runCatching {
            if (KioskLockTaskGateway.isInLockTaskMode(this)) {
                stopLockTask()
            }
        }.onFailure { error ->
            Timber.tag(TAG).w(error, "stopLockTask failed while finishing host activity")
        }
        finish()
    }

    private data class KioskAppItem(
        val packageName: String,
        val label: String
    )

    private class KioskAllowedAppsAdapter(
        private val onAppClicked: (String) -> Unit
    ) : ListAdapter<KioskAppItem, KioskAllowedAppsAdapter.ViewHolder>(DIFF_CALLBACK) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_kiosk_allowed_app, parent, false)
            return ViewHolder(view, onAppClicked)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(getItem(position))
        }

        override fun onViewRecycled(holder: ViewHolder) {
            super.onViewRecycled(holder)
            AppIconResolver.cancelLoad(holder.iconView)
        }

        class ViewHolder(
            itemView: View,
            private val onAppClicked: (String) -> Unit
        ) : RecyclerView.ViewHolder(itemView) {
            val iconView: ImageView = itemView.findViewById(R.id.ivKioskAppIcon)
            private val labelView: TextView = itemView.findViewById(R.id.tvKioskAppLabel)

            fun bind(item: KioskAppItem) {
                labelView.text = item.label
                AppIconResolver.loadIcon(
                    imageView = iconView,
                    packageName = item.packageName,
                    appName = item.label,
                    isLocalMode = true
                )
                itemView.setOnClickListener { onAppClicked(item.packageName) }
            }
        }

        companion object {
            private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<KioskAppItem>() {
                override fun areItemsTheSame(oldItem: KioskAppItem, newItem: KioskAppItem): Boolean =
                    oldItem.packageName == newItem.packageName

                override fun areContentsTheSame(oldItem: KioskAppItem, newItem: KioskAppItem): Boolean =
                    oldItem == newItem
            }
        }
    }

    companion object {
        private const val TAG = "AntiPorn_KioskHost"
    }
}
