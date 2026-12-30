package dev.drift.torrent

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.NetworkCapabilities
import android.os.BatteryManager
import dev.drift.torrent.platform.NetworkGuard
import dev.drift.torrent.platform.NetworkState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class NetworkGuardTest {
    @Test
    fun evaluatesVpnKillSwitchStrictly() {
        assertTrue(NetworkGuard.evaluateVpnBlocked(true, NetworkState(isConnected = true, isVpnActive = false)))
        assertFalse(NetworkGuard.evaluateVpnBlocked(true, NetworkState(isConnected = true, isVpnActive = true)))
        assertFalse(NetworkGuard.evaluateVpnBlocked(false, NetworkState(isConnected = true, isVpnActive = false)))
    }

    @Test
    fun evaluatesPowerAndMeteredConstraints() {
        val meteredLow = NetworkState(isConnected = true, isUnmetered = false, isCharging = false, batteryPercent = 10)
        assertTrue(NetworkGuard.evaluatePowerBlocked(wifiOnly = true, chargingOnly = false, pauseOnLowBattery = false, net = meteredLow))
        assertTrue(NetworkGuard.evaluatePowerBlocked(wifiOnly = false, chargingOnly = true, pauseOnLowBattery = false, net = meteredLow))
        assertTrue(NetworkGuard.evaluatePowerBlocked(wifiOnly = false, chargingOnly = false, pauseOnLowBattery = true, net = meteredLow))

        val chargingLow = meteredLow.copy(isCharging = true, isUnmetered = true)
        assertFalse(NetworkGuard.evaluatePowerBlocked(wifiOnly = true, chargingOnly = true, pauseOnLowBattery = true, net = chargingLow))

        val batteryLessTv = NetworkState(isConnected = true, isUnmetered = true, isCharging = false, batteryPercent = 0, hasBattery = false)
        assertFalse(NetworkGuard.evaluatePowerBlocked(wifiOnly = true, chargingOnly = true, pauseOnLowBattery = true, net = batteryLessTv))
    }

    @Test
    fun refreshAndGetStaysFailClosedBeforeCallbackRegistered() {
        val context: Context = RuntimeEnvironment.getApplication()
        val guard = NetworkGuard(context)
        val refreshed = guard.refreshAndGet()
        assertFalse(refreshed.isConnected)
        assertFalse(refreshed.isVpnActive)
        assertFalse(refreshed.isVpnPresent)
        assertFalse(refreshed.isUnmetered)
    }

    @Test
    fun vpnActiveDoesNotRequireValidatedCapability() {
        val caps = ShadowNetworkCapabilities.newInstance()
        val shadowCaps = org.robolectric.Shadows.shadowOf(caps)
        shadowCaps.addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowCaps.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowCaps.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
        // Intentionally omit NET_CAPABILITY_VALIDATED.
        val method = NetworkGuard::class.java.getDeclaredMethod("parseNetworkCaps", NetworkCapabilities::class.java)
        method.isAccessible = true
        val context: Context = RuntimeEnvironment.getApplication()
        val guard = NetworkGuard(context)
        val parsed = method.invoke(guard, caps)
        val isVpnPresent = parsed.javaClass.getMethod("getVpnPresent").invoke(parsed) as Boolean
        val isVpnActive = parsed.javaClass.getMethod("getVpnActive").invoke(parsed) as Boolean
        val isConnected = parsed.javaClass.getMethod("getConnected").invoke(parsed) as Boolean
        assertTrue(isConnected)
        assertTrue(isVpnPresent)
        assertTrue(isVpnActive)
    }

    @Test
    fun extraPluggedNonZeroTreatsChargeLimitedDeviceAsCharging() {
        val context: Context = RuntimeEnvironment.getApplication()
        val sticky = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_PRESENT, true)
            putExtra(BatteryManager.EXTRA_LEVEL, 80)
            putExtra(BatteryManager.EXTRA_SCALE, 100)
            putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_NOT_CHARGING)
            putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_AC)
        }
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        context.sendStickyBroadcast(sticky)
        val guard = NetworkGuard(context)
        val state = guard.refreshAndGet()
        assertTrue(state.isCharging)
        assertTrue(state.hasBattery)
    }

    @Test
    fun isVpnActiveSnapshotReturnsFalseWhenNoVpnAndTrueWhenVpnPresent() {
        val context: Context = RuntimeEnvironment.getApplication()
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        val shadowCm = org.robolectric.Shadows.shadowOf(cm)
        shadowCm.setNetworkCapabilities(cm.activeNetwork, org.robolectric.shadows.ShadowNetworkCapabilities.newInstance().apply {
            val s = org.robolectric.Shadows.shadowOf(this)
            s.addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
        })
        assertFalse(NetworkGuard.isVpnActiveSnapshot(context))

        val vpnCaps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance().apply {
            val s = org.robolectric.Shadows.shadowOf(this)
            s.addTransportType(android.net.NetworkCapabilities.TRANSPORT_VPN)
            s.addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            s.addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
        }
        shadowCm.setNetworkCapabilities(cm.activeNetwork, vpnCaps)
        assertTrue(NetworkGuard.isVpnActiveSnapshot(context))
    }
}
