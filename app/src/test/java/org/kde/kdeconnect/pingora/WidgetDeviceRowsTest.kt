/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.pingora

import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test
import org.kde.kdeconnect.Device

class WidgetDeviceRowsTest {
    @Test fun widgetShowsOneRowPerNameAndUsesTheReachableIdentity() {
        val stale = peer("old-id", " ArchLinux ", false)
        val connected = peer("current-id", "archlinux", true)
        val other = peer("other-id", "ThinkPad", false)

        assertEquals(listOf(connected, other), widgetDeviceRows(listOf(stale, other, connected), preferredId = stale.deviceId))
    }

    @Test fun widgetKeepsItsPreferredIdentityWhenBothSameNameDevicesAreReachable() {
        val first = peer("a-id", "archlinux", true)
        val preferred = peer("b-id", "ArchLinux", true)

        assertEquals(listOf(preferred), widgetDeviceRows(listOf(first, preferred), preferredId = preferred.deviceId))
    }

    private fun peer(id: String, displayName: String, reachable: Boolean): Device = mockk {
        every { deviceId } returns id
        every { name } returns displayName
        every { isReachable } returns reachable
    }
}
