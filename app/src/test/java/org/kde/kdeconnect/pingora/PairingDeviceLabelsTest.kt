/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.pingora

import org.junit.Assert.assertEquals
import org.junit.Test
import org.kde.kdeconnect.helpers.DeviceHelper
import org.kde.kdeconnect.ui.compose.model.device.DeviceUiModel
import org.kde.kdeconnect.ui.compose.screen.pairing.PairingUiState
import org.kde.kdeconnect.ui.compose.screen.pairing.withDevices

class PairingDeviceLabelsTest {
    @Test
    fun reconnectMovesOneIdentityBetweenGroupsAndKeepsDistinctEqualNames() {
        val initial = PairingUiState(true, true, true, true, emptyList(), emptyList(), emptyList())
        val saved = DeviceUiModel(id = "first-123456", name = "Linux", icon = 0, summaryRes = 0,
            isReachable = false, isPaired = true)
        val other = saved.copy(id = "second-123456")
        val online = saved.copy(isReachable = true)

        val connected = initial.withDevices(listOf(saved, other, online, online))
        assertEquals(listOf(online), connected.connected)
        assertEquals(listOf(other), connected.remembered)
        assertEquals(setOf(saved.id, other.id), connected.duplicateDeviceLabels.values.toSet())

        val offline = connected.withDevices(listOf(saved, other, online.copy(isPaired = false)))
        assertEquals(emptyList<DeviceUiModel>(), offline.connected)
        assertEquals(listOf(saved, other), offline.remembered)
        assertEquals(emptyList<DeviceUiModel>(), offline.available)
        assertEquals(connected, offline.withDevices(listOf(online, other, saved)))
    }

    @Test
    fun sameNamesKeepTheirOwnIdentitiesEvenWhenShortIdentifiersCollide() {
        val devices = mapOf(
            "connected-123456" to "Linux",
            "available-123456" to "linux",
            "offline-654321" to "Linux",
            "device-789012" to "Other device"
        )

        assertEquals(
            mapOf(
                "connected-123456" to "connected-123456",
                "available-123456" to "available-123456",
                "offline-654321" to "654321"
            ),
            DeviceHelper.duplicateDeviceLabels(devices)
        )
    }
}
