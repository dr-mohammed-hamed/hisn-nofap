package com.drmohammed.antiporn.ai.service

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import com.drmohammed.antiporn.ai.core.inference.AiProbeResult
import timber.log.Timber
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

internal fun interface ProbeBindingHandle {
    fun unbind()
}

internal interface ProbeGatewayCallbacks {
    fun onPidReceived(pid: Int)
    fun onResult(result: AiProbeResult)
    fun onDisconnectedOrDied(reason: String)
}

internal interface ProbeProcessGateway {
    fun bindAndStartProbe(
        deviceModelKey: String,
        stagingCacheDir: String,
        callbacks: ProbeGatewayCallbacks
    ): ProbeBindingHandle?

    fun killRemoteProbeProcess(knownPid: Int)
}

/**
 * Android IPC bridge connecting the main process to the isolated `:ai_probe` [AiAcceleratorProbeService].
 * Delivers incoming Binder messages on a dedicated background [HandlerThread] (never Main Looper)
 * and guards [ServiceConnection] against `BIND_AUTO_CREATE` respawn loops after native crashes.
 */
internal class AiProbeProcessBridge(
    private val appContext: Context,
    private val ioExecutor: Executor
) : ProbeProcessGateway {

    private val ipcThread: HandlerThread by lazy {
        HandlerThread("AiProbe-IPC").apply {
            isDaemon = true
            start()
        }
    }

    override fun bindAndStartProbe(
        deviceModelKey: String,
        stagingCacheDir: String,
        callbacks: ProbeGatewayCallbacks
    ): ProbeBindingHandle? {
        val startSent = AtomicBoolean(false)
        val terminated = AtomicBoolean(false)
        val unbound = AtomicBoolean(false)

        lateinit var connection: ServiceConnection
        val unbindOnce: () -> Unit = {
            if (unbound.compareAndSet(false, true)) {
                try {
                    appContext.unbindService(connection)
                } catch (t: Throwable) {
                    safeLogW("unbindService failed: ${t::class.java.simpleName}: ${t.message}")
                }
            }
        }

        val incomingMessenger = Messenger(object : Handler(ipcThread.looper) {
            override fun handleMessage(msg: Message) {
                when (msg.what) {
                    AiAcceleratorProbeService.MSG_PID_HANDSHAKE -> callbacks.onPidReceived(msg.arg1)
                    AiAcceleratorProbeService.MSG_PROBE_RESULT -> {
                        if (terminated.compareAndSet(false, true)) {
                            val result = AiAcceleratorProbeService.fromResultBundle(msg.data)
                            unbindOnce()
                            ioExecutor.execute { callbacks.onResult(result) }
                        }
                    }
                    else -> super.handleMessage(msg)
                }
            }
        })

        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (terminated.get() || !startSent.compareAndSet(false, true)) {
                    safeLogW("Ignoring duplicate or post-termination onServiceConnected for :ai_probe")
                    unbindOnce()
                    return
                }
                if (service == null) {
                    if (terminated.compareAndSet(false, true)) {
                        unbindOnce()
                        ioExecutor.execute { callbacks.onDisconnectedOrDied("Null IBinder onServiceConnected") }
                    }
                    return
                }
                val startMsg = Message.obtain(null, AiAcceleratorProbeService.MSG_START_PROBE).apply {
                    replyTo = incomingMessenger
                    data = Bundle().apply {
                        putString(AiAcceleratorProbeService.EXTRA_DEVICE_MODEL_KEY, deviceModelKey)
                        putString(AiAcceleratorProbeService.EXTRA_STAGING_CACHE_DIR, stagingCacheDir)
                    }
                }
                try {
                    Messenger(service).send(startMsg)
                } catch (t: Throwable) {
                    if (terminated.compareAndSet(false, true)) {
                        unbindOnce()
                        ioExecutor.execute {
                            callbacks.onDisconnectedOrDied("Failed sending MSG_START_PROBE: ${t.message}")
                        }
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (!terminated.compareAndSet(false, true)) return
                unbindOnce()
                ioExecutor.execute { callbacks.onDisconnectedOrDied("onServiceDisconnected") }
            }

            override fun onBindingDied(name: ComponentName?) {
                if (!terminated.compareAndSet(false, true)) return
                unbindOnce()
                ioExecutor.execute { callbacks.onDisconnectedOrDied("onBindingDied") }
            }

            override fun onNullBinding(name: ComponentName?) {
                if (!terminated.compareAndSet(false, true)) return
                unbindOnce()
                ioExecutor.execute { callbacks.onDisconnectedOrDied("onNullBinding") }
            }
        }

        val intent = Intent(appContext, AiAcceleratorProbeService::class.java)
        val bound = try {
            appContext.bindService(
                intent,
                connection,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
            )
        } catch (t: Throwable) {
            safeLogW("bindService threw ${t::class.java.simpleName}: ${t.message}")
            false
        }
        if (!bound) {
            terminated.set(true)
            unbindOnce()
            return null
        }

        return ProbeBindingHandle {
            terminated.set(true)
            unbindOnce()
        }
    }

    override fun killRemoteProbeProcess(knownPid: Int) {
        val myPid = Process.myPid()
        if (knownPid > 0 && knownPid != myPid) {
            try {
                Process.killProcess(knownPid)
            } catch (t: Throwable) {
                safeLogW("Failed killing known :ai_probe pid=$knownPid: ${t.message}")
            }
        }
        try {
            val targetProcessName = "${appContext.packageName}:ai_probe"
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.runningAppProcesses
                ?.filterNotNull()
                ?.filter {
                    it.processName == targetProcessName &&
                        it.pid > 0 &&
                        it.pid != myPid &&
                        it.pid != knownPid
                }
                ?.forEach { proc ->
                    try {
                        Process.killProcess(proc.pid)
                    } catch (t: Throwable) {
                        safeLogW("Failed killing discovered :ai_probe pid=${proc.pid}: ${t.message}")
                    }
                }
        } catch (t: Throwable) {
            safeLogW("Failed enumerating runningAppProcesses for :ai_probe cleanup: ${t.message}")
        }
    }

    private fun safeLogW(msg: String) {
        try {
            Timber.tag(TAG).w(msg)
        } catch (_: RuntimeException) {
        } catch (_: LinkageError) {
        }
    }

    private companion object {
        private const val TAG = "AiProbeProcessBridge"
    }
}
