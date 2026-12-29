package com.drmohammed.antiporn.ui.crash

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.MainActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.ActivityCrashRecoveryBinding
import com.drmohammed.antiporn.telemetry.CrashLoopGuard
import com.drmohammed.antiporn.telemetry.IsolatedCrashReportBuilder
import com.drmohammed.antiporn.telemetry.TelemetryCloudUploader
import com.drmohammed.antiporn.telemetry.TelemetryExportHandler
import com.drmohammed.antiporn.ui.settings.DiagnosticNoteDialogHelper
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Isolated Emergency Crash Recovery UI running in `:crash_reporter`.
 * Zero Koin, Room, Firebase, or automatic network calls. All actions are 100% user-initiated.
 */
class CrashRecoveryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCrashRecoveryBinding
    private var cachedReportText: String? = null
    private var isActionInFlight: Boolean = false
    private var noteDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityCrashRecoveryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.scrollCrashRecoveryRoot) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            WindowInsetsCompat.CONSUMED
        }

        binding.btnUploadDeveloper.setOnClickListener { handleManualUpload() }
        binding.btnShareLogs.setOnClickListener { handleShareReport() }
        binding.btnPreviewLogs.setOnClickListener { handlePreviewReport() }
        binding.btnOpenTelegramChannel.setOnClickListener { handleOpenTelegramChannel() }
        binding.btnClearCacheRetry.setOnClickListener { handleClearCacheAndRetry() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        cachedReportText = null
    }

    private suspend fun loadOrBuildReport(): String {
        cachedReportText?.let { return it }
        val reason = intent?.getStringExtra(EXTRA_CRASH_REASON) ?: "unknown"
        val attempts = intent?.getIntExtra(EXTRA_CRASH_ATTEMPTS, 0) ?: 0
        val built = withContext(Dispatchers.IO) {
            IsolatedCrashReportBuilder.buildRedactedReport(
                context = applicationContext,
                recoveryReason = reason,
                crashLoopAttempts = attempts
            )
        }
        cachedReportText = built
        return built
    }

    private fun handleManualUpload() {
        if (isActionInFlight || noteDialog?.isShowing == true || isFinishing || isDestroyed) return
        noteDialog = DiagnosticNoteDialogHelper.show(
            context = this,
            onSend = { note ->
                noteDialog = null
                startManualUpload(note)
            },
            onCancel = {
                noteDialog = null
            }
        )
    }

    private fun startManualUpload(userNote: String?) {
        if (isActionInFlight) return
        isActionInFlight = true
        binding.btnUploadDeveloper.isEnabled = false
        binding.btnClearCacheRetry.isEnabled = false
        lifecycleScope.launch {
            if (isFinishing || isDestroyed) {
                isActionInFlight = false
                binding.btnUploadDeveloper.isEnabled = true
                binding.btnClearCacheRetry.isEnabled = true
                return@launch
            }
            val progressDialog: AlertDialog = MaterialAlertDialogBuilder(this@CrashRecoveryActivity)
                .setMessage(R.string.diag_send_developer_uploading)
                .setCancelable(false)
                .create()
            progressDialog.show()

            try {
                val report = loadOrBuildReport()
                val result = TelemetryCloudUploader.uploadRawReport(
                    context = applicationContext,
                    rawReport = report,
                    trigger = TelemetryCloudUploader.UploadTrigger.CRASH_RECOVERY,
                    userNote = userNote
                )
                if (progressDialog.isShowing) runCatching { progressDialog.dismiss() }
                if (isFinishing || isDestroyed) return@launch

                result.onSuccess { success ->
                    showUploadSuccessDialog(success.referenceCode)
                }.onFailure { error ->
                    val reason = (error as? TelemetryCloudUploader.TelemetryUploadException)?.userReason
                        ?: error.javaClass.simpleName.ifBlank { "Error" }
                    Toast.makeText(
                        this@CrashRecoveryActivity,
                        "${getString(R.string.diag_send_developer_failed)} ($reason)",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                if (progressDialog.isShowing) runCatching { progressDialog.dismiss() }
                isActionInFlight = false
                if (!isFinishing && !isDestroyed) {
                    binding.btnUploadDeveloper.isEnabled = true
                    binding.btnClearCacheRetry.isEnabled = true
                }
            }
        }
    }

    private fun showUploadSuccessDialog(referenceCode: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.diag_send_developer_success_title)
            .setMessage(getString(R.string.diag_send_developer_success_message, referenceCode))
            .setPositiveButton(R.string.diag_send_developer_copy_code) { _, _ ->
                copyTextToClipboard("Reference Code", referenceCode)
                Toast.makeText(this, referenceCode, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    private fun handleShareReport() {
        lifecycleScope.launch {
            val report = loadOrBuildReport()
            val shareIntent = withContext(Dispatchers.IO) {
                runCatching {
                    val file = TelemetryExportHandler.exportReportToFile(applicationContext, report)
                    TelemetryExportHandler.createShareFileIntent(applicationContext, file)
                }.getOrNull()
            }
            if (isFinishing || isDestroyed) return@launch
            if (shareIntent != null) {
                runCatching { startActivity(shareIntent) }.onFailure {
                    TelemetryExportHandler.copyReportToClipboard(applicationContext, report)
                    Toast.makeText(
                        this@CrashRecoveryActivity,
                        R.string.crash_recovery_share_failed_toast,
                        Toast.LENGTH_LONG
                    ).show()
                }
            } else {
                TelemetryExportHandler.copyReportToClipboard(applicationContext, report)
                Toast.makeText(
                    this@CrashRecoveryActivity,
                    R.string.crash_recovery_share_failed_toast,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun handlePreviewReport() {
        lifecycleScope.launch {
            val report = loadOrBuildReport()
            if (isFinishing || isDestroyed) return@launch
            val paddingPx = (16 * resources.displayMetrics.density).toInt()
            val textView = TextView(this@CrashRecoveryActivity).apply {
                text = report
                typeface = Typeface.MONOSPACE
                textSize = 11f
                setTextIsSelectable(true)
                setPadding(paddingPx, paddingPx, paddingPx, paddingPx)
            }
            val scrollView = ScrollView(this@CrashRecoveryActivity).apply {
                addView(textView)
            }
            MaterialAlertDialogBuilder(this@CrashRecoveryActivity)
                .setTitle(R.string.crash_recovery_preview_title)
                .setView(scrollView)
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(R.string.crash_recovery_btn_copy) { _, _ ->
                    TelemetryExportHandler.copyReportToClipboard(applicationContext, report)
                    Toast.makeText(
                        this@CrashRecoveryActivity,
                        R.string.crash_recovery_copied_toast,
                        Toast.LENGTH_SHORT
                    ).show()
                }
                .show()
        }
    }

    private fun handleOpenTelegramChannel() {
        val uri = Uri.parse(HISN_TELEGRAM_CHANNEL_URL)
        val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = runCatching {
            startActivity(viewIntent)
            true
        }.getOrDefault(false)

        if (!launched) {
            copyTextToClipboard("Hisn Telegram Channel", HISN_TELEGRAM_CHANNEL_URL)
            Toast.makeText(
                this,
                R.string.crash_recovery_telegram_fallback_toast,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun handleClearCacheAndRetry() {
        if (isActionInFlight) return
        isActionInFlight = true
        binding.btnUploadDeveloper.isEnabled = false
        binding.btnClearCacheRetry.isEnabled = false
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    deleteDirectoryContents(applicationContext.cacheDir)
                    CrashLoopGuard.markStartupHealthy(applicationContext.filesDir)
                }
                if (isFinishing || isDestroyed) return@launch
                Toast.makeText(
                    this@CrashRecoveryActivity,
                    R.string.crash_recovery_cache_cleared_toast,
                    Toast.LENGTH_SHORT
                ).show()
                val restartIntent = Intent(this@CrashRecoveryActivity, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
                startActivity(restartIntent)
                finish()
            } finally {
                isActionInFlight = false
                if (!isFinishing && !isDestroyed) {
                    binding.btnUploadDeveloper.isEnabled = true
                    binding.btnClearCacheRetry.isEnabled = true
                }
            }
        }
    }

    private fun deleteDirectoryContents(dir: File?) {
        if (dir == null || !dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { child ->
            runCatching { child.deleteRecursively() }
        }
    }

    private fun copyTextToClipboard(label: String, text: String) {
        runCatching {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
        }
    }

    override fun onDestroy() {
        noteDialog?.dismiss()
        noteDialog = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_CRASH_REASON = "extra_crash_reason"
        const val EXTRA_CRASH_ATTEMPTS = "extra_crash_attempts"
        const val HISN_TELEGRAM_CHANNEL_URL = "https://t.me/hisn_org"
    }
}
