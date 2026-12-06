/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Handles rejection from the current pairing notification. */
class PairingActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != REJECT) return
        val deviceId = intent.getStringExtra(DEVICE_ID) ?: return
        val token = intent.getStringExtra(TOKEN) ?: return
        KdeConnect.getInstance().getDevice(deviceId)?.rejectPairingNotification(token)
    }

    companion object {
        private const val REJECT = "org.kde.kdeconnect.PAIRING_REJECTED"
        private const val DEVICE_ID = "deviceId"
        private const val TOKEN = "token"

        internal fun rejectIntent(context: Context, deviceId: String, token: String): Intent =
            Intent(context, PairingActionReceiver::class.java).apply {
                action = REJECT
                // Android compares PendingIntent identifiers without considering extras.
                data = android.net.Uri.Builder().scheme("pingly").authority("pairing").appendPath(deviceId).build()
                putExtra(DEVICE_ID, deviceId)
                putExtra(TOKEN, token)
            }
    }
}
