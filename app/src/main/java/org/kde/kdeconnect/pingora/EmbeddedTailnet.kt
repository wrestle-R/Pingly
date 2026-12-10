/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.kde.kdeconnect.pingora

import android.content.Context
import androidx.core.content.edit
import go.Seq
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.kde.kdeconnect.tailnet.mobile.Mobile
import org.kde.kdeconnect.tailnet.mobile.Node

internal object EmbeddedTailnet {
    enum class Status { DISCONNECTED, CONNECTING, CONNECTED, UNAVAILABLE }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val currentStatus = MutableStateFlow(Status.DISCONNECTED)
    val status = currentStatus.asStateFlow()

    private var node: Node? = null

    fun connect(context: Context, setupCode: String) {
        val app = context.applicationContext
        scope.launch {
            mutex.withLock {
                if (node != null) return@withLock
                start(app, setupCode.trim())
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
            val opened = Mobile.open(File(context.noBackupFilesDir, "tailnet").absolutePath, name)
            candidate = opened
            opened.connect(code)
            prefs.edit { putBoolean("enabled", true) }
            node = opened
            currentStatus.value = Status.CONNECTED
        } catch (_: Exception) {
            currentStatus.value = Status.UNAVAILABLE
        } catch (_: LinkageError) {
            currentStatus.value = Status.UNAVAILABLE
        } finally {
            if (node !== candidate) runCatching { candidate?.close() }
        }
    }

    private fun settings(context: Context) = context.getSharedPreferences("embedded_tailnet", Context.MODE_PRIVATE)
}
