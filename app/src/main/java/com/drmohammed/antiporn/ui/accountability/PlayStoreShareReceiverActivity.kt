package com.drmohammed.antiporn.ui.accountability

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.core.policy.NewInstallFreezeCatalog

/**
 * Lightweight exported receiver for Android Share Sheet (ACTION_SEND text/plain)
 * specifically accepting Google Play Store app links and forwarding the validated
 * package name to [RemoteAppManagerActivity] (which remains exported=false).
 */
class PlayStoreShareReceiverActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val sharedText = if (intent?.action == Intent.ACTION_SEND &&
            intent.type?.startsWith("text/plain", ignoreCase = true) == true
        ) {
            runCatching { intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty() }
                .getOrDefault("")
        } else {
            ""
        }

        val packageName = NewInstallFreezeCatalog.parsePlayStoreUrl(sharedText)
        if (packageName == null) {
            Toast.makeText(this, R.string.freeze_share_invalid_play_link, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val targetIntent = Intent(this, RemoteAppManagerActivity::class.java).apply {
            putExtra(RemoteAppManagerActivity.EXTRA_IS_REMOTE, false)
            putExtra(RemoteAppManagerActivity.EXTRA_PREFILL_FREEZE_PACKAGE, packageName)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(targetIntent)
        finish()
    }
}
