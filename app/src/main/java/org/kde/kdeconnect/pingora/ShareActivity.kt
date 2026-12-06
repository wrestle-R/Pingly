/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.pingora

import android.app.KeyguardManager
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import org.json.JSONObject
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.helpers.DeviceHelper
import org.kde.kdeconnect_tp.R

/** Explicit destination choice; receiving an exported share intent never sends by itself. */
class ShareActivity : AppCompatActivity() {
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        val layout=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setPadding(32,48,32,32)}
        setContentView(layout)
        val status=TextView(this).apply {text="Choose a paired device. Enable sharing on both devices first."};layout.addView(status)
        if(intent.action!=Intent.ACTION_SEND){status.text="Only single-item shares are supported.";return}
        val stream = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            ?: intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
        val authority = stream?.authority?.substringAfterLast('@')
        if (stream != null && (stream.scheme != "content" || authority.isNullOrEmpty() || authority == "$packageName.fileprovider")) {
            status.text = "Choose a file shared by another app."
            return
        }
        val text=intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        val devices = KdeConnect.getInstance().devices.values.filter { it.isPaired }
        if (stream != null && intent.type?.startsWith("image/") == true) {
            val laptop = clipboardLaptop(this, devices)
            val bridge = laptop?.getPlugin<BridgePlugin>()
            val blocked = when {
                laptop == null -> "Choose a clipboard laptop in Pingly Settings"
                bridge?.isReady != true -> "Clipboard laptop is offline"
                !bridge.canSend("clipboard") -> "Clipboard disabled"
                else -> bridge.clipboardImageSupport.blockedStatus
            }
            layout.addView(Button(this).apply {
                this.text = "Copy image to laptop clipboard"
                isEnabled = blocked == null
                setOnClickListener { sendImageToClipboard(stream, status) }
            })
            if (blocked != null) {
                status.text = "$blocked. Choose a laptop below to send the image as a file."
            }
        }
        val labels = DeviceHelper.duplicateDeviceLabels(devices.associate { it.deviceId to it.name })
        for (device in devices) {
            layout.addView(Button(this).apply {
                this.text = labels[device.deviceId]?.let {
                    getString(R.string.device_name_with_identity, device.name, it)
                } ?: device.name
                setOnClickListener {
                    val bridge=device.getPlugin<BridgePlugin>()
                    if(bridge==null){status.text="Device offline. Open Pingly on both devices.";return@setOnClickListener}
                    if(stream!=null) {Thread {bridge.files.offer(stream);runOnUiThread {status.text=bridge.files.status}}.start()}
                    else if(text!=null && BridgePlugin.validUrl(text) && bridge.canSend("files")) {bridge.send("url",JSONObject().put("url",text));status.text="Link queued for this connection."}
                    else if(text!=null && text.toByteArray(Charsets.UTF_8).size<=16384 && bridge.canSend("clipboard")) {bridge.send("clipboard",JSONObject().put("text",text));status.text="Text queued for clipboard sharing."}
                    else status.text="This share is unavailable. Check feature controls and content size."
                }
            })
        }
        layout.addView(Button(this).apply {this.text="Close";setOnClickListener {finish()}})
    }

    private fun sendImageToClipboard(image: Uri, status: TextView) {
        val peer = clipboardLaptop(this, KdeConnect.getInstance().devices.values)
        val bridge = peer?.getPlugin<BridgePlugin>()
        status.text = when {
            getSystemService(KeyguardManager::class.java).isDeviceLocked -> "Unlock to send"
            peer == null -> "Choose a clipboard laptop in Pingly Settings"
            bridge?.isReady != true -> "Clipboard laptop offline"
            !bridge.canSend("clipboard") -> "Clipboard disabled"
            bridge.clipboardImageSupport.blockedStatus != null -> bridge.clipboardImageSupport.blockedStatus.orEmpty()
            bridge.clipboard.busy -> "Already sending"
            else -> {
                val source = ClipData.newRawUri("Shared image", image)
                bridge.clipboard.send(source, sourceRead = {}) { result -> status.text = result }
                "Sending image to ${peer.name}…"
            }
        }
    }

}
