package dev.drift.torrent

import dev.drift.torrent.platform.NetworkGuard
import dev.drift.torrent.platform.NetworkState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
