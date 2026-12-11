/*
 * SPDX-FileCopyrightText: 2014 Albert Vaca Cintora <albertvaka@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.backends.lan

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.annotation.WorkerThread
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.DeviceInfo
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.backends.BaseLink
import org.kde.kdeconnect.backends.lan.LanLinkProvider.Companion.openServerSocketOnFreePort
import org.kde.kdeconnect.extensions.closeSafe
import org.kde.kdeconnect.helpers.LineTooLongException
import org.kde.kdeconnect.helpers.ThreadHelper
import org.kde.kdeconnect.helpers.readLineBounded
import org.kde.kdeconnect.helpers.isCGNAT
import org.kde.kdeconnect.helpers.isTailscaleIpv6
import org.kde.kdeconnect.helpers.security.SslHelper.convertToSslSocket
import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import kotlin.concurrent.Volatile

class LanLink(
    context: Context,
    private val lanLinkProvider: LanLinkProvider,
    override var deviceInfo: DeviceInfo,
    @Volatile private var socket: SSLSocket,
    @Volatile private var embeddedTailnet: Boolean = false
) : BaseLink(context, lanLinkProvider) {

    override val name = "LanLink"

    val usesPrivateVpn: Boolean
        get() {
            val current = socket
            return embeddedTailnet || (current.localAddress.isCGNAT && current.inetAddress.isCGNAT) ||
                (current.localAddress.isTailscaleIpv6 && current.inetAddress.isTailscaleIpv6)
        }

    internal val usesTailscale: Boolean
        get() {
            if (embeddedTailnet) return true
            val current = socket
            val local = current.localAddress
            val peer = current.inetAddress
            if (local.isTailscaleIpv6 && peer.isTailscaleIpv6) return true
            if (!local.isCGNAT || !peer.isCGNAT) return false

            // The IPv4 range is shared. Check the IPv6 prefix on this socket's interface.
            return try {
                NetworkInterface.getByInetAddress(local)?.inetAddresses?.asSequence()?.any { it.isTailscaleIpv6 } == true
            } catch (_: SocketException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }

    override fun disconnect() {
        Log.i(TAG, "Disconnect socket: ${socket.hashCode()}")
        try {
            socket.close()
        } catch (e: IOException) {
            Log.e(TAG, "Disconnect error", e)
        }
    }

    fun reset(newSocket: SSLSocket, newDeviceInfo: DeviceInfo, newEmbeddedTailnet: Boolean = false) {
        deviceInfo = newDeviceInfo
        val oldSocket = socket
        embeddedTailnet = newEmbeddedTailnet
        socket = newSocket
        oldSocket.closeSafe() // This should cancel the readThread
        startListening()
    }

    fun startListening() {
        val currentSocket = socket
        // Create a thread to take care of incoming data for the socket
        ThreadHelper.runOnNewThread {
            try {
                // The handshake timeout is no longer needed. TCP keepalive or the
                // embedded transport closes the link if the remote stops responding.
                currentSocket.soTimeout = 0
                val stream = BufferedInputStream(currentSocket.inputStream)
                while (true) {
                    val packet: String = try {
                        readLineBounded(stream, MAX_PACKET_SIZE)
                    } catch (_: LineTooLongException) {
                        continue
                    }
                    if (packet.isEmpty()) {
                        continue
                    }
                    val np = NetworkPacket.unserialize(packet)
                    receivedNetworkPacket(np, currentSocket)
                }
            } catch (e: Exception) {
                Log.i(TAG, "Socket closed: ${currentSocket.hashCode()}. Reason: ${e.message}")
                currentSocket.closeSafe()

                // Wait a bit because we might receive a new socket meanwhile
                try { Thread.sleep(300) } catch (_: InterruptedException) { }

                lanLinkProvider.onSocketClosed(this@LanLink, currentSocket)
            }
        }
    }

    internal fun isCurrentSocket(candidate: SSLSocket): Boolean = socket === candidate

    @WorkerThread
    override fun sendPacket(
        np: NetworkPacket,
        callback: Device.SendPacketStatusCallback,
        sendPayloadFromSameThread: Boolean
    ): Boolean {
        var payloadTransferStarted = false
        try {
            // Prepare socket for the payload
            val server: ServerSocket? = if (np.hasPayload()) {
                openServerSocketOnFreePort(LanLinkProvider.PAYLOAD_TRANSFER_MIN_PORT).also {
                    np.payloadTransferInfo = buildJsonObject {
                        put("port", JsonPrimitive(it.localPort))
                    }
                }
            } else {
                null
            }

            // Send body of the network packet
            val currentSocket = socket
            try {
                val writer: OutputStream = currentSocket.outputStream
                writer.write(np.serialize().toByteArray(Charsets.UTF_8))
                writer.flush()
            } catch (e: Exception) {
                currentSocket.closeSafe()
                server?.closeSafe()
                throw e
            }

            // Send payload
            if (server != null) {
                if (sendPayloadFromSameThread) {
                    payloadTransferStarted = true
                    sendPayload(np, callback, server)
                } else {
                    ThreadHelper.runOnNewThread {
                        try {
                            sendPayload(np, callback, server)
                        } catch (e: IOException) {
                            e.printStackTrace()
                            Log.e(TAG, "Async sendPayload failed for packet of type ${np.type}. The Plugin was NOT notified.")
                        }
                    }
                    payloadTransferStarted = true
                }
            }

            if (!np.isCanceled) {
                callback.onSuccess()
            }
            return true
        } catch (e: Exception) {
            callback.onFailure(e)
            return false
        } finally {
            // Close the payload if we never called sendPayload(). Otherwise it will close it.
            if (!payloadTransferStarted) {
                np.payload?.close()
            }
        }
    }

    @Throws(IOException::class)
    private fun sendPayload(
        np: NetworkPacket,
        callback: Device.SendPacketStatusCallback,
        server: ServerSocket
    ) {
        val payload = np.payload!!
        var payloadSocket: Socket? = null
        try {
            if (np.isCanceled) {
                return
            }

            val inputStream = payload.inputStream
                ?: throw IOException("Payload for packet ${np.type} has no InputStream")

            // Wait a maximum of 10 seconds for the other end to establish a connection with our socket, close it afterwards
            server.setSoTimeout(10 * 1000)

            payloadSocket = server.accept()

            // Convert to SSL if needed
            payloadSocket = convertToSslSocket(context, payloadSocket, deviceId,
                isDeviceTrusted = true,
                clientMode = false
            )

            // Doesn't need closing since closing payloadSocket also closes its stream
            val outputStream = payloadSocket.outputStream

            Log.i(TAG, "Beginning to send payload for ${np.type})")
            val buffer = ByteArray(PAYLOAD_BUFFER_SIZE)
            val size = np.payloadSize
            var bytesRead = 0
            var progress: Long = 0
            var timeSinceLastUpdate: Long = -1
            while (!np.isCanceled && (inputStream.read(buffer).also { bytesRead = it }) != -1) {
                progress += bytesRead
                outputStream.write(buffer, 0, bytesRead)
                if (size > 0) {
                    if (timeSinceLastUpdate + 500 < SystemClock.elapsedRealtime()) { //Report progress every half a second
                        val percent = ((100 * progress) / size)
                        callback.onPayloadProgressChanged(percent.toInt())
                        timeSinceLastUpdate = SystemClock.elapsedRealtime()
                    }
                }
            }
            outputStream.flush()
            Log.i(TAG, "Finished sending payload ($progress bytes written)")
        } catch (e: SocketTimeoutException) {
            Log.e(TAG, "Socket for payload in packet ${np.type} timed out. The other end didn't fetch the payload.")
            throw e
        } catch (e: CertificateException) {
            // The exception can be due to several causes. "Connection closed by peer" seems to be a common one.
            // If we could distinguish different cases we could react differently for some of them, but I haven't found how.
            Log.e(TAG, "Payload SSLSocket failed", e)
            throw IOException("Payload SSL socket failed", e)
        } catch (e: SSLHandshakeException) {
            Log.e(TAG, "Payload SSLSocket failed", e)
            throw IOException("Payload SSL socket failed", e)
        } finally {
            server.closeSafe()
            payloadSocket?.closeSafe()
            payload.close()
        }
    }

    private fun receivedNetworkPacket(np: NetworkPacket, currentSocket: SSLSocket) {
        if (np.hasPayloadTransferInfo()) {
            var payloadSocket = Socket()
            try {
                val tcpPort = np.payloadTransferInfo.getValue("port").jsonPrimitive.int
                val deviceAddress = currentSocket.remoteSocketAddress as InetSocketAddress
                payloadSocket.connect(InetSocketAddress(deviceAddress.address, tcpPort))
                payloadSocket = convertToSslSocket(context, payloadSocket, deviceId,
                    isDeviceTrusted = true,
                    clientMode = true
                )
                np.payload = NetworkPacket.Payload(payloadSocket, np.payloadSize)
            } catch (e: Exception) {
                payloadSocket.closeSafe()
                Log.e(TAG, "Exception connecting to payload remote socket", e)
            }
        }

        packetReceived(np)
    }

    companion object {
        private const val TAG = "LanLink"
        private const val MAX_PACKET_SIZE: Int = 32 * 1024 * 1024
        private const val PAYLOAD_BUFFER_SIZE: Int = 256 * 1024
    }
}
