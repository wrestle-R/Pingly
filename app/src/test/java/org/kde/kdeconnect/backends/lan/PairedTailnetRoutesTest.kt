/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.backends.lan

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.kde.kdeconnect.helpers.TrustedDevices
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PairedTailnetRoutesTest {
    @Test
    fun `route stays with its pairing and is discarded when unpaired`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val first = "first-pairing"
        val second = "second-pairing"
        PairedTailnetRoutes.remember(context, first, "100.64.1.2")
        TrustedDevices.addTrustedDevice(context, first)
        TrustedDevices.addTrustedDevice(context, second)
        assertNull(PairedTailnetRoutes.address(context, first))

        PairedTailnetRoutes.remember(context, first, "100.64.1.2")
        PairedTailnetRoutes.remember(context, first, "untrusted.example")
        assertEquals("100.64.1.2", PairedTailnetRoutes.address(context, first)?.hostAddress)
        assertNull(PairedTailnetRoutes.address(context, second))

        TrustedDevices.removeTrustedDevice(context, first)
        TrustedDevices.addTrustedDevice(context, first)
        assertNull(PairedTailnetRoutes.address(context, first))
    }
}
