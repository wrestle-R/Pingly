/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.backends.lan

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.core.content.edit
import org.kde.kdeconnect.helpers.TrustedDevices
import org.kde.kdeconnect.helpers.isCGNAT
import org.kde.kdeconnect.helpers.isTailscaleIpv6
import java.net.InetAddress

internal object PairedTailnetRoutes {
    private const val ADDRESS = "pingly_tailscale_address"

    fun remember(context: Context, deviceId: String, value: String?) {
        if (!TrustedDevices.isTrustedDevice(context, deviceId)) return
        val address = value?.let { parseAddress(it)?.hostAddress ?: return }
        val settings = TrustedDevices.getDeviceSettings(context, deviceId)
        if (settings.getString(ADDRESS, null) != address) {
            settings.edit { putString(ADDRESS, address) }
        }
    }

    fun address(context: Context, deviceId: String): InetAddress? {
        if (!TrustedDevices.isTrustedDevice(context, deviceId)) return null
        return TrustedDevices.getDeviceSettings(context, deviceId)
            .getString(ADDRESS, null)?.let(::parseAddress)
    }

    fun activeNetwork(context: Context): Network? {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = manager.activeNetwork ?: return null
        val capabilities = manager.getNetworkCapabilities(network) ?: return null
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
        val links = manager.getLinkProperties(network) ?: return null
        return network.takeIf { links.linkAddresses.any { it.address.isTailscaleIpv6 } }
    }

    internal fun parseAddress(value: String): InetAddress? {
        if (value.length !in 7..15 || value.any { it !in '0'..'9' && it != '.' }) return null
        val octets = value.split('.')
        if (octets.size != 4) return null
        val bytes = octets.map {
            val octet = it.toIntOrNull()?.takeIf { number -> number in 0..255 } ?: return null
            octet.toByte()
        }.toByteArray()
        return InetAddress.getByAddress(bytes).takeIf { it.isCGNAT }
    }
}
