package dev.drift.torrent.platform

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NetworkState(
    val isConnected: Boolean = false,
    val isVpnActive: Boolean = false,
    val isUnmetered: Boolean = false,
    val isCharging: Boolean = false,
    val batteryPercent: Int = 100
)

/**
 * Monitors Android ConnectivityManager for active VPN (`TRANSPORT_VPN`), metered/unmetered Wi-Fi,
 * and battery conditions to drive the app-level kill switch and power constraints.
 */
class NetworkGuard(private val context: Context) {
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager

    private val _state = MutableStateFlow(readCurrentState())
    val state: StateFlow<NetworkState> = _state.asStateFlow()

    private var onStateChanged: ((NetworkState) -> Unit)? = null
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
    }

    fun start(listener: (NetworkState) -> Unit) {
        onStateChanged = listener
        if (!registered) {
            runCatching {
                val req = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                cm.registerNetworkCallback(req, callback)
                registered = true
            }
        }
        refresh()
    }

    fun stop() {
        if (registered) {
            runCatching { cm.unregisterNetworkCallback(callback) }
            registered = false
        }
        onStateChanged = null
    }

    fun refresh() {
        val next = readCurrentState()
        _state.value = next
        onStateChanged?.invoke(next)
    }

    @Suppress("DEPRECATION")
    private fun readCurrentState(): NetworkState {
        var vpnActive = false
        var connected = false
        var unmetered = false
        runCatching {
            val active = cm.activeNetwork
            val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
            if (activeCaps != null) {
                connected = activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                unmetered = activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                if (activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    vpnActive = true
                }
            }
            // Also scan all networks in case VPN split-tunnels or isn't the default route.
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    vpnActive = true
                    break
                }
            }
        }
        val charging = runCatching { bm.isCharging }.getOrDefault(false)
        val pct = runCatching { bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }
            .getOrDefault(100)
            .coerceIn(0, 100)
        return NetworkState(
            isConnected = connected,
            isVpnActive = vpnActive,
            isUnmetered = unmetered,
            isCharging = charging,
            batteryPercent = pct
        )
    }

    companion object {
        fun openVpnSettings(context: Context) {
            val intent = Intent(Settings.ACTION_VPN_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }
}
