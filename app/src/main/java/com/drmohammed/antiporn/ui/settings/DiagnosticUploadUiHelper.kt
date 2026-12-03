package com.drmohammed.antiporn.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.telemetry.TelemetryCloudUploader
import com.drmohammed.antiporn.telemetry.TelemetryCloudUploader.UploadTrigger
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import timber.log.Timber

/**
 * Shared UI helper for uploading diagnostic reports directly to the developer
 * and presenting the resulting reference code dialog.
 */
object DiagnosticUploadUiHelper {

    suspend fun uploadWithUi(
        context: Context,
        isStillAlive: () -> Boolean
    ) {
        if (!isStillAlive()) return

        val progressDialog: AlertDialog = MaterialAlertDialogBuilder(context)
            .setMessage(R.string.diag_send_developer_uploading)
            .setCancelable(false)
            .create()
        progressDialog.show()

        try {
            val result = TelemetryCloudUploader.uploadCurrentReport(
                context = context.applicationContext,
                trigger = UploadTrigger.MANUAL
            )
            if (progressDialog.isShowing) {
                runCatching { progressDialog.dismiss() }
            }
            if (!isStillAlive()) return

            result.onSuccess { success ->
                if (isStillAlive()) {
                    showSuccessDialog(context, success.referenceCode)
                }
            }.onFailure { error ->
                Timber.w(error, "Manual diagnostic upload failed")
                val reason = (error as? TelemetryCloudUploader.TelemetryUploadException)?.userReason
                    ?: error.javaClass.simpleName.ifBlank { "Error" }
                Toast.makeText(
                    context,
                    "${context.getString(R.string.diag_send_developer_failed)} ($reason)",
                    Toast.LENGTH_LONG
                ).show()
            }
        } finally {
            if (progressDialog.isShowing) {
                runCatching { progressDialog.dismiss() }
            }
        }
    }

    private fun showSuccessDialog(context: Context, referenceCode: String) {
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.diag_send_developer_success_title)
            .setMessage(context.getString(R.string.diag_send_developer_success_message, referenceCode))
            .setPositiveButton(R.string.diag_send_developer_copy_code) { _, _ ->
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("Reference Code", referenceCode))
                Toast.makeText(context, referenceCode, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }
}
