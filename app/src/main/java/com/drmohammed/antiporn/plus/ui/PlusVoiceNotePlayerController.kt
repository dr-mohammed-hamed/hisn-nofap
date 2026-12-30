package com.drmohammed.antiporn.plus.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.databinding.IncludePlusVoiceNoteCardBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale

/**
 * Lifecycle-safe inline player for the developer voice note (`R.raw.hisn_plus_dev_voice`).
 * Automatically hides the card if the bundled raw resource is missing or a tiny placeholder.
 */
class PlusVoiceNotePlayerController(
    private val lifecycleOwner: LifecycleOwner,
    private val binding: IncludePlusVoiceNoteCardBinding
) {
    private val context: Context = binding.root.context
    private val audioManager: AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private var mediaPlayer: MediaPlayer? = null
    private var focusRequest: AudioFocusRequest? = null
    private var progressJob: Job? = null
    private var isPrepared = false
    private var isPreparing = false
    private var playWhenPrepared = false
    private var durationMs = 0

    private val legacyFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
        ) {
            pause()
        }
    }

    fun setup() {
        val hasValidAudio = probeRawAudioLength() > MIN_VALID_AUDIO_BYTES
        if (!hasValidAudio) {
            binding.cardVoiceNote.isVisible = false
            return
        }
        binding.cardVoiceNote.isVisible = true
        binding.tvVoiceNoteTime.text = context.getString(
            R.string.plus_voice_note_time_format,
            formatTime(0),
            formatTime(DEFAULT_DURATION_MS)
        )
        binding.pbVoiceNoteProgress.progress = 0
        binding.btnVoiceNoteToggle.setOnClickListener { togglePlayback() }
    }

    private fun probeRawAudioLength(): Long {
        return try {
            context.resources.openRawResourceFd(R.raw.hisn_plus_dev_voice)?.use { afd ->
                afd.length
            } ?: 0L
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed probing developer voice note resource")
            0L
        }
    }

    private fun togglePlayback() {
        val player = mediaPlayer
        if (player != null && isPrepared && safeIsPlaying(player)) {
            pause()
        } else if (isPreparing) {
            playWhenPrepared = false
            abandonAudioFocus()
        } else {
            play()
        }
    }

    private fun play() {
        if (!requestAudioFocus()) {
            Timber.tag(TAG).d("Audio focus denied for voice note playback")
            return
        }
        try {
            val player = ensureMediaPlayer() ?: run {
                abandonAudioFocus()
                return
            }
            if (isPreparing) {
                playWhenPrepared = true
                return
            }
            if (!isPrepared) {
                abandonAudioFocus()
                return
            }
            player.start()
            updateToggleButton(isPlaying = true)
            startProgressTicker()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed starting developer voice note playback")
            releasePlayer()
            binding.cardVoiceNote.isVisible = false
        }
    }

    private fun ensureMediaPlayer(): MediaPlayer? {
        mediaPlayer?.let { return it }
        val afd = try {
            context.resources.openRawResourceFd(R.raw.hisn_plus_dev_voice)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Unable to open developer voice note raw asset")
            return null
        } ?: return null

        var candidate: MediaPlayer? = null
        return try {
            if (afd.length <= MIN_VALID_AUDIO_BYTES) {
                afd.close()
                binding.cardVoiceNote.isVisible = false
                return null
            }
            candidate = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                afd.use { descriptor ->
                    setDataSource(descriptor.fileDescriptor, descriptor.startOffset, descriptor.length)
                }
                setOnPreparedListener { mp ->
                    if (mediaPlayer !== mp) return@setOnPreparedListener
                    isPreparing = false
                    isPrepared = true
                    this@PlusVoiceNotePlayerController.durationMs = mp.duration.coerceAtLeast(1)
                    updateProgressUi(0)
                    if (playWhenPrepared) {
                        playWhenPrepared = false
                        try {
                            mp.start()
                            updateToggleButton(isPlaying = true)
                            startProgressTicker()
                        } catch (e: Exception) {
                            Timber.tag(TAG).w(e, "Failed starting voice note after async prepare")
                            releasePlayer()
                        }
                    }
                }
                setOnCompletionListener {
                    stopProgressTicker()
                    abandonAudioFocus()
                    try {
                        seekTo(0)
                    } catch (e: Exception) {
                        Timber.tag(TAG).w(e, "Seek reset failed after completion")
                    }
                    binding.pbVoiceNoteProgress.progress = 0
                    binding.tvVoiceNoteTime.text = context.getString(
                        R.string.plus_voice_note_time_format,
                        formatTime(0),
                        formatTime(durationMs)
                    )
                    updateToggleButton(isPlaying = false)
                }
                setOnErrorListener { _, what, extra ->
                    Timber.tag(TAG).w("Voice note MediaPlayer error what=%d extra=%d", what, extra)
                    releasePlayer()
                    true
                }
                mediaPlayer = this
                isPreparing = true
                playWhenPrepared = true
                prepareAsync()
            }
            candidate
        } catch (e: Exception) {
            runCatching { afd.close() }
            runCatching { candidate?.release() }
            Timber.tag(TAG).w(e, "Failed preparing developer voice note MediaPlayer")
            releasePlayer()
            null
        }
    }

    fun pause() {
        playWhenPrepared = false
        stopProgressTicker()
        abandonAudioFocus()
        val player = mediaPlayer ?: return
        try {
            if (isPrepared && safeIsPlaying(player)) {
                player.pause()
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed pausing developer voice note")
        }
        updateToggleButton(isPlaying = false)
    }

    fun onStop() {
        pause()
    }

    fun release() {
        releasePlayer()
    }

    private fun releasePlayer() {
        playWhenPrepared = false
        isPreparing = false
        stopProgressTicker()
        abandonAudioFocus()
        val player = mediaPlayer
        mediaPlayer = null
        isPrepared = false
        if (player != null) {
            try {
                player.release()
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Failed releasing developer voice note MediaPlayer")
            }
        }
        updateToggleButton(isPlaying = false)
    }

    private fun startProgressTicker() {
        stopProgressTicker()
        progressJob = lifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                val player = mediaPlayer ?: break
                if (!isPrepared || !safeIsPlaying(player)) break
                val pos = runCatching { player.currentPosition }.getOrDefault(0)
                updateProgressUi(pos)
                delay(TICK_INTERVAL_MS)
            }
        }
    }

    private fun stopProgressTicker() {
        progressJob?.cancel()
        progressJob = null
    }

    private fun updateProgressUi(positionMs: Int) {
        val total = durationMs.coerceAtLeast(1)
        val clampedPos = positionMs.coerceIn(0, total)
        binding.pbVoiceNoteProgress.progress = ((clampedPos.toLong() * 1000L) / total).toInt()
        binding.tvVoiceNoteTime.text = context.getString(
            R.string.plus_voice_note_time_format,
            formatTime(clampedPos),
            formatTime(total)
        )
    }

    private fun updateToggleButton(isPlaying: Boolean) {
        binding.btnVoiceNoteToggle.setIconResource(
            if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow
        )
        binding.btnVoiceNoteToggle.contentDescription = context.getString(
            if (isPlaying) R.string.plus_voice_note_pause_cd else R.string.plus_voice_note_play_cd
        )
    }

    private fun requestAudioFocus(): Boolean {
        val am = audioManager ?: return true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener(legacyFocusListener)
                .build()
                .also { focusRequest = it }
            am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(
                legacyFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(legacyFocusListener)
        }
    }

    private fun safeIsPlaying(player: MediaPlayer): Boolean =
        runCatching { player.isPlaying }.getOrDefault(false)

    private fun formatTime(ms: Int): String {
        val totalSeconds = (ms / 1000).coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", totalSeconds / 60, totalSeconds % 60)
    }

    companion object {
        private const val TAG = "Hisn_PlusVoice"
        private const val MIN_VALID_AUDIO_BYTES = 128L
        private const val TICK_INTERVAL_MS = 150L
        private const val DEFAULT_DURATION_MS = 51_000
    }
}
