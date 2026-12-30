package com.drmohammed.antiporn.ui.control.qr

import android.content.ClipData
import android.content.ContentValues
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.print.PrintHelper
import com.drmohammed.antiporn.AntiPornApplication
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.locale.withAppLocale
import com.drmohammed.antiporn.databinding.DialogQrExportBinding
import com.drmohammed.antiporn.ui.common.ConfirmActionDialogFragment
import com.drmohammed.antiporn.ui.common.HisnFeedback
import com.drmohammed.antiporn.ui.common.HisnSheetDismissGuard
import com.drmohammed.antiporn.ui.common.HisnSheetDismissPolicy
import com.drmohammed.antiporn.ui.common.applyBottomSheetInsets
import com.drmohammed.antiporn.ui.common.configureLandscapeFriendlySheet
import com.drmohammed.antiporn.ui.common.showSafely
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * Modern Material Design 3 BottomSheet dialog displaying the generated Self-Control QR lock code.
 * Provides user actions to share (via FileProvider Intent), print (via PrintHelper),
 * and save as PNG to the device photo gallery (via MediaStore).
 */
class QrExportDialog : BottomSheetDialogFragment() {

    private var _binding: DialogQrExportBinding? = null
    private val binding get() = _binding ?: throw IllegalStateException("QrExportDialog binding accessed outside view lifecycle")
    private var resolvedBitmap: Bitmap? = null
    private var setupCompleted = false
    private var isEnablingQr = false
    private var dismissGuard: HisnSheetDismissGuard? = null

    private val isViewOnly: Boolean
        get() = arguments?.getBoolean(ARG_VIEW_ONLY, false) == true

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogQrExportBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        configureLandscapeFriendlySheet(enableImeResize = false)
        applyBottomSheetInsets(view, includeIme = false)

        dismissGuard = HisnSheetDismissGuard(
            fragment = this,
            policy = HisnSheetDismissPolicy.ACTIVE_FLOW,
            isDirty = { !isViewOnly && !setupCompleted && resolvedBitmap != null },
            isBusy = { isEnablingQr }
        ).also { it.attach() }

        binding.btnShareQr.isEnabled = false
        binding.btnPrintQr.isEnabled = false
        binding.btnSaveQrImage.isEnabled = false

        // Resolve and generate QR bitmap off the Main Thread
        viewLifecycleOwner.lifecycleScope.launch {
            val appCtx = context?.applicationContext ?: return@launch
            val bitmap = withContext(Dispatchers.Default) {
                val qrManager = SelfControlQrManager.getInstance(appCtx)
                val existing = qrManager.getExportableToken()
                if (existing == null && qrManager.hasToken()) {
                    return@withContext null
                }
                val token = existing ?: qrManager.generateAndSavePendingToken()
                qrManager.generateQrBitmap(token, 512)
            }
            if (!isAdded || _binding == null) return@launch
            if (bitmap == null) {
                showHostFeedback(
                    appCtx.withAppLocale().getString(R.string.qr_token_decrypt_failed),
                    HisnFeedback.Severity.ERROR
                )
                dismissGuard?.markCompletedAndDismiss()
                return@launch
            }
            resolvedBitmap = bitmap
            binding.ivExportQrCode.setImageBitmap(bitmap)
            binding.btnShareQr.isEnabled = true
            binding.btnPrintQr.isEnabled = true
            binding.btnSaveQrImage.isEnabled = true
            dismissGuard?.syncState()
        }

        binding.btnShareQr.setOnClickListener {
            resolvedBitmap?.let { shareQrCode(it) }
        }

        binding.btnPrintQr.setOnClickListener {
            resolvedBitmap?.let { printQrCode(it) }
        }

        binding.btnSaveQrImage.setOnClickListener {
            resolvedBitmap?.let { saveBitmapToGallery(it) }
        }

        binding.cbAcknowledgePossession.setOnCheckedChangeListener { _, isChecked ->
            binding.btnProceedTestScan.isEnabled = isChecked && !isEnablingQr
        }

        binding.btnProceedTestScan.setOnClickListener {
            if (isEnablingQr || setupCompleted) return@setOnClickListener
            val appCtx = context?.applicationContext ?: return@setOnClickListener
            isEnablingQr = true
            dismissGuard?.syncState()
            binding.btnProceedTestScan.isEnabled = false
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val (isDo, enabledOk) = withContext(Dispatchers.IO + NonCancellable) {
                        val deviceOwner = com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.isDeviceOwner(appCtx)
                        if (!deviceOwner) {
                            return@withContext false to false
                        }
                        val lockStore = org.koin.core.context.GlobalContext.getOrNull()
                            ?.getOrNull<com.drmohammed.antiporn.ui.control.gate.engine.SelfControlLockStore>()
                        val qrManager = SelfControlQrManager.getInstance(appCtx)
                        val ok = if (lockStore != null) {
                            if (!lockStore.isV3Authoritative()) {
                                lockStore.trySetLockEnabled(
                                    com.drmohammed.antiporn.ui.control.gate.model.SelfControlLockType.QR_CODE,
                                    true
                                )
                            } else {
                                true
                            }
                        } else {
                            qrManager.setQrLockEnabled(true)
                            true
                        }
                        if (ok) {
                            qrManager.markQrTokenReady()
                        }
                        true to ok
                    }
                    if (!isAdded) return@launch
                    if (!isDo || !enabledOk) {
                        if (_binding == null) return@launch
                        val host = activity
                        if (host != null) {
                            com.drmohammed.antiporn.ui.common.DeviceOwnerSaveGate.requireDeviceOwnerOrPrompt(host)
                        }
                        return@launch
                    }
                    setupCompleted = true
                    parentFragmentManager.setFragmentResult(
                        REQUEST_KEY_SETUP_COMPLETED,
                        Bundle().apply { putBoolean(RESULT_KEY_ENABLED, true) }
                    )
                    showHostFeedback(
                        appCtx.withAppLocale().getString(R.string.qr_wizard_test_success_toast),
                        HisnFeedback.Severity.SUCCESS
                    )
                    dismissGuard?.markCompletedAndDismiss()
                } finally {
                    if (!setupCompleted) {
                        isEnablingQr = false
                        dismissGuard?.syncState()
                        if (isAdded && _binding != null) {
                            binding.btnProceedTestScan.isEnabled = binding.cbAcknowledgePossession.isChecked
                        }
                    }
                }
            }
        }

        binding.btnCloseExportDialog.setOnClickListener {
            dismissGuard?.requestClose()
        }
    }

    private fun shareQrCode(bitmap: Bitmap) {
        val appCtx = context?.applicationContext ?: return
        binding.btnShareQr.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val chooser = withContext(Dispatchers.IO + NonCancellable) {
                    val cachePath = File(appCtx.cacheDir, "qr_exports").apply { mkdirs() }
                    val imageFile = File(cachePath, "AntiPorn_SelfControl_QR.png")
                    FileOutputStream(imageFile).use { out ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }

                    val authority = "${appCtx.packageName}.fileprovider"
                    val contentUri: Uri = FileProvider.getUriForFile(appCtx, authority, imageFile)

                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, contentUri)
                        putExtra(Intent.EXTRA_TEXT, appCtx.getString(R.string.qr_export_share_text))
                        clipData = ClipData.newRawUri("", contentUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    (appCtx as? AntiPornApplication)?.applicationScope?.launch(Dispatchers.IO) {
                        delay(QR_EXPORT_AUTO_DELETE_DELAY_MS)
                        runCatching {
                            if (imageFile.exists()) {
                                imageFile.delete()
                            }
                        }.onFailure { Timber.tag(TAG).w(it, "Failed auto-deleting exported QR image") }
                    }
                    Intent.createChooser(shareIntent, appCtx.getString(R.string.qr_export_share_chooser))
                }
                if (isAdded && _binding != null) {
                    startActivity(chooser)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed to share QR image")
                _binding?.let {
                    HisnFeedback.show(
                        it.root,
                        appCtx.getString(R.string.qr_export_share_error, e.localizedMessage ?: ""),
                        HisnFeedback.Severity.ERROR
                    )
                }
            } finally {
                if (isAdded && _binding != null) {
                    binding.btnShareQr.isEnabled = true
                }
            }
        }
    }

    private fun printQrCode(bitmap: Bitmap) {
        val ctx = context ?: return
        try {
            if (PrintHelper.systemSupportsPrint()) {
                PrintHelper(ctx).apply {
                    scaleMode = PrintHelper.SCALE_MODE_FIT
                }.printBitmap("AntiPorn_SelfControl_QR", bitmap)
            } else {
                val appCtx = ctx.applicationContext
                _binding?.let {
                    HisnFeedback.show(
                        it.root,
                        appCtx.withAppLocale().getString(R.string.qr_export_print_not_supported),
                        HisnFeedback.Severity.WARNING
                    )
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Print helper failed")
            val appCtx = ctx.applicationContext
            _binding?.let {
                HisnFeedback.show(
                    it.root,
                    appCtx.withAppLocale().getString(R.string.qr_export_print_error),
                    HisnFeedback.Severity.ERROR
                )
            }
        }
    }

    private fun saveBitmapToGallery(bitmap: Bitmap) {
        val appCtx = context?.applicationContext ?: return
        binding.btnSaveQrImage.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val savedUri = withContext(Dispatchers.IO + NonCancellable) {
                        val filename = "AntiPorn_SelfControl_QR_${System.currentTimeMillis()}.png"
                        val contentValues = ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/AntiPorn")
                            put(MediaStore.MediaColumns.IS_PENDING, 1)
                        }

                        val uri = appCtx.contentResolver.insert(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                            contentValues
                        ) ?: return@withContext null

                        var outputStream: OutputStream? = null
                        try {
                            outputStream = appCtx.contentResolver.openOutputStream(uri)
                                ?: throw IllegalStateException("Unable to open MediaStore output stream")
                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, outputStream)
                            outputStream.flush()
                            outputStream.close()
                            outputStream = null

                            contentValues.clear()
                            contentValues.put(MediaStore.MediaColumns.IS_PENDING, 0)
                            appCtx.contentResolver.update(uri, contentValues, null, null)
                            uri
                        } catch (t: Throwable) {
                            try {
                                outputStream?.close()
                            } catch (closeEx: Exception) {
                                Timber.tag(TAG).w(closeEx, "Error closing failed gallery stream")
                            }
                            runCatching { appCtx.contentResolver.delete(uri, null, null) }
                                .onFailure { Timber.tag(TAG).w(it, "Failed deleting orphaned pending MediaStore row") }
                            throw t
                        }
                    }

                    if (savedUri != null) {
                        if (isAdded) {
                            parentFragmentManager.showSafely(TAG_GALLERY_WARNING) {
                                ConfirmActionDialogFragment.newInstance(
                                    requestKey = REQ_GALLERY_WARNING,
                                    titleRes = R.string.qr_export_gallery_warning_title,
                                    messageRes = R.string.qr_export_gallery_warning_message,
                                    positiveRes = android.R.string.ok
                                )
                            }
                        }
                    } else {
                        _binding?.let {
                            HisnFeedback.show(
                                it.root,
                                appCtx.withAppLocale().getString(R.string.qr_export_save_error_gallery),
                                HisnFeedback.Severity.ERROR
                            )
                        }
                    }
                } else {
                    // Pre-Android 10: avoid SecurityException due to missing WRITE_EXTERNAL_STORAGE
                    _binding?.let {
                        HisnFeedback.show(
                            it.root,
                            appCtx.withAppLocale().getString(R.string.qr_export_save_error_gallery),
                            HisnFeedback.Severity.WARNING
                        )
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.tag(TAG).e(e, "Failed to save QR to gallery")
                _binding?.let {
                    HisnFeedback.show(
                        it.root,
                        appCtx.getString(R.string.qr_export_save_error, e.localizedMessage ?: ""),
                        HisnFeedback.Severity.ERROR
                    )
                }
            } finally {
                if (isAdded && _binding != null) {
                    binding.btnSaveQrImage.isEnabled = true
                }
            }
        }
    }

    private fun showHostFeedback(message: CharSequence, severity: HisnFeedback.Severity) {
        val anchor = activity?.findViewById<View>(android.R.id.content) ?: _binding?.root ?: return
        HisnFeedback.show(anchor, message, severity)
    }

    override fun onCancel(dialog: DialogInterface) {
        if (dismissGuard?.handleOnCancel() == true) return
        super.onCancel(dialog)
    }

    override fun onDestroyView() {
        dismissGuard?.detach()
        dismissGuard = null
        super.onDestroyView()
        _binding = null
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        if (!isAdded) return
        if (activity?.isChangingConfigurations == true) return
        val ctx = context?.applicationContext
        if (ctx != null && !isViewOnly && !setupCompleted) {
            val qrManager = SelfControlQrManager.getInstance(ctx)
            if (qrManager.hasActiveToken()) {
                qrManager.discardPendingToken()
            }
            if (!qrManager.isQrLockEnabled()) {
                parentFragmentManager.setFragmentResult(
                    REQUEST_KEY_SETUP_COMPLETED,
                    Bundle().apply { putBoolean(RESULT_KEY_ENABLED, false) }
                )
            }
        }
    }

    companion object {
        const val TAG = "QrExportDialog"
        const val REQUEST_KEY_SETUP_COMPLETED = "qr_setup_completed"
        const val RESULT_KEY_ENABLED = "result_key_enabled"
        private const val ARG_VIEW_ONLY = "arg_view_only"
        private const val REQ_GALLERY_WARNING = "req_qr_export_gallery_warning"
        private const val TAG_GALLERY_WARNING = "tag_qr_export_gallery_warning"
        private const val QR_EXPORT_AUTO_DELETE_DELAY_MS = 10L * 60_000L

        fun newInstance(viewOnly: Boolean = false): QrExportDialog {
            return QrExportDialog().apply {
                arguments = Bundle().apply {
                    putBoolean(ARG_VIEW_ONLY, viewOnly)
                }
            }
        }
    }
}
