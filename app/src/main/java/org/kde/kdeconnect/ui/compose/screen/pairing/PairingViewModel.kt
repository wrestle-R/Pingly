/*
 * SPDX-FileCopyrightText: 2026 Saul Cintero Chocarro <scintero@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.ui.compose.screen.pairing

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.kde.kdeconnect.BackgroundService
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.ui.compose.extensions.device.toUiModel

class PairingViewModel(application: Application) : AndroidViewModel(application) {

    private val _pairingUiState = MutableStateFlow(
        value = PairingUiState(
            isWifiAvailable = false,
            hasNotificationsPermission = false,
            hasLocalNetworkPermission = false,
            isTrustedNetwork = false,
            connected = emptyList(),
            available = emptyList(),
            remembered = emptyList()
        )
    )
    val pairingUiState: StateFlow<PairingUiState> = _pairingUiState.asStateFlow()

    private var allDevices: List<Device> = emptyList()

    fun getDeviceById(deviceId: String): Device? =
        allDevices.find { device -> device.deviceId == deviceId }

    fun updateConnectivity(
        isWifiAvailable: Boolean,
        isTrustedNetwork: Boolean
    ) {
        _pairingUiState.update {
            it.copy(
                isWifiAvailable = isWifiAvailable,
                isTrustedNetwork = isTrustedNetwork
            )
        }
    }

    fun updatePermissions(
        hasNotificationsPermission: Boolean,
        hasLocalNetworkPermission: Boolean,
    ) {
        _pairingUiState.update {
            it.copy(
                hasNotificationsPermission = hasNotificationsPermission,
                hasLocalNetworkPermission = hasLocalNetworkPermission,
            )
        }
    }

    fun updateDevices(devices: Collection<Device>) {
        val deviceList = devices.toList()
        allDevices = deviceList
        val snapshot = deviceList.map { it.toUiModel() }
        _pairingUiState.update { it.withDevices(snapshot) }
    }

    fun onRefresh() {
        if (_pairingUiState.value.isRefreshing) return
        _pairingUiState.update { uiState -> uiState.copy(isRefreshing = true) }

        BackgroundService.ForceRefreshConnections(context = getApplication())

        viewModelScope.launch {
            delay(timeMillis = 1500)
            _pairingUiState.update { uiState -> uiState.copy(isRefreshing = false) }
        }
    }
}
