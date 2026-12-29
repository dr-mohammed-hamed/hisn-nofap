package com.drmohammed.antiporn.ui.settings

import android.content.Context
import android.text.InputFilter
import android.view.LayoutInflater
import androidx.appcompat.app.AlertDialog
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.DialogDiagnosticNoteBinding
import com.drmohammed.antiporn.telemetry.TelemetryUserNoteFormatter
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Isolated helper displaying the optional user note dialog prior to manual diagnostic uploads.
 * Must stay free of Koin, Room, Firebase, and BlackBoxRecorder dependencies so it is safe to
 * invoke from the `:crash_reporter` process (`CrashRecoveryActivity`).
 */
object DiagnosticNoteDialogHelper {

    fun show(
        context: Context,
        onSend: (userNote: String?) -> Unit,
        onCancel: (() -> Unit)? = null
    ): AlertDialog {
        val binding = DialogDiagnosticNoteBinding.inflate(LayoutInflater.from(context))
        binding.etDiagnosticNote.filters = arrayOf(
            InputFilter.LengthFilter(TelemetryUserNoteFormatter.MAX_USER_NOTE_CHARS)
        )

        var handled = false
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.diag_note_dialog_title)
            .setView(binding.root)
            .setPositiveButton(R.string.diag_note_dialog_send) { _, _ ->
                if (!handled) {
                    handled = true
                    onSend(binding.etDiagnosticNote.text?.toString())
                }
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                if (!handled) {
                    handled = true
                    onCancel?.invoke()
                }
            }
            .setOnCancelListener {
                if (!handled) {
                    handled = true
                    onCancel?.invoke()
                }
            }
            .create()
        dialog.show()
        return dialog
    }
}
