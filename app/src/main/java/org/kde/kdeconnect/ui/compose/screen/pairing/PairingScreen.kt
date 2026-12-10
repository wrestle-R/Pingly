/*
 * SPDX-FileCopyrightText: 2026 Saul Cintero Chocarro <scintero@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.ui.compose.screen.pairing

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import org.kde.kdeconnect.extensions.safeDrawingBottomPadding
import org.kde.kdeconnect.ui.compose.KdeTheme
import org.kde.kdeconnect.ui.compose.components.KdeBodyMediumText
import org.kde.kdeconnect.ui.compose.components.KdeBodySmallText
import org.kde.kdeconnect.ui.compose.components.KdeCard
import org.kde.kdeconnect.ui.compose.components.KdeThemePreviews
import org.kde.kdeconnect.ui.compose.components.KdeTitleMediumText
import org.kde.kdeconnect.ui.compose.components.SectionHeader
import org.kde.kdeconnect.ui.compose.model.device.DeviceUiModel
import org.kde.kdeconnect_tp.R

@Composable
fun PairingScreen(
    uiState: PairingUiState,
    onClick: (String) -> Unit,
    onWifiSettingsClick: () -> Unit = {},
    onNotificationSettingsClick: () -> Unit = {},
    onLocalNetworkPermissionClick: () -> Unit = {},
    onRefresh: () -> Unit = {},
    onConnectionHealth: () -> Unit = {},
    onTailscaleSetup: () -> Unit = {}
) {
    val lazyListState = rememberLazyListState()
    val pullRefreshState = rememberPullToRefreshState()

    PairingScreenContent(
        lazyListState = lazyListState,
        pullRefreshState = pullRefreshState,
        uiState = uiState,
        onClick = onClick,
        onWifiSettingsClick = onWifiSettingsClick,
        onNotificationSettingsClick = onNotificationSettingsClick,
        onLocalNetworkPermissionClick = onLocalNetworkPermissionClick,
        onRefresh = onRefresh,
        onConnectionHealth = onConnectionHealth,
        onTailscaleSetup = onTailscaleSetup
    )
}

@Composable
private fun PairingScreenContent(
    lazyListState: LazyListState,
    pullRefreshState: PullToRefreshState,
    uiState: PairingUiState,
    onClick: (String) -> Unit,
    onWifiSettingsClick: () -> Unit,
    onNotificationSettingsClick: () -> Unit,
    onLocalNetworkPermissionClick: () -> Unit,
    onRefresh: () -> Unit = {},
    onConnectionHealth: () -> Unit = {},
    onTailscaleSetup: () -> Unit = {}
) {
    var showSaved by rememberSaveable { mutableStateOf(false) }
    val empty = uiState.connected.isEmpty() && uiState.available.isEmpty()
    PullToRefreshBox(
        isRefreshing = uiState.isRefreshing,
        onRefresh = onRefresh,
        state = pullRefreshState
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
            contentPadding = safeDrawingBottomPadding(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            state = lazyListState
        ) {
            if (empty) {
                item(key = "setup") {
                    Card(modifier = Modifier.fillMaxWidth().padding(top = 16.dp)) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.pairing_setup_title),
                                style = MaterialTheme.typography.headlineSmall
                            )
                            KdeBodyMediumText(stringResource(R.string.pairing_setup_body))
                            if (uiState.hasLocalNetworkPermission) {
                                FilledTonalButton(
                                    modifier = Modifier.fillMaxWidth(),
                                    enabled = !uiState.isRefreshing,
                                    onClick = onRefresh
                                ) {
                                    Text(stringResource(
                                        if (uiState.isRefreshing) R.string.pairing_scanning else R.string.pairing_scan
                                    ))
                                }
                            } else {
                                FilledTonalButton(modifier = Modifier.fillMaxWidth(), onClick = onLocalNetworkPermissionClick) {
                                    Text(stringResource(R.string.pairing_allow_network))
                                }
                            }
                            TextButton(onClick = onTailscaleSetup) {
                                Text(stringResource(R.string.pingly_tailnet_title))
                            }
                            TextButton(onClick = onConnectionHealth) {
                                Text(stringResource(R.string.connection_health_title))
                            }
                        }
                    }
                }
            } else {
                item(key = "tailscale") {
                    TextButton(onClick = onTailscaleSetup) {
                        Text(stringResource(R.string.pingly_tailnet_title))
                    }
                }
            }
            item(key = "notices") {
                PairingExplanations(
                    uiState = uiState,
                    onWifiSettingsClick = onWifiSettingsClick,
                    onNotificationSettingsClick = onNotificationSettingsClick,
                    onLocalNetworkPermissionClick = onLocalNetworkPermissionClick
                )
            }
            if (uiState.connected.isNotEmpty()) {
                item { SectionHeader(stringResource(R.string.category_connected_devices)) }
                itemsIndexed(uiState.connected, key = { _, device -> device.id }) { _, device ->
                    CardContent(device, uiState.duplicateDeviceLabels[device.id], onClick)
                }
            }
            if (uiState.available.isNotEmpty()) {
                item { SectionHeader(stringResource(R.string.category_not_paired_devices)) }
                itemsIndexed(uiState.available, key = { _, device -> device.id }) { _, device ->
                    CardContent(device, uiState.duplicateDeviceLabels[device.id], onClick)
                }
            }
            if (uiState.remembered.isNotEmpty()) {
                item(key = "saved") {
                    Column {
                        SectionHeader(stringResource(R.string.pairing_saved_offline, uiState.remembered.size))
                        TextButton(onClick = { showSaved = !showSaved }, modifier = Modifier.padding(start = 4.dp)) {
                            Text(stringResource(
                                if (showSaved) R.string.pairing_hide_saved else R.string.pairing_show_saved
                            ))
                        }
                    }
                }
                if (showSaved) {
                    itemsIndexed(uiState.remembered, key = { _, device -> device.id }) { _, device ->
                        CardContent(device, uiState.duplicateDeviceLabels[device.id], onClick)
                    }
                }
            }
        }
    }
}

@Composable
private fun PairingExplanations(
    uiState: PairingUiState,
    onWifiSettingsClick: () -> Unit,
    onNotificationSettingsClick: () -> Unit,
    onLocalNetworkPermissionClick: () -> Unit
) {
    val hasLiveDevices = uiState.available.isNotEmpty() || uiState.connected.isNotEmpty()
    Column(modifier = Modifier.padding(horizontal = 8.dp)) {
        if (hasLiveDevices && !uiState.hasLocalNetworkPermission) {
            KdeBodyMediumText(stringResource(R.string.pairing_missing_local_network_permission))
            TextButton(onClick = onLocalNetworkPermissionClick) {
                Text(stringResource(R.string.pairing_allow_network))
            }
        }
        if (uiState.duplicateDeviceLabels.isNotEmpty()) {
            KdeBodyMediumText(stringResource(R.string.pairing_duplicate_names), Modifier.padding(vertical = 8.dp))
        }
        if (uiState.hasLocalNetworkPermission && !uiState.isTrustedNetwork && uiState.isWifiAvailable) {
            KdeBodyMediumText(stringResource(R.string.on_non_trusted_message), Modifier.padding(top = 8.dp))
        }
        if (uiState.hasLocalNetworkPermission && !uiState.isWifiAvailable && !hasLiveDevices) {
            TextButton(onClick = onWifiSettingsClick) {
                Text(stringResource(R.string.pairing_open_wifi))
            }
        }
        if (!uiState.hasNotificationsPermission) {
            KdeBodyMediumText(
                stringResource(R.string.pairing_notifications_rationale),
                Modifier.padding(top = 8.dp)
            )
            TextButton(onClick = onNotificationSettingsClick) {
                Text(stringResource(R.string.pairing_allow_notifications))
            }
        }
    }
}

@Composable
private fun CardContent(device: DeviceUiModel, identity: String?, onClick: (String) -> Unit) {
    KdeCard(
        modifier = Modifier.fillMaxWidth(),
        content = {
            Row(
                modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 56.dp)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (device.icon > 0) {
                    Image(
                        imageVector = ImageVector.vectorResource(id = device.icon),
                        contentDescription = null,
                        colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onSurfaceVariant),
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(Modifier.width(12.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    KdeTitleMediumText(text = device.name, color = MaterialTheme.colorScheme.onSurface)
                    if (device.hasIncomingRequest) {
                        KdeBodySmallText(
                            stringResource(R.string.pairing_review),
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    if (identity != null) {
                        KdeBodySmallText(stringResource(R.string.pairing_identity_label, identity))
                    }
                    if (device.summaryRes > 0) {
                        KdeBodySmallText(
                            stringResource(device.summaryRes),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        },
        onClick = { onClick(device.id) }
    )
}

@KdeThemePreviews
@Composable
private fun PreviewCompose() {
    KdeTheme(context = LocalContext.current) {
        val lazyListState = rememberLazyListState()
        val pullRefreshState = rememberPullToRefreshState()

        PairingScreenContent(
            lazyListState = lazyListState,
            pullRefreshState = pullRefreshState,
            uiState = PairingUiState(
                isWifiAvailable = true,
                hasNotificationsPermission = true,
                hasLocalNetworkPermission = true,
                isTrustedNetwork = true,
                connected = emptyList(),
                available = listOf(
                    DeviceUiModel(
                        id = "_2504584b_6aa2_3cd6_bd1b_5e958aa6cd23_",
                        icon = R.drawable.ic_device_laptop_32dp,
                        name = "Device 1",
                        summaryRes = 0,
                        isReachable = true,
                        isPaired = false
                    ), DeviceUiModel(
                        id = "_2504584b_6aa2_3cd6_bd1b_5e958aa6cd24_",
                        icon = R.drawable.ic_device_desktop_32dp,
                        name = "Device 2",
                        summaryRes = R.string.protocol_version_newer,
                        isReachable = true,
                        isPaired = false
                    )
                ),
                remembered = emptyList(),
                isRefreshing = false
            ),
            onClick = { /* Do nothing */ },
            onWifiSettingsClick = { /* Do nothing */ },
            onNotificationSettingsClick = { /* Do nothing */ },
            onLocalNetworkPermissionClick = { /* Do nothing */ },
            onRefresh = { /* Do nothing */ }
        )
    }
}
