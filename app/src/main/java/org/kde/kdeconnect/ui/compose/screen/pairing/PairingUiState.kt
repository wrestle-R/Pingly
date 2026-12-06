/*
 * SPDX-FileCopyrightText: 2026 Saul Cintero Chocarro <scintero@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.ui.compose.screen.pairing

import org.kde.kdeconnect.helpers.DeviceHelper
import org.kde.kdeconnect.ui.compose.model.device.DeviceUiModel

data class PairingUiState(
    val isWifiAvailable: Boolean,
    val hasNotificationsPermission: Boolean,
    val hasLocalNetworkPermission: Boolean,
    val isTrustedNetwork: Boolean,
    val connected: List<DeviceUiModel>,
    val available: List<DeviceUiModel>,
    val remembered: List<DeviceUiModel>,
    val isRefreshing: Boolean = false,
    val duplicateDeviceLabels: Map<String, String> = emptyMap()
)

internal fun PairingUiState.withDevices(devices: Collection<DeviceUiModel>): PairingUiState {
    val visible = devices
        .sortedWith(compareByDescending<DeviceUiModel> { it.isPaired }.thenByDescending { it.isReachable })
        .distinctBy { it.id }
        .filter { it.isPaired || it.isReachable }
    return copy(
        connected = visible.filter { it.isPaired && it.isReachable },
        available = visible.filter { !it.isPaired }.sortedByDescending { it.hasIncomingRequest },
        remembered = visible.filter { it.isPaired && !it.isReachable },
        duplicateDeviceLabels = DeviceHelper.duplicateDeviceLabels(visible.associate { it.id to it.name }),
    )
}
