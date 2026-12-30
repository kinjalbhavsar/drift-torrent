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
    val isVpnPresent: Boolean = false,
    val isUnmetered: Boolean = false,
    val isCharging: Boolean = false,
    val batteryPercent: Int = 100,
    val hasBattery: Boolean = true
)

/**
 * Monitors Android ConnectivityManager (`activeNetwork` VPN check) and power/battery broadcasts.
 *
 * State transitions are serialized under [stateLock]. Once the [ConnectivityManager.NetworkCallback]
 * is registered, it is the sole writer of network/VPN state so [refreshAndGet] cannot overwrite a
 * concurrent VPN drop or defeat fail-closed behavior if callback registration failed.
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
    @Volatile
    private var networkRegistered = false
    private var callbackEventSeq = 0L
    private var powerRegistered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
            updateNetworkState(caps, fromCallback = true)
        }

        override fun onLost(network: Network) {
            updateNetworkState(null, fromCallback = true)
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            updateNetworkState(caps, fromCallback = true)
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
        val seqBeforeRegister = synchronized(stateLock) { callbackEventSeq }
        var registrationFailed = false
        val needNetworkReg = synchronized(stateLock) { !networkRegistered }
        if (needNetworkReg) {
            val ok = runCatching {
                cm.registerDefaultNetworkCallback(callback)
            }.isSuccess
            if (ok) {
                synchronized(stateLock) { networkRegistered = true }
            } else {
                registrationFailed = true
            }
        }
        val needPowerReg = synchronized(stateLock) { !powerRegistered }
        if (needPowerReg) {
            runCatching {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_POWER_CONNECTED)
                    addAction(Intent.ACTION_POWER_DISCONNECTED)
                    addAction(Intent.ACTION_BATTERY_LOW)
                    addAction(Intent.ACTION_BATTERY_OKAY)
                    addAction(Intent.ACTION_BATTERY_CHANGED)
                }
                context.registerReceiver(powerReceiver, filter)
                synchronized(stateLock) { powerRegistered = true }
            }
        }
        if (registrationFailed) {
            // Fail closed if we cannot observe network transitions.
            applyTransition { prev ->
                prev.copy(
                    isConnected = false,
                    isVpnActive = false,
                    isVpnPresent = false,
                    isUnmetered = false
                )
            }
        } else {
            // Seed initial snapshot ONLY if no callback event raced ahead of this seed.
            val caps = runCatching {
                cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            }.getOrNull()
            updateNetworkState(caps, fromCallback = false, onlyIfSeqEquals = seqBeforeRegister)
            updateBatteryState(null)
        }
    }

    fun stop() {
        val hadNetwork = synchronized(stateLock) {
            val prev = networkRegistered
            networkRegistered = false
            prev
        }
        if (hadNetwork) {
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
        val hadPower = synchronized(stateLock) {
            val prev = powerRegistered
            powerRegistered = false
            prev
        }
        if (hadPower) {
            runCatching { context.unregisterReceiver(powerReceiver) }
        }
        onStateChanged = null
        onVpnDroppedImmediate = null
    }

    /**
     * Refreshes battery state without overwriting network/VPN state owned by [NetworkCallback].
     * When network callback registration has failed, stays strictly fail-closed.
     */
    fun refreshAndGet(): NetworkState {
        val (charging, pct, hasBattery) = readBatteryFromIntentOrManager(null)
        val isNetRegistered = synchronized(stateLock) { networkRegistered }
        if (!isNetRegistered) {
            return applyTransition { prev ->
                prev.copy(
                    isConnected = false,
                    isVpnActive = false,
                    isVpnPresent = false,
                    isUnmetered = false,
                    isCharging = charging,
                    batteryPercent = pct,
                    hasBattery = hasBattery
                )
            }
        }
        return applyTransition { prev ->
            prev.copy(
                isCharging = charging,
                batteryPercent = pct,
                hasBattery = hasBattery
            )
        }
    }

    private fun updateNetworkState(
        caps: NetworkCapabilities?,
        fromCallback: Boolean,
        onlyIfSeqEquals: Long? = null
    ) {
        val parsed = parseNetworkCaps(caps)
        val prev: NetworkState
        val next: NetworkState
        val vpnDropped: Boolean
        val relevantChanged: Boolean
        synchronized(stateLock) {
            if (onlyIfSeqEquals != null && callbackEventSeq != onlyIfSeqEquals) {
                return
            }
            if (fromCallback) {
                callbackEventSeq++
            }
            prev = _state.value
            next = prev.copy(
                isConnected = parsed.connected,
                isVpnActive = parsed.vpnActive,
                isVpnPresent = parsed.vpnPresent,
                isUnmetered = parsed.unmetered
            )
            if (next != prev) {
                _state.value = next
            }
            vpnDropped = prev.isVpnActive && !next.isVpnActive
            relevantChanged =
                prev.isConnected != next.isConnected ||
                    prev.isVpnActive != next.isVpnActive ||
                    prev.isVpnPresent != next.isVpnPresent ||
                    prev.isUnmetered != next.isUnmetered
        }
        if (vpnDropped) {
            onVpnDroppedImmediate?.invoke()
        }
        if (relevantChanged) {
            onStateChanged?.invoke(next)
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
                    prev.isVpnPresent != next.isVpnPresent ||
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
        val parsed = parseNetworkCaps(caps)
        val (charging, pct, hasBattery) = readBatteryFromIntentOrManager(null)
        return NetworkState(
            isConnected = parsed.connected,
            isVpnActive = parsed.vpnActive,
            isVpnPresent = parsed.vpnPresent,
            isUnmetered = parsed.unmetered,
            isCharging = charging,
            batteryPercent = pct,
            hasBattery = hasBattery
        )
    }

    internal data class ParsedNetworkCaps(
        val connected: Boolean,
        val unmetered: Boolean,
        val vpnPresent: Boolean,
        val vpnActive: Boolean
    )

    private fun parseNetworkCaps(caps: NetworkCapabilities?): ParsedNetworkCaps {
        if (caps == null) return ParsedNetworkCaps(false, false, false, false)
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val notSuspended = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
        val connected = hasInternet && notSuspended
        val unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val vpnPresent = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val vpnActive = vpnPresent && connected
        return ParsedNetworkCaps(connected, unmetered, vpnPresent, vpnActive)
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
            val plugged = batteryIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL ||
                plugged != 0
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
        fun isVpnActiveSnapshot(context: Context): Boolean = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } ?: return false
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val notSuspended = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
            val vpnPresent = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            vpnPresent && hasInternet && notSuspended
        }.getOrDefault(false)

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
