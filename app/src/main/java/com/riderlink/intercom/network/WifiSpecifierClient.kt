package com.riderlink.intercom.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Connects the OBR (Join) phone to the Rider's LocalOnlyHotspot via Android 10+ WifiNetworkSpecifier
 * without disrupting cellular data for Google Maps / Waze, and resolves the exact SoftAP gateway IP.
 */
class WifiSpecifierClient(context: Context) {

    data class ConnectedWifi(
        val network: Network,
        val gatewayIp: String?
    )

    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingRetryRunnable: Runnable? = null
    private var activeCallback: ConnectivityManager.NetworkCallback? = null
    private val active = AtomicBoolean(false)
    private val delivered = AtomicBoolean(false)

    fun connect(
        ssid: String,
        passphrase: String,
        onConnected: (ConnectedWifi) -> Unit,
        onError: (String) -> Unit,
        onRetrying: ((Int) -> Unit)? = null,
        onLost: (() -> Unit)? = null
    ) {
        stop()
        active.set(true)
        delivered.set(false)
        requestAttempt(
            ssid = ssid,
            passphrase = passphrase,
            attempt = 1,
            onConnected = onConnected,
            onRetrying = onRetrying,
            onError = onError,
            onLost = onLost
        )
    }

    private fun requestAttempt(
        ssid: String,
        passphrase: String,
        attempt: Int,
        onConnected: (ConnectedWifi) -> Unit,
        onRetrying: ((Int) -> Unit)?,
        onError: (String) -> Unit,
        onLost: (() -> Unit)?
    ) {
        if (!active.get() || delivered.get()) return

        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(ssid)
            .setWpa2Passphrase(passphrase)
            .build()

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        val attemptStartedMs = System.nanoTime() / 1_000_000L
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                tryDeliver(network, connectivityManager.getLinkProperties(network), onConnected)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                tryDeliver(network, linkProperties, onConnected)
            }

            override fun onUnavailable() {
                if (activeCallback === this) {
                    activeCallback = null
                }
                runCatching { connectivityManager.unregisterNetworkCallback(this) }

                val elapsedMs = (System.nanoTime() / 1_000_000L) - attemptStartedMs
                if (active.get() && !delivered.get() && attempt <= MAX_AUTO_RETRIES && elapsedMs < FAST_FAIL_RETRY_WINDOW_MS) {
                    val nextAttempt = attempt + 1
                    Log.w(
                        TAG,
                        "WifiSpecifier attempt $attempt fast-failed in ${elapsedMs}ms for ssid=$ssid; auto-retrying in ${RETRY_DELAY_MS}ms"
                    )
                    onRetrying?.invoke(nextAttempt)
                    val retryRunnable = Runnable {
                        pendingRetryRunnable = null
                        requestAttempt(ssid, passphrase, nextAttempt, onConnected, onRetrying, onError, onLost)
                    }
                    pendingRetryRunnable = retryRunnable
                    mainHandler.postDelayed(retryRunnable, RETRY_DELAY_MS)
                } else if (active.compareAndSet(true, false)) {
                    com.riderlink.intercom.AppLog.w("WifiSpecifier unavailable for ssid=$ssid after attempt $attempt (${elapsedMs}ms)")
                    onError("Couldn't join the host's Wi-Fi '$ssid'. If your phone said \"No devices found\", turn its Wi-Fi off and on, then scan again, or join by hand with the steps below.")
                }
            }

            override fun onLost(network: Network) {
                if (active.compareAndSet(true, false)) {
                    com.riderlink.intercom.AppLog.w("WifiSpecifier lost for ssid=$ssid (delivered=${delivered.get()})")
                    if (delivered.get() && onLost != null) {
                        onLost()
                    } else {
                        onError("Lost local Wi-Fi link to Rider hotspot.")
                    }
                }
            }
        }

        activeCallback = callback
        try {
            // Omit timeoutMs so our app never cancels Android's system Device Chooser mid-prompt.
            connectivityManager.requestNetwork(request, callback, mainHandler)
        } catch (se: SecurityException) {
            active.set(false)
            onError("Missing Wi-Fi/Network permission: ${se.message}")
        } catch (e: Exception) {
            active.set(false)
            onError("Wi-Fi join failed: ${e.message}")
        }
    }

    fun stop() {
        active.set(false)
        delivered.set(false)
        pendingRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRetryRunnable = null
        val cb = activeCallback ?: return
        activeCallback = null
        try {
            connectivityManager.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun tryDeliver(
        network: Network,
        linkProperties: LinkProperties?,
        onConnected: (ConnectedWifi) -> Unit
    ) {
        if (!active.get() || linkProperties == null) return
        val clientIpv4 = linkProperties.linkAddresses
            .map { it.address }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress }
            ?: return

        if (!delivered.compareAndSet(false, true)) return

        val gatewayIp = NetworkAddressResolver.extractGatewayIpv4(linkProperties)
        com.riderlink.intercom.AppLog.i("WifiSpecifier ready: clientIp=${clientIpv4.hostAddress}, gatewayIp=$gatewayIp")
        onConnected(ConnectedWifi(network = network, gatewayIp = gatewayIp))
    }

    companion object {
        private const val TAG = "RiderLink"
        private const val MAX_AUTO_RETRIES = 1
        private const val FAST_FAIL_RETRY_WINDOW_MS = 3_000L
        private const val RETRY_DELAY_MS = 1_800L
    }
}
