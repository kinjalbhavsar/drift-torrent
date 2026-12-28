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
    val batteryPercent: Int = 100,
    val hasBattery: Boolean = true
)

/**
 * Monitors Android ConnectivityManager (`activeNetwork` VPN check) and power/battery broadcasts.
 *
 * State transitions are serialized under [stateLock]. Network state (updated exclusively from
 * ConnectivityManager callbacks or explicit [refreshAndGet]) is strictly decoupled from battery
 * state ([powerReceiver] never reads `cm.activeNetwork` and can never overwrite `isVpnActive`).
 *
 * Note: Android's `TRANSPORT_VPN` reports interface presence (including split-tunnel or local
 * DNS-filtering VPNs), not guaranteed end-to-end tunnel routing of every app socket.
 */
class NetworkGuard(private val context: Context) {
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    private val stateLock = Any()

    private val _state = MutableStateFlow(initialSnapshot())
    val state: StateFlow<NetworkState> = _state.asStateFlow()

    @Volatile
    private var onStateChanged: ((NetworkState) -> Unit)? = null
    @Volatile
    private var onVpnDroppedImmediate: (() -> Unit)? = null
    private var networkRegistered = false
    private var powerRegistered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
            updateNetworkState(caps)
        }

        override fun onLost(network: Network) {
            updateNetworkState(null)
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            updateNetworkState(caps)
        }
    }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            updateBatteryState(intent)
        }
    }

    fun start(
        onImmediateVpnDrop: (() -> Unit)? = null,
        listener: (NetworkState) -> Unit
    ) {
        onVpnDroppedImmediate = onImmediateVpnDrop
        onStateChanged = listener
        var registrationFailed = false
        if (!networkRegistered) {
            val ok = runCatching {
                cm.registerDefaultNetworkCallback(callback)
            }.isSuccess
            if (ok) {
                networkRegistered = true
            } else {
                registrationFailed = true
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
        if (registrationFailed) {
            // Fail closed if we cannot observe network transitions.
            applyTransition { prev ->
                prev.copy(isConnected = false, isVpnActive = false, isUnmetered = false)
            }
        } else {
            refreshAndGet()
        }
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
        onVpnDroppedImmediate = null
    }

    /**
     * Queries current ConnectivityManager and BatteryManager state, updates [_state] under
     * [stateLock], and dispatches [onStateChanged] / [onVpnDroppedImmediate] if relevant fields
     * changed so callers never swallow a VPN drop before NetworkCallback fires.
     */
    fun refreshAndGet(): NetworkState {
        val caps = runCatching {
            val active = cm.activeNetwork
            active?.let { cm.getNetworkCapabilities(it) }
        }.getOrNull()
        val (connected, unmetered, vpnActive) = parseNetworkCaps(caps)
        val (charging, pct, hasBattery) = readBatteryFromIntentOrManager(null)
        return applyTransition {
            NetworkState(
                isConnected = connected,
                isVpnActive = vpnActive,
                isUnmetered = unmetered,
                isCharging = charging,
                batteryPercent = pct,
                hasBattery = hasBattery
            )
        }
    }

    private fun updateNetworkState(caps: NetworkCapabilities?) {
        val (connected, unmetered, vpnActive) = parseNetworkCaps(caps)
        applyTransition { prev ->
            prev.copy(
                isConnected = connected,
                isVpnActive = vpnActive,
                isUnmetered = unmetered
            )
        }
    }

    private fun updateBatteryState(intent: Intent?) {
        val (charging, pct, hasBattery) = readBatteryFromIntentOrManager(intent)
        applyTransition { prev ->
            prev.copy(
                isCharging = charging,
                batteryPercent = pct,
                hasBattery = hasBattery
            )
        }
    }

    private fun applyTransition(transform: (NetworkState) -> NetworkState): NetworkState {
        val prev: NetworkState
        val next: NetworkState
        val vpnDropped: Boolean
        val relevantChanged: Boolean
        synchronized(stateLock) {
            prev = _state.value
            next = transform(prev)
            if (next != prev) {
                _state.value = next
            }
            vpnDropped = prev.isVpnActive && !next.isVpnActive
            relevantChanged =
                prev.isConnected != next.isConnected ||
                    prev.isVpnActive != next.isVpnActive ||
                    prev.isUnmetered != next.isUnmetered ||
                    prev.isCharging != next.isCharging ||
                    prev.hasBattery != next.hasBattery ||
                    (prev.batteryPercent < 15) != (next.batteryPercent < 15)
        }
        if (vpnDropped) {
            onVpnDroppedImmediate?.invoke()
        }
        if (relevantChanged) {
            onStateChanged?.invoke(next)
        }
        return next
    }

    private fun initialSnapshot(): NetworkState {
        val caps = runCatching {
            val active = cm.activeNetwork
            active?.let { cm.getNetworkCapabilities(it) }
        }.getOrNull()
        val (connected, unmetered, vpnActive) = parseNetworkCaps(caps)
        val (charging, pct, hasBattery) = readBatteryFromIntentOrManager(null)
        return NetworkState(
            isConnected = connected,
            isVpnActive = vpnActive,
            isUnmetered = unmetered,
            isCharging = charging,
            batteryPercent = pct,
            hasBattery = hasBattery
        )
    }

    private fun parseNetworkCaps(caps: NetworkCapabilities?): Triple<Boolean, Boolean, Boolean> {
        if (caps == null) return Triple(false, false, false)
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val notSuspended = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
        val connected = hasInternet && isValidated && notSuspended
        val unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val vpnActive = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && connected
        return Triple(connected, unmetered, vpnActive)
    }

    private fun readBatteryFromIntentOrManager(intent: Intent?): Triple<Boolean, Int, Boolean> {
        val batteryIntent = intent?.takeIf { it.action == Intent.ACTION_BATTERY_CHANGED }
            ?: runCatching {
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }.getOrNull()
        if (batteryIntent != null) {
            val present = batteryIntent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)
            if (!present) {
                return Triple(true, 100, false)
            }
            val level = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val status = batteryIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            val pct = if (level in 0..1000 && scale > 0) {
                ((level * 100L) / scale).toInt().coerceIn(0, 100)
            } else {
                val raw = runCatching { bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }
                    .getOrDefault(Int.MIN_VALUE)
                if (raw in 0..100) raw else return Triple(true, 100, false)
            }
            return Triple(charging, pct, true)
        }
        val rawPct = runCatching { bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }
            .getOrDefault(Int.MIN_VALUE)
        if (rawPct !in 0..100) {
            // Battery-less hardware (e.g. Android TV boxes) reports Int.MIN_VALUE.
            return Triple(true, 100, false)
        }
        val charging = runCatching { bm.isCharging }.getOrDefault(false)
        return Triple(charging, rawPct, true)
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
                (chargingOnly && net.hasBattery && !net.isCharging) ||
                (pauseOnLowBattery && net.hasBattery && net.batteryPercent < 15 && !net.isCharging)

        fun openVpnSettings(context: Context) {
            val intent = Intent(Settings.ACTION_VPN_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }
}
