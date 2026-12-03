package com.drmohammed.antiporn.curfew

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.annotation.VisibleForTesting
import timber.log.Timber

/**
 * Manages the bound keep-alive [ServiceConnection] between [com.drmohammed.antiporn.HisnDeviceAdminService]
 * (or app process) and [CurfewBlackholeVpnService] for zero-notification silent DNS filtering.
 */
internal object SilentVpnBindingController {
    private const val TAG = "SilentVpnBindingCtrl"
    private val lock = Any()

    private var isBindRequested: Boolean = false

    @Volatile
    var isBound: Boolean = false
        private set

    private var boundContext: Context? = null

    @VisibleForTesting
    internal var intentFactory: (Context) -> Intent = { ctx ->
        Intent(ctx, CurfewBlackholeVpnService::class.java).apply {
            action = CurfewBlackholeVpnService.ACTION_BIND_SILENT_KEEPALIVE
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val shouldAttach = synchronized(lock) {
                if (!isBindRequested) {
                    isBound = false
                    return@synchronized false
                }
                isBound = true
                true
            }
            if (!shouldAttach) return
            Timber.tag(TAG).i("Silent VPN binding connected")
            (service as? CurfewBlackholeVpnService.LocalBinder)?.getService()?.onSilentBindingAttached()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            synchronized(lock) {
                isBound = false
            }
            Timber.tag(TAG).w("Silent VPN binding disconnected")
        }

        override fun onBindingDied(name: ComponentName?) {
            synchronized(lock) {
                isBound = false
                isBindRequested = false
                boundContext = null
            }
            Timber.tag(TAG).w("Silent VPN binding died")
        }

        override fun onNullBinding(name: ComponentName?) {
            synchronized(lock) {
                isBound = false
                isBindRequested = false
                boundContext = null
            }
            Timber.tag(TAG).w("Silent VPN null binding received")
        }
    }

    fun bindIfNeeded(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        synchronized(lock) {
            if (isBindRequested) return true
            return try {
                val intent = intentFactory(appContext)
                val bound = appContext.bindService(
                    intent,
                    serviceConnection,
                    Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
                )
                isBindRequested = bound
                if (bound) {
                    boundContext = appContext
                }
                bound
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to bind CurfewBlackholeVpnService silently")
                isBindRequested = false
                isBound = false
                boundContext = null
                false
            }
        }
    }

    fun unbind(context: Context) {
        synchronized(lock) {
            if (!isBindRequested && !isBound) return
            val ctx = boundContext ?: context.applicationContext ?: context
            isBindRequested = false
            isBound = false
            boundContext = null
            runCatching {
                ctx.unbindService(serviceConnection)
            }.onFailure {
                Timber.tag(TAG).d(it, "Silent VPN unbind skipped")
            }
        }
    }

    @VisibleForTesting
    internal fun resetForTesting() {
        synchronized(lock) {
            isBindRequested = false
            isBound = false
            boundContext = null
            intentFactory = { ctx ->
                Intent(ctx, CurfewBlackholeVpnService::class.java).apply {
                    action = CurfewBlackholeVpnService.ACTION_BIND_SILENT_KEEPALIVE
                }
            }
        }
    }
}
