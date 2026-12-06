/*
 * SPDX-FileCopyrightText: 2026 Saul Cintero Chocarro <scintero@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.ui.compose.screen.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import org.kde.kdeconnect.PairingHandler
import org.kde.kdeconnect.ui.compose.KdeTheme
import org.kde.kdeconnect.ui.compose.components.KdeBodyMediumText
import org.kde.kdeconnect.ui.compose.components.KdeThemePreviews
import org.kde.kdeconnect_tp.R

@Composable
fun DevicePairingScreen(
    pairStatus: PairingHandler.PairState,
    verificationKey: String,
    pairMessage: String? = null,
    onRequestPairing: () -> Unit,
    onAcceptPairing: () -> Unit,
    onRejectPairing: () -> Unit
) {
    DevicePairingScreenContent(
        pairStatus = pairStatus,
        verificationKey = verificationKey,
        pairMessage = pairMessage,
        onRequestPairing = onRequestPairing,
        onAcceptPairing = onAcceptPairing,
        onRejectPairing = onRejectPairing
    )
}

@Composable
private fun DevicePairingScreenContent(
    pairStatus: PairingHandler.PairState,
    verificationKey: String,
    pairMessage: String? = null,
    onRequestPairing: () -> Unit,
    onAcceptPairing: () -> Unit,
    onRejectPairing: () -> Unit
) {
    val incoming = pairStatus == PairingHandler.PairState.RequestedByPeer
    val outgoing = pairStatus == PairingHandler.PairState.Requested
    var codesMatch by remember(pairStatus, verificationKey) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(when {
                incoming -> R.string.pairing_request_received
                outgoing -> R.string.pairing_waiting
                else -> R.string.device_not_paired
            }),
            style = MaterialTheme.typography.headlineSmall
        )
        if (pairMessage != null) {
            Text(pairMessage, color = MaterialTheme.colorScheme.error)
        }

        if (!incoming && !outgoing) {
            KdeBodyMediumText(stringResource(R.string.pairing_request_help))
            Button(onClick = onRequestPairing, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.request_pairing))
            }
        }

        if (incoming || outgoing) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    KdeBodyMediumText(stringResource(R.string.pairing_code_label))
                    if (verificationKey.isNotBlank()) {
                        Text(
                            text = verificationKey,
                            style = MaterialTheme.typography.headlineMedium,
                            fontFamily = FontFamily.Monospace
                        )
                        KdeBodyMediumText(stringResource(R.string.pairing_compare_codes))
                    } else {
                        KdeBodyMediumText(
                            text = stringResource(R.string.pairing_code_unavailable),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        if (outgoing) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = onRejectPairing, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.cancel))
            }
        }

        if (incoming) {
            Row(
                modifier = Modifier.fillMaxWidth().toggleable(
                    value = codesMatch,
                    enabled = verificationKey.isNotBlank(),
                    role = Role.Checkbox,
                    onValueChange = { codesMatch = it }
                ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(checked = codesMatch, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                Text(stringResource(R.string.pairing_code_matches))
            }
            Button(
                onClick = {
                    codesMatch = false
                    onAcceptPairing()
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = codesMatch && verificationKey.isNotBlank()
            ) {
                Text(stringResource(R.string.pairing_accept))
            }
            OutlinedButton(onClick = onRejectPairing, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.pairing_reject))
            }
        }
    }
}

@KdeThemePreviews
@Composable
private fun DevicePairingScreenNotPairedPreview() {
    KdeTheme(context = LocalContext.current) {
        DevicePairingScreenContent(
            pairStatus = PairingHandler.PairState.NotPaired,
            verificationKey = "",
            onRequestPairing = { /* Do nothing */ },
            onAcceptPairing = { /* Do nothing */ },
            onRejectPairing = { /* Do nothing */ }
        )
    }
}

@KdeThemePreviews
@Composable
private fun DevicePairingScreenRequestedPreview() {
    KdeTheme(context = LocalContext.current) {
        DevicePairingScreenContent(
            pairStatus = PairingHandler.PairState.Requested,
            verificationKey = "123456",
            onRequestPairing = { /* Do nothing */ },
            onAcceptPairing = { /* Do nothing */ },
            onRejectPairing = { /* Do nothing */ }
        )
    }
}

@KdeThemePreviews
@Composable
private fun DevicePairingScreenRequestedByPeerPreview() {
    KdeTheme(context = LocalContext.current) {
        DevicePairingScreenContent(
            pairStatus = PairingHandler.PairState.RequestedByPeer,
            verificationKey = "123456",
            onRequestPairing = { /* Do nothing */ },
            onAcceptPairing = { /* Do nothing */ },
            onRejectPairing = { /* Do nothing */ }
        )
    }
}
