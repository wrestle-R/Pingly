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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.kde.kdeconnect.BackgroundService
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.helpers.TrustedDevices
import org.kde.kdeconnect.tailnet.mobile.Endpoint
import org.kde.kdeconnect.tailnet.mobile.Mobile
import org.kde.kdeconnect.tailnet.mobile.Node
import org.json.JSONObject

internal object EmbeddedTailnet {
    enum class Status { DISCONNECTED, CONNECTING, CONNECTED, PAIR_READY, PAIR_UNAVAILABLE, UNAVAILABLE }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val currentStatus = MutableStateFlow(Status.DISCONNECTED)
    val status = currentStatus.asStateFlow()

    private var node: Node? = null
    private var reconnectJob: Job? = null
    private var pendingApproval: Route? = null

    private data class Route(val peer: String, val address: String, val protocol: Int, val fingerprint: String) {
        val preferenceKey get() = "remote_route.$peer"
        fun encode() = JSONObject()
            .put("address", address)
            .put("protocol", protocol)
            .put("fingerprint", fingerprint)
            .toString()
    }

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

    fun pairingFinished(context: Context, peer: String, approved: Boolean) {
        val app = context.applicationContext
        scope.launch {
            mutex.withLock {
                val route = pendingApproval?.takeIf { it.peer == peer } ?: return@withLock
                pendingApproval = null
                if (approved && TrustedDevices.isTrustedDevice(app, peer)) remember(app, route)
            }
        }
    }

    fun forgetPeer(context: Context, peer: String) {
        val app = context.applicationContext
        scope.launch {
            mutex.withLock {
                if (pendingApproval?.peer == peer) pendingApproval = null
                settings(app).edit { remove("remote_route.$peer") }
            }
        }
    }

    fun resume(context: Context) {
        val app = context.applicationContext
        scope.launch {
            mutex.withLock {
                if (node == null && settings(app).getBoolean("enabled", false)) start(app, "")
            }
        }
    }

    fun networkChanged() {
        scope.launch {
            mutex.withLock { node?.networkChanged() }
        }
    }

    fun stop(context: Context, userRequested: Boolean = false) {
        val app = context.applicationContext
        scope.launch {
            mutex.withLock {
                if (userRequested) settings(app).edit { putBoolean("enabled", false) }
                reconnectJob?.cancel()
                reconnectJob = null
                pendingApproval = null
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
                val route = Route(pairing.deviceID(), pairing.address(), pairing.protocol().toInt(), pairing.fingerprint())
                val linked = link(opened.dialPairing(pairing), route)
                if (linked) {
                    if (TrustedDevices.isTrustedDevice(context, route.peer)) remember(context, route)
                    else pendingApproval = route
                }
                currentStatus.value = if (linked) Status.PAIR_READY else Status.PAIR_UNAVAILABLE
            }
        } catch (_: Exception) {
            currentStatus.value = if (node != null) Status.PAIR_UNAVAILABLE else Status.UNAVAILABLE
        } catch (_: LinkageError) {
            currentStatus.value = Status.UNAVAILABLE
        } finally {
            if (node !== candidate) runCatching { candidate?.close() }
            if (node != null) watchRoutes(context)
        }
    }

    private fun watchRoutes(context: Context) {
        if (reconnectJob?.isActive == true || settings(context).all.keys.none { it.startsWith("remote_route.") }) return
        reconnectJob = scope.launch {
            while (mutex.withLock { reconnectKnownPeers(context) }) {
                delay(10_000)
            }
        }
    }

    private fun remember(context: Context, route: Route) {
        settings(context).edit { putString(route.preferenceKey, route.encode()) }
        watchRoutes(context)
    }

    private fun reconnectKnownPeers(context: Context): Boolean {
        val opened = node ?: return false
        val prefs = settings(context)
        val trusted = TrustedDevices.getAllTrustedDevices(context).toSet()
        var hasSavedPeer = false
        for ((key, value) in prefs.all) {
            if (!key.startsWith("remote_route.") || value !is String) continue
            val peer = key.removePrefix("remote_route.")
            if (peer !in trusted) {
                prefs.edit { remove(key) }
                continue
            }
            hasSavedPeer = true
            if (KdeConnect.getInstance().getDevice(peer)?.isReachable == true) continue
            runCatching {
                val saved = JSONObject(value)
                val route = Route(peer, saved.getString("address"), saved.getInt("protocol"), saved.getString("fingerprint"))
                link(opened.dialReconnect(route.address), route)
            }
        }
        return hasSavedPeer
    }

    private fun link(connection: Endpoint, route: Route): Boolean {
        val socket = Socket()
        var linked = false
        try {
            socket.connect(InetSocketAddress("127.0.0.1", connection.port().toInt()), 5000)
            socket.getOutputStream().apply {
                write((connection.pass() + "\n").toByteArray(Charsets.US_ASCII))
                flush()
            }
            linked = BackgroundService.instance?.connectRemotePairing(
                socket, route.peer, route.protocol, route.fingerprint.hexToByteArray()
            ) == true
            return linked
        } finally {
            if (!linked) socket.close()
        }
    }

    private fun settings(context: Context) = context.getSharedPreferences("embedded_tailnet", Context.MODE_PRIVATE)
}
