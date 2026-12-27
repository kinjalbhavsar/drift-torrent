package dev.drift.torrent.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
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
 * Monitors Android ConnectivityManager (`activeNetwork` VPN check, avoiding split-tunnel/ad-block
 * false positives from deprecated `allNetworks`) and power/battery BroadcastReceiver events.
 */
class NetworkGuard(private val context: Context) {
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager

    private val _state = MutableStateFlow(readCurrentState(overrideCaps = null, useOverride = false))
    val state: StateFlow<NetworkState> = _state.asStateFlow()

    private var onStateChanged: ((NetworkState) -> Unit)? = null
    private var networkRegistered = false
    private var powerRegistered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
            refresh(overrideCaps = caps, useOverride = true)
        }

        override fun onLost(network: Network) {
            refresh(overrideCaps = null, useOverride = true)
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            refresh(overrideCaps = caps, useOverride = true)
        }
    }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            refresh()
        }
    }

    fun start(listener: (NetworkState) -> Unit) {
        onStateChanged = listener
        if (!networkRegistered) {
            runCatching {
                cm.registerDefaultNetworkCallback(callback)
                networkRegistered = true
            }
        }
        if (!powerRegistered) {
            runCatching {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_POWER_CONNECTED)
                    addAction(Intent.ACTION_POWER_DISCONNECTED)
                    addAction(Intent.ACTION_BATTERY_LOW)
                    addAction(Intent.ACTION_BATTERY_OKAY)
                    addAction(Intent.ACTION_BATTERY_CHANGED)
                }
                context.registerReceiver(powerReceiver, filter)
                powerRegistered = true
            }
        }
        refresh()
    }

    fun stop() {
        if (networkRegistered) {
            runCatching { cm.unregisterNetworkCallback(callback) }
            networkRegistered = false
        }
        if (powerRegistered) {
            runCatching { context.unregisterReceiver(powerReceiver) }
            powerRegistered = false
        }
        onStateChanged = null
    }

    fun refreshAndGet(): NetworkState {
        val next = readCurrentState(overrideCaps = null, useOverride = false)
        _state.value = next
        return next
    }

    fun refresh(overrideCaps: NetworkCapabilities? = null, useOverride: Boolean = false) {
        val prev = _state.value
        val next = readCurrentState(overrideCaps = overrideCaps, useOverride = useOverride)
        if (next != prev) {
            _state.value = next
        }
        val constraintRelevantChanged =
            prev.isConnected != next.isConnected ||
                prev.isVpnActive != next.isVpnActive ||
                prev.isUnmetered != next.isUnmetered ||
                prev.isCharging != next.isCharging ||
                (prev.batteryPercent < 15) != (next.batteryPercent < 15)
        if (constraintRelevantChanged) {
            onStateChanged?.invoke(next)
        }
    }

    private fun readCurrentState(
        overrideCaps: NetworkCapabilities?,
        useOverride: Boolean
    ): NetworkState {
        var vpnActive = false
        var connected = false
        var unmetered = false
        runCatching {
            val caps = if (useOverride) {
                overrideCaps
            } else {
                val active = cm.activeNetwork
                active?.let { cm.getNetworkCapabilities(it) }
            }
            if (caps != null) {
                connected = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                vpnActive = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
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
        fun evaluateVpnBlocked(vpnOnlyMode: Boolean, net: NetworkState): Boolean =
            vpnOnlyMode && !net.isVpnActive

        fun evaluatePowerBlocked(
            wifiOnly: Boolean,
            chargingOnly: Boolean,
            pauseOnLowBattery: Boolean,
            net: NetworkState
        ): Boolean =
            (wifiOnly && !net.isUnmetered) ||
                (chargingOnly && !net.isCharging) ||
                (pauseOnLowBattery && net.batteryPercent < 15 && !net.isCharging)

        fun openVpnSettings(context: Context) {
            val intent = Intent(Settings.ACTION_VPN_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }
}
