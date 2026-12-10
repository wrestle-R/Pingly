/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.pingora

import android.content.Context
import androidx.core.content.edit
import go.Seq
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.kde.kdeconnect.BackgroundService
import org.kde.kdeconnect.tailnet.mobile.Mobile
import org.kde.kdeconnect.tailnet.mobile.Node

internal object EmbeddedTailnet {
    enum class Status { DISCONNECTED, CONNECTING, CONNECTED, PAIR_READY, PAIR_UNAVAILABLE, UNAVAILABLE }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val currentStatus = MutableStateFlow(Status.DISCONNECTED)
    val status = currentStatus.asStateFlow()

    private var node: Node? = null

    fun connect(context: Context, setupCode: String) {
        val app = context.applicationContext
        scope.launch {
            mutex.withLock {
                start(app, setupCode.trim())
            }
        }
    }

    fun acknowledgePairing() {
        currentStatus.compareAndSet(Status.PAIR_READY, Status.CONNECTED)
    }

    fun resume(context: Context) {
        val app = context.applicationContext
        scope.launch {
            mutex.withLock {
                if (node == null && settings(app).getBoolean("enabled", false)) start(app, "")
            }
        }
    }

    fun stop(context: Context, userRequested: Boolean = false) {
        val app = context.applicationContext
        scope.launch {
            mutex.withLock {
                if (userRequested) settings(app).edit { putBoolean("enabled", false) }
                runCatching { node?.close() }
                node = null
                currentStatus.value = Status.DISCONNECTED
            }
        }
    }

    private fun start(context: Context, code: String) {
        currentStatus.value = Status.CONNECTING
        var candidate: Node? = null
        try {
            Seq.setContext(context)
            val prefs = settings(context)
            val name = prefs.getString("node_name", null) ?: "pingly-android-${UUID.randomUUID().toString().take(12)}".also {
                prefs.edit(commit = true) { putString("node_name", it) }
            }
            val pairing = if (code.startsWith("pingly-pair1.")) Mobile.parsePairing(code) else null
            val opened = node ?: Mobile.open(File(context.noBackupFilesDir, "tailnet").absolutePath, name).also {
                candidate = it
                if (pairing == null) {
                    it.connect(code)
                } else if (it.configured()) {
                    it.connect("")
                } else {
                    it.enrollPairing(pairing)
                }
            }
            prefs.edit { putBoolean("enabled", true) }
            node = opened
            if (pairing == null) {
                currentStatus.value = Status.CONNECTED
            } else {
                val connection = opened.dialPairing(pairing)
                val socket = Socket()
                var linked = false
                try {
                    socket.connect(InetSocketAddress("127.0.0.1", connection.port().toInt()), 5000)
                    socket.getOutputStream().apply {
                        write((connection.pass() + "\n").toByteArray(Charsets.US_ASCII))
                        flush()
                    }
                    linked = BackgroundService.instance?.connectRemotePairing(
                        socket, pairing.deviceID(), pairing.protocol().toInt(), pairing.fingerprint().hexToByteArray()
                    ) == true
                } finally {
                    if (!linked) socket.close()
                }
                currentStatus.value = if (linked) Status.PAIR_READY else Status.PAIR_UNAVAILABLE
            }
        } catch (_: Exception) {
            currentStatus.value = if (node != null) Status.PAIR_UNAVAILABLE else Status.UNAVAILABLE
        } catch (_: LinkageError) {
            currentStatus.value = Status.UNAVAILABLE
        } finally {
            if (node !== candidate) runCatching { candidate?.close() }
        }
    }

    private fun settings(context: Context) = context.getSharedPreferences("embedded_tailnet", Context.MODE_PRIVATE)
}
