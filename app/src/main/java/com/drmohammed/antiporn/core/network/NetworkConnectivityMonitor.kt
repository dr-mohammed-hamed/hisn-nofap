package com.drmohammed.antiporn.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import timber.log.Timber

/**
 * Lightweight connectivity monitor checking for an active network with both
 * [NetworkCapabilities.NET_CAPABILITY_INTERNET] and [NetworkCapabilities.NET_CAPABILITY_VALIDATED].
 *
 * All platform calls are safely wrapped in [runCatching] so restricted devices or JVM tests
 * never crash.
 */
object NetworkConnectivityMonitor {

    private const val TAG = "Hisn_NetMonitor"

    fun isOnlineNow(context: Context): Boolean = runCatching {
        val cm = (context.applicationContext ?: context)
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching false
        hasValidatedInternet(cm, cm.activeNetwork)
    }.onFailure {
        Timber.tag(TAG).w(it, "Failed checking current network connectivity")
    }.getOrDefault(false)

    fun observeOnlineState(context: Context): Flow<Boolean> = callbackFlow {
        val appContext = context.applicationContext ?: context
        val cm = runCatching {
            appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull()

        if (cm == null) {
            trySend(false)
            close()
            return@callbackFlow
        }

        trySend(isOnlineNow(appContext))

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (runCatching { hasValidatedInternet(cm, network) }.getOrDefault(false)) {
                    trySend(true)
                }
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
                val validated = isValidatedInternet(networkCapabilities)
                if (validated) {
                    trySend(true)
                } else {
                    trySend(runCatching { hasValidatedInternet(cm, cm.activeNetwork) }.getOrDefault(false))
                }
            }

            override fun onLost(network: Network) {
                trySend(runCatching { hasValidatedInternet(cm, cm.activeNetwork) }.getOrDefault(false))
            }

            override fun onUnavailable() {
                trySend(false)
            }
        }

        val registered = runCatching {
            cm.registerDefaultNetworkCallback(callback)
            true
        }.onFailure {
            Timber.tag(TAG).w(it, "Failed registering default network callback")
        }.getOrDefault(false)

        awaitClose {
            if (registered) {
                runCatching { cm.unregisterNetworkCallback(callback) }
                    .onFailure { Timber.tag(TAG).w(it, "Failed unregistering default network callback") }
            }
        }
    }.distinctUntilChanged()

    private fun hasValidatedInternet(cm: ConnectivityManager, network: Network?): Boolean {
        val target = network ?: return false
        val caps = cm.getNetworkCapabilities(target) ?: return false
        return isValidatedInternet(caps)
    }

    internal fun isValidatedInternet(capabilities: NetworkCapabilities): Boolean =
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}
