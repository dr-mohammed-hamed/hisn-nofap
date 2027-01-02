package com.drmohammed.antiporn.ui.settings

import android.content.Context
import android.content.DialogInterface
import android.text.InputFilter
import android.view.LayoutInflater
import androidx.appcompat.app.AlertDialog
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.DialogDiagnosticNoteBinding
import com.drmohammed.antiporn.telemetry.TelemetryUserNoteFormatter
import com.drmohammed.antiporn.ui.common.HisnEditableDialogGuard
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
        onCancel: (() -> Unit)? = null,
        prefillNote: String? = null
    ): AlertDialog {
        val binding = DialogDiagnosticNoteBinding.inflate(LayoutInflater.from(context))
        binding.etDiagnosticNote.filters = arrayOf(
            InputFilter.LengthFilter(TelemetryUserNoteFormatter.MAX_USER_NOTE_CHARS)
        )
        val trimmedPrefill = prefillNote?.trim().orEmpty()
        val initialText = if (trimmedPrefill.isNotEmpty()) {
            trimmedPrefill.take(TelemetryUserNoteFormatter.MAX_USER_NOTE_CHARS).also { safePrefill ->
                binding.etDiagnosticNote.setText(safePrefill)
                binding.etDiagnosticNote.setSelection(safePrefill.length)
            }
        } else {
            ""
        }

        var handled = false
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.diag_note_dialog_title)
            .setView(binding.root)
            .setPositiveButton(R.string.diag_note_dialog_send, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setOnCancelListener {
                if (!handled) {
                    handled = true
                    onCancel?.invoke()
                }
            }
            .create()

        val guard = HisnEditableDialogGuard(
            context = context,
            dialog = dialog,
            isDirty = {
                val current = binding.etDiagnosticNote.text?.toString().orEmpty()
                !handled && current != initialText && (current.isNotBlank() || initialText.isNotEmpty())
            },
            onConfirmDiscard = {
                if (!handled) {
                    handled = true
                    onCancel?.invoke()
                }
            }
        ).also { it.attach() }

        dialog.setOnDismissListener { guard.detach() }
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                if (!handled) {
                    handled = true
                    val note = binding.etDiagnosticNote.text?.toString()
                    guard.allowImmediateDismiss()
                    dialog.dismiss()
                    onSend(note)
                }
            }
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener {
                guard.requestCancel()
            }
        }
        dialog.show()
        return dialog
    }
}
