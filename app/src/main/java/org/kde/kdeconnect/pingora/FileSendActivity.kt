/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.pingora

import android.app.KeyguardManager
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.helpers.DeviceHelper
import org.kde.kdeconnect.ui.MainActivity
import org.kde.kdeconnect_tp.R

/** Launch the system file picker and offer the selected file through the paired transfer session. */
class FileSendActivity : AppCompatActivity() {
    private var targetId: String? = null
    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val peer = targetId?.let { KdeConnect.getInstance().devices[it] }
        val bridge = peer?.getPlugin<BridgePlugin>()
        when {
            uri == null -> finish()
            isLocked() -> done(getString(R.string.pingora_file_send_locked))
            peer?.canBeClipboardLaptop != true || !peer.isReachable || bridge?.canSend("files") != true ->
                done(getString(R.string.pingora_file_send_unavailable))
            else -> lifecycleScope.launch {
                val status = withContext(Dispatchers.IO) {
                    bridge.files.offer(uri)
                    bridge.files.status
                }
                done(status)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        targetId = savedInstanceState?.getString("target")
        if (targetId == null) lifecycleScope.launch { lifecycle.withResumed { chooseLaptop() } }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("target", targetId)
        super.onSaveInstanceState(outState)
    }

    private fun chooseLaptop() {
        if (isLocked()) {
            done(getString(R.string.pingora_file_send_locked))
            return
        }
        val paired = KdeConnect.getInstance().devices.values.filter { it.canBeClipboardLaptop }
        val reachable = paired.filter { it.isReachable }.sortedWith(compareBy({ it.name.lowercase() }, { it.deviceId }))
        when {
            paired.isEmpty() -> MaterialAlertDialogBuilder(this).setTitle(R.string.pingora_file_send_widget)
                .setMessage(R.string.pingora_file_send_pair)
                .setPositiveButton(R.string.pingora_file_send_open_pingly) { _, _ ->
                    startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.FLAG_FORCE_OVERVIEW, true))
                    finish()
                }
                .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
                .setOnCancelListener { finish() }.show()
            reachable.isEmpty() -> done(getString(R.string.pingora_file_send_unavailable))
            reachable.size == 1 -> openPicker(reachable.single())
            else -> {
                val duplicateLabels = DeviceHelper.duplicateDeviceLabels(reachable.associate { it.deviceId to it.name })
                val labels = reachable.map { peer ->
                    val name = duplicateLabels[peer.deviceId]?.let {
                        getString(R.string.device_name_with_identity, peer.name, it)
                    } ?: peer.name
                    "$name · ${peer.connectionLabel}"
                }
                MaterialAlertDialogBuilder(this).setTitle(R.string.pingora_file_send_choose)
                    .setItems(labels.toTypedArray()) { _, index -> openPicker(reachable[index]) }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
                    .setOnCancelListener { finish() }.show()
            }
        }
    }

    private fun openPicker(peer: Device) {
        if (!peer.isReachable) {
            done(getString(R.string.pingora_file_send_unavailable))
            return
        }
        targetId = peer.deviceId
        pickFile.launch(arrayOf("*/*"))
    }

    private fun isLocked() = getSystemService(KeyguardManager::class.java).isDeviceLocked

    private fun done(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        finish()
    }
}
