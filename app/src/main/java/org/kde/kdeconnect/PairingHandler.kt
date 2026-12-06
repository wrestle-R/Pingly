/*
 * SPDX-FileCopyrightText: 2023 Albert Vaca Cintora <albertvaka@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect

import android.util.Log
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.bouncycastle.util.Arrays
import org.kde.kdeconnect.helpers.security.SslHelper
import org.kde.kdeconnect_tp.R
import java.security.MessageDigest
import java.security.cert.Certificate
import java.util.Formatter
import kotlin.time.Duration.Companion.seconds

class PairingHandler(
    private val device: Device,
    private val callback: PairingCallback,
    @Volatile var state: PairState
) {
    enum class PairState {
        NotPaired,
        Requested,
        RequestedByPeer,
        Paired
    }

    interface PairingCallback {
        fun incomingPairRequest()

        fun pairingFailed(error: String)

        fun pairingSuccessful()

        fun unpaired(device: Device)
    }

    private val pairingJob = SupervisorJob()
    private val pairingScope = CoroutineScope(Dispatchers.IO + pairingJob)
    private var pairingTimestamp = 0L
    private var pendingApproval: Any? = null
    private var pendingRequest: Any? = null

    @Synchronized
    fun packetReceived(np: NetworkPacket) {
        val wantsPair = np.getBoolean("pair")
        if (wantsPair) {
            when (state) {
                PairState.Requested -> {
                    cancelTimer()
                    pairingDone()
                }
                PairState.RequestedByPeer -> {
                    Log.w(
                        "PairingHandler",
                        "Ignoring second pairing request before the first one timed out"
                    )
                }

                PairState.Paired, PairState.NotPaired -> {
                    if (state == PairState.Paired) {
                        Log.w("PairingHandler", "Received pairing request from a device we already trusted.")
                        // It would be nice to auto-accept the pairing request here, but since the pairing accept and pairing request
                        // messages are identical, this could create an infinite loop if both devices are "accepting" each other pairs.
                        // Instead, unpair and handle as if "NotPaired". TODO: No longer true in protocol version 8
                        state = PairState.NotPaired
                        callback.unpaired(device)
                    }

                    if (device.protocolVersion >= 8) {
                        pairingTimestamp = np.getLong("timestamp", -1L)
                        if (pairingTimestamp == -1L) {
                            state = PairState.NotPaired
                            callback.unpaired(device)
                            return
                        }
                        val currentTimestamp = System.currentTimeMillis() / 1000L
                        if (pairingTimestamp < currentTimestamp - allowedTimestampDifferenceSeconds
                            || pairingTimestamp > currentTimestamp + allowedTimestampDifferenceSeconds) {
                            state = PairState.NotPaired
                            callback.pairingFailed(device.context.getString(R.string.error_clocks_not_match))
                            return
                        }
                    }

                    val request = Any()
                    pendingRequest = request
                    state = PairState.RequestedByPeer
                    // Give the requester time to receive our reply before its 30-second timeout.
                    expireAfter(request, 25)

                    callback.incomingPairRequest()
                }
            }
        } else {
            cancelTimer()
            Log.i("PairingHandler", "Unpair request received")
            when (state) {
                PairState.NotPaired -> Log.i("PairingHandler", "Ignoring unpair request for already unpaired device")
                // Requested: We started pairing and got rejected
                // RequestedByPeer: They stared pairing, then cancelled
                PairState.Requested, PairState.RequestedByPeer -> {
                    state = PairState.NotPaired
                    callback.pairingFailed(device.context.getString(R.string.error_canceled_by_other_peer))
                }

                PairState.Paired -> {
                    state = PairState.NotPaired
                    callback.unpaired(device)
                }
            }
        }
    }

    @Synchronized
    fun verificationKey(): String? {
        return if (device.protocolVersion >= 8) {
            if (state != PairState.Requested && state != PairState.RequestedByPeer) {
                null
            } else {
                getVerificationKey(SslHelper.certificate, device.certificate, pairingTimestamp)
            }
        } else {
            getVerificationKeyV7(SslHelper.certificate, device.certificate)
        }
    }

    @Synchronized
    fun requestPairing() {
        if (state != PairState.NotPaired) return

        if (!device.isReachable) {
            callback.pairingFailed(device.context.getString(R.string.error_not_reachable))
            return
        }

        cancelTimer()
        val request = Any()
        pendingRequest = request
        pairingTimestamp = System.currentTimeMillis() / 1000L
        state = PairState.Requested

        expireAfter(request, 30)

        val statusCallback: Device.SendPacketStatusCallback = object : Device.SendPacketStatusCallback() {
            override fun onSuccess() {}

            override fun onFailure(e: Throwable) {
                synchronized(this@PairingHandler) {
                    if (pendingRequest !== request || state != PairState.Requested) return
                    cancelTimer()
                    Log.e("PairingHandler", "Exception sending pairing request", e)
                    state = PairState.NotPaired
                    callback.pairingFailed(device.context.getString(R.string.runcommand_notreachable))
                }
            }
        }
        val np = NetworkPacket(NetworkPacket.PACKET_TYPE_PAIR)
        np["pair"] = true
        np["timestamp"] = pairingTimestamp
        device.sendPacket(np, statusCallback)
    }

    @Synchronized
    fun acceptPairing(expectedVerification: String): Boolean {
        if (state != PairState.RequestedByPeer || !device.isReachable || pendingApproval != null) return false
        if (expectedVerification.isBlank() || expectedVerification != verificationKey()) return false

        val approval = Any()
        pendingApproval = approval
        val stateCallback = object : Device.SendPacketStatusCallback() {
            override fun onSuccess() {
                synchronized(this@PairingHandler) {
                    if (!isCurrentApproval()) return
                    cancelTimer()
                    pairingDone()
                }
            }

            override fun onFailure(e: Throwable) {
                synchronized(this@PairingHandler) {
                    if (!isCurrentApproval()) return
                    cancelTimer()
                    Log.e("PairingHandler", "Exception sending accept pairing packet", e)
                    state = PairState.NotPaired
                    callback.pairingFailed(device.context.getString(R.string.error_not_reachable))
                }
            }

            private fun isCurrentApproval() =
                pendingApproval === approval && state == PairState.RequestedByPeer &&
                    expectedVerification == verificationKey()
        }
        val np = NetworkPacket(NetworkPacket.PACKET_TYPE_PAIR)
        np["pair"] = true
        device.sendPacket(np, stateCallback)
        return true
    }

    @Synchronized
    fun cancelPairing() {
        if (state != PairState.Requested && state != PairState.RequestedByPeer) {
            Log.w("PairingHandler", "Cannot cancel pairing when no pairing is in progress")
            return
        }

        cancelTimer()
        state = PairState.NotPaired
        val np = NetworkPacket(NetworkPacket.PACKET_TYPE_PAIR)
        np["pair"] = false
        device.sendPacket(np)
        callback.pairingFailed(device.context.getString(R.string.error_canceled_by_user))
    }

    @VisibleForTesting
    fun pairingDone() {
        Log.i("PairingHandler", "Pairing done")
        state = PairState.Paired
        kotlin.runCatching {
            callback.pairingSuccessful()
        }.onFailure { e ->
            Log.e("PairingHandler", "Exception in pairingSuccessful callback, unpairing", e)
            state = PairState.NotPaired
        }
    }

    @Synchronized
    fun unpair() {
        cancelTimer()
        state = PairState.NotPaired
        if (device.isReachable) {
            val np = NetworkPacket(NetworkPacket.PACKET_TYPE_PAIR)
            np["pair"] = false
            device.sendPacket(np)
        }
        callback.unpaired(device)
    }

    private fun cancelTimer() {
        pendingRequest = null
        pendingApproval = null
        pairingJob.cancelChildren()
    }

    private fun expireAfter(request: Any, seconds: Int) {
        pairingScope.launch {
            delay(seconds.seconds)
            synchronized(this@PairingHandler) {
                if (pendingRequest !== request) return@synchronized
                cancelTimer()
                state = PairState.NotPaired
                callback.pairingFailed(device.context.getString(R.string.error_timed_out))
            }
        }
    }

    companion object {
        private const val allowedTimestampDifferenceSeconds = 1_800 // 30 minutes

        // Concatenate in a deterministic order so on both devices the result is the same
        private fun sortedConcat(a: ByteArray, b: ByteArray): ByteArray {
            return if (Arrays.compareUnsigned(a, b) < 0) {
                b + a
            } else {
                a + b
            }
        }

        private fun humanReadableHash(bytes: ByteArray): String {
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
            val formatter = Formatter()
            for (value in hash) {
                formatter.format("%02x", value)
            }
            return formatter.toString().substring(0, 8).uppercase()
        }
        fun getVerificationKey(certificateA: Certificate, certificateB: Certificate, timestamp: Long): String {
            val certsConcat = sortedConcat(certificateA.publicKey.encoded, certificateB.publicKey.encoded)
            return humanReadableHash(certsConcat + timestamp.toString().toByteArray())
        }

        fun getVerificationKeyV7(certificateA: Certificate, certificateB: Certificate): String {
            val certsConcat = sortedConcat(certificateA.publicKey.encoded, certificateB.publicKey.encoded)
            return humanReadableHash(certsConcat)
        }
    }

}
