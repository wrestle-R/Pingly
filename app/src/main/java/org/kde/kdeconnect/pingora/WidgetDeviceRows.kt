/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.pingora

import org.kde.kdeconnect.Device

/** Group labels in the widget only. Every row still links to a specific paired identity. */
internal fun widgetDeviceRows(peers: List<Device>, preferredId: String?): List<Device> = peers
    .sortedWith(compareBy({ !it.isReachable }, { it.name.trim().lowercase() }, { it.deviceId != preferredId }, { it.deviceId }))
    .distinctBy { it.name.trim().lowercase().ifEmpty { it.deviceId } }
