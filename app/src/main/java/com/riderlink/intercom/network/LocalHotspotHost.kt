package com.riderlink.intercom.network

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import kotlin.coroutines.resume

/**
 * Starts and manages the Host's offline hotspot for the Rider (Host).
 * Prefers a 5 GHz Wi-Fi Direct Group Owner on Android 10+ (eliminating 2.4 GHz Bluetooth SCO
 * contention), with automatic fallback to LocalOnlyHotspot.
 */
class LocalHotspotHost(
    context: Context,
    private val scope: CoroutineScope
) {
    data class HotspotCredentials(
        val ssid: String,
        val passphrase: String,
        val hostIp: String
    )

    private val appContext = context.applicationContext
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val p2pManager = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager

    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var resolveJob: Job? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var p2pReceiver: BroadcastReceiver? = null

    @Volatile
    private var p2pActive = false

    @SuppressLint("MissingPermission")
    fun start(
        onStarted: (HotspotCredentials) -> Unit,
        onError: (String) -> Unit,
        onStoppedUnexpectedly: (() -> Unit)? = null
    ) {
        stop()
        val preExistingIps = NetworkAddressResolver.listFilteredInterfaceIpv4s().map { it.second }.toSet()
        com.riderlink.intercom.AppLog.i("Starting hotspot (5GHz supported=${wifiManager.is5GHzBandSupported}, pre-existing IPs: $preExistingIps)")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && wifiManager.is5GHzBandSupported && p2pManager != null) {
            resolveJob = scope.launch {
                val p2pResult = tryStart5GhzP2pGroup(preExistingIps, onStoppedUnexpectedly)
                if (!isActive) return@launch
                if (p2pResult != null) {
                    onStarted(p2pResult)
                } else {
                    startLocalOnlyHotspot(preExistingIps, onStarted, onError, onStoppedUnexpectedly)
                }
            }
            return
        }

        startLocalOnlyHotspot(preExistingIps, onStarted, onError, onStoppedUnexpectedly)
    }

    @SuppressLint("MissingPermission")
    private suspend fun tryStart5GhzP2pGroup(
        preExistingIps: Set<String>,
        onStoppedUnexpectedly: (() -> Unit)?
    ): HotspotCredentials? {
        val manager = p2pManager ?: return null
        val channel = try {
            manager.initialize(appContext, Looper.getMainLooper(), null)
        } catch (e: Exception) {
            com.riderlink.intercom.AppLog.i("5 GHz P2P init failed (${e.message}), falling back to LocalOnlyHotspot")
            return null
        } ?: run {
            com.riderlink.intercom.AppLog.i("5 GHz P2P channel null, falling back to LocalOnlyHotspot")
            return null
        }
        p2pChannel = channel

        val ssid = "DIRECT-RL-${randomChars(4, ALPHANUM_UPPER)}"
        val pass = randomChars(10, ALPHANUM_MIXED)
        val config = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiP2pConfig.Builder()
                    .setNetworkName(ssid)
                    .setPassphrase(pass)
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                    .build()
            } else {
                return null
            }
        } catch (e: Exception) {
            com.riderlink.intercom.AppLog.i("5 GHz P2P config failed (${e.message}), falling back to LocalOnlyHotspot")
            cleanupP2p(removeGroup = false)
            return null
        }

        val created = try {
            withTimeoutOrNull(P2P_CREATE_TIMEOUT_MS) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    manager.createGroup(channel, config, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onFailure(reason: Int) {
                            com.riderlink.intercom.AppLog.i("5 GHz P2P createGroup failed (reason=$reason), falling back to LocalOnlyHotspot")
                            if (cont.isActive) cont.resume(false)
                        }
                    })
                }
            } ?: false
        } catch (se: SecurityException) {
            com.riderlink.intercom.AppLog.i("5 GHz P2P permission missing (${se.message}), falling back to LocalOnlyHotspot")
            false
        } catch (e: Exception) {
            com.riderlink.intercom.AppLog.i("5 GHz P2P createGroup error (${e.message}), falling back to LocalOnlyHotspot")
            false
        }

        if (!created) {
            cleanupP2p(removeGroup = false)
            return null
        }

        val group = pollP2pGroupInfo(manager, channel)
        if (group == null || !group.isGroupOwner || group.networkName.isNullOrEmpty() || group.passphrase.isNullOrEmpty()) {
            com.riderlink.intercom.AppLog.i("5 GHz P2P group info timed out, falling back to LocalOnlyHotspot")
            cleanupP2p(removeGroup = true)
            return null
        }

        val hostIp = withContext(Dispatchers.IO) { resolveHotspotIpWithRetries(preExistingIps) }
        if (hostIp == null) {
            com.riderlink.intercom.AppLog.i("5 GHz P2P IP resolution failed, falling back to LocalOnlyHotspot")
            cleanupP2p(removeGroup = true)
            return null
        }

        val freq = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) group.frequency else 0
        p2pActive = true
        registerP2pTeardownReceiver(onStoppedUnexpectedly)
        com.riderlink.intercom.AppLog.i(
            "5 GHz P2P hotspot ready: ssid=${group.networkName}, freq=$freq MHz, hostIp=$hostIp"
        )
        return HotspotCredentials(group.networkName, group.passphrase, hostIp)
    }

    @SuppressLint("MissingPermission")
    private suspend fun pollP2pGroupInfo(
        manager: WifiP2pManager,
        channel: WifiP2pManager.Channel
    ): WifiP2pGroup? {
        val deadline = System.nanoTime() / 1_000_000L + P2P_GROUP_POLL_TIMEOUT_MS
        while (System.nanoTime() / 1_000_000L < deadline) {
            val group = withTimeoutOrNull(800L) {
                suspendCancellableCoroutine<WifiP2pGroup?> { cont ->
                    manager.requestGroupInfo(channel) { g ->
                        if (cont.isActive) cont.resume(g)
                    }
                }
            }
            if (group != null && group.isGroupOwner && !group.networkName.isNullOrEmpty() && !group.passphrase.isNullOrEmpty()) {
                return group
            }
            delay(200L)
        }
        return null
    }

    private fun registerP2pTeardownReceiver(onStoppedUnexpectedly: (() -> Unit)?) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!p2pActive) return
                if (intent.action != WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) return
                @Suppress("DEPRECATION")
                val info = intent.getParcelableExtra<WifiP2pInfo>(WifiP2pManager.EXTRA_WIFI_P2P_INFO)
                if (info != null && !info.groupFormed) {
                    val wasActive = p2pActive
                    cleanupP2p(removeGroup = false)
                    if (wasActive) {
                        com.riderlink.intercom.AppLog.w("5 GHz P2P hotspot stopped unexpectedly by system")
                        onStoppedUnexpectedly?.invoke()
                    }
                }
            }
        }
        p2pReceiver = receiver
        ContextCompat.registerReceiver(
            appContext,
            receiver,
            IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    @SuppressLint("MissingPermission")
    private fun cleanupP2p(removeGroup: Boolean) {
        p2pActive = false
        p2pReceiver?.let {
            runCatching { appContext.unregisterReceiver(it) }
            p2pReceiver = null
        }
        val channel = p2pChannel
        p2pChannel = null
        if (channel != null) {
            if (removeGroup) {
                runCatching { p2pManager?.removeGroup(channel, null) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                runCatching { channel.close() }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocalOnlyHotspot(
        preExistingIps: Set<String>,
        onStarted: (HotspotCredentials) -> Unit,
        onError: (String) -> Unit,
        onStoppedUnexpectedly: (() -> Unit)?
    ) {
        com.riderlink.intercom.AppLog.i("Starting LocalOnlyHotspot (pre-existing IPs: $preExistingIps)")
        try {
            wifiManager.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                        resolveJob?.cancel()
                        reservation = res
                        val startedAtMs = System.nanoTime() / 1_000_000L
                        val (ssid, pass) = extractCredentials(res)
                        if (ssid.isNullOrEmpty() || pass.isNullOrEmpty()) {
                            stop()
                            onError("Hotspot started without readable SSID/passphrase")
                            return
                        }
                        resolveJob = scope.launch(Dispatchers.IO) {
                            val hostIp = resolveHotspotIpWithRetries(preExistingIps)
                            if (hostIp != null) {
                                val elapsedMs = (System.nanoTime() / 1_000_000L) - startedAtMs
                                if (elapsedMs < MIN_BEACON_WARMUP_MS) {
                                    delay(MIN_BEACON_WARMUP_MS - elapsedMs)
                                }
                            }
                            if (!isActive || reservation !== res) return@launch
                            withContext(Dispatchers.Main.immediate) {
                                if (reservation !== res) return@withContext
                                if (hostIp == null) {
                                    stop()
                                    onError("Could not resolve local hotspot IP address")
                                } else {
                                    com.riderlink.intercom.AppLog.i("LocalOnlyHotspot ready: ssid=$ssid, hostIp=$hostIp")
                                    onStarted(HotspotCredentials(ssid, pass, hostIp))
                                }
                            }
                        }
                    }

                    override fun onStopped() {
                        val wasActive = reservation != null
                        resolveJob?.cancel()
                        resolveJob = null
                        reservation = null
                        if (wasActive) {
                            com.riderlink.intercom.AppLog.w("LocalOnlyHotspot stopped unexpectedly by system")
                            onStoppedUnexpectedly?.invoke()
                        }
                    }

                    override fun onFailed(reason: Int) {
                        resolveJob?.cancel()
                        resolveJob = null
                        reservation = null
                        val detail = when (reason) {
                            ERROR_NO_CHANNEL -> "No Wi-Fi channel available (try turning off Wi-Fi or use Manual LAN)"
                            ERROR_TETHERING_DISALLOWED -> "Hotspot disallowed by device policy"
                            ERROR_INCOMPATIBLE_MODE -> "Turn off existing Wi-Fi/Hotspot before starting"
                            else -> "Hotspot failed (code $reason)"
                        }
                        com.riderlink.intercom.AppLog.w("LocalOnlyHotspot failed: $detail")
                        onError(detail)
                    }
                },
                Handler(Looper.getMainLooper())
            )
        } catch (se: SecurityException) {
            onError("Missing Location or Nearby Wi-Fi permission: ${se.message}")
        } catch (e: Exception) {
            onError("Failed to start LocalOnlyHotspot: ${e.message}")
        }
    }

    fun stop() {
        resolveJob?.cancel()
        resolveJob = null
        if (p2pActive || p2pChannel != null) {
            com.riderlink.intercom.AppLog.i("Closing 5 GHz P2P hotspot (asked by the ride)")
            cleanupP2p(removeGroup = true)
        }
        val res = reservation
        if (res != null) com.riderlink.intercom.AppLog.i("Closing LocalOnlyHotspot (asked by the ride)")
        // Clear reservation before close() so intentional stop does not fire onStoppedUnexpectedly.
        reservation = null
        try {
            res?.close()
        } catch (_: Exception) {
        }
    }

    private fun extractCredentials(res: WifiManager.LocalOnlyHotspotReservation): Pair<String?, String?> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val config = res.softApConfiguration
            @Suppress("DEPRECATION")
            val ssid = config.ssid
            val pass = config.passphrase
            ssid to pass
        } else {
            @Suppress("DEPRECATION")
            val config = res.wifiConfiguration
            @Suppress("DEPRECATION")
            val ssid = config?.SSID
            @Suppress("DEPRECATION")
            val pass = config?.preSharedKey
            ssid to pass
        }
    }

    private suspend fun resolveHotspotIpWithRetries(preExistingIps: Set<String>): String? {
        repeat(15) {
            val candidates = NetworkAddressResolver.listFilteredInterfaceIpv4s()
            val ip = NetworkAddressResolver.selectSoftApIpv4(candidates, preExistingIps)
            if (ip != null) return ip
            delay(200L)
        }
        val fallback = LanFallbackConnector.findLocalIpv4()
        com.riderlink.intercom.AppLog.w("Falling back to LAN IP after SoftAP poll: $fallback")
        return fallback
    }

    private fun randomChars(len: Int, alphabet: String): String =
        buildString(len) {
            repeat(len) { append(alphabet[random.nextInt(alphabet.length)]) }
        }

    companion object {
        private const val TAG = "RiderLink"
        private const val MIN_BEACON_WARMUP_MS = 1_500L
        private const val P2P_CREATE_TIMEOUT_MS = 4_000L
        private const val P2P_GROUP_POLL_TIMEOUT_MS = 4_000L
        private const val ALPHANUM_UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        private const val ALPHANUM_MIXED = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789"
        private val random = SecureRandom()
    }
}
