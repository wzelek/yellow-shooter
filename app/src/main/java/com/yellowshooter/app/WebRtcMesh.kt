package com.yellowshooter.app

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer

/**
 * WebRTC mesh for local play: data channels only (no audio/video tracks),
 * no STUN/TURN — host candidates on the LAN are enough.
 *
 * Signaling (SDP offer/answer) is handed to [signalSender] (NetManager)
 * which ships it in chunks over the UDP discovery socket.
 *
 * Deterministic initiator: the lexicographically smaller peer id creates
 * the offer, the other side answers — no glare, no collisions.
 *
 * All PeerConnection operations run on a dedicated handler thread;
 * app callbacks are marshalled to the main thread.
 */
class WebRtcMesh(
    private val localId: String,
    private val onMessage: (peerId: String, bytes: ByteArray) -> Unit,
    private val onPeerChannelState: (peerId: String, open: Boolean) -> Unit,
) {
    companion object {
        private const val TAG = "WebRtcMesh"
        private const val CHANNEL_LABEL = "game"
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val RETRY_DELAY_MS = 2_500L

        @Volatile
        private var processInitialized = false
    }

    /** Set by NetManager: sends chunked SDP over the UDP signaling plane. */
    var signalSender: ((peerId: String, type: String, sdpText: String) -> Unit)? = null

    private val webrtcThread = HandlerThread("ys-webrtc").apply { start() }
    private val wh = Handler(webrtcThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var factory: PeerConnectionFactory? = null
    private var audioDeviceModule: org.webrtc.audio.JavaAudioDeviceModule? = null

    private class Conn(
        val peerId: String,
        val pc: PeerConnection,
        val initiator: Boolean,
    ) {
        var channel: DataChannel? = null
        var sdpSent = false
        var retryScheduled = false
        val outgoing = ArrayList<ByteArray>()
    }

    private val conns = HashMap<String, Conn>()

    fun init(context: Context) {
        wh.post {
            if (!processInitialized) {
                try {
                    PeerConnectionFactory.initialize(
                        PeerConnectionFactory.InitializationOptions
                            .builder(context.applicationContext)
                            .createInitializationOptions(),
                    )
                    processInitialized = true
                } catch (t: Throwable) {
                    Log.e(TAG, "WebRTC initialize failed", t)
                }
            }
            if (factory == null) {
                try {
                    val adm = org.webrtc.audio.JavaAudioDeviceModule
                        .builder(context.applicationContext)
                        .createAudioDeviceModule()
                    audioDeviceModule = adm
                    factory = PeerConnectionFactory.builder()
                        .setAudioDeviceModule(adm)
                        .createPeerConnectionFactory()
                } catch (t: Throwable) {
                    Log.e(TAG, "WebRTC factory failed", t)
                }
            }
        }
    }

    /** Idempotent: makes sure a connection to [peerId] exists (if we should initiate). */
    fun ensurePeer(peerId: String) {
        if (peerId == localId) return
        wh.post { ensurePeerInternal(peerId) }
    }

    private fun ensurePeerInternal(peerId: String) {
        if (conns.containsKey(peerId)) return
        val f = factory ?: return
        val conn = newConn(peerId, f) ?: return
        if (localId < peerId) {
            // we are the deterministic initiator
            val dc = conn.pc.createDataChannel(
                CHANNEL_LABEL,
                DataChannel.Init().apply { ordered = true },
            )
            if (dc != null) {
                conn.channel = dc
                dc.registerObserver(dcObserver(peerId))
            }
            conn.pc.createOffer(offerObserver(peerId, conn), null)
        }
        wh.postDelayed({
            val c = conns[peerId]
            if (c != null && (c.channel == null || c.channel?.state() != DataChannel.State.OPEN)) {
                scheduleRetry(peerId)
            }
        }, CONNECT_TIMEOUT_MS)
    }

    /** Remote OFFER arrived (we are the answerer). */
    fun handleOffer(peerId: String, sdpText: String) {
        if (peerId == localId) return
        wh.post {
            val f = factory ?: return@post
            var conn = conns[peerId]
            if (conn == null) {
                conn = newConn(peerId, f) ?: return@post
            }
            if (conn.sdpSent) return@post // we already offered; ignore
            conn.pc.setRemoteDescription(
                setObserver(conn) {
                    conn.pc.createAnswer(answerObserver(peerId, conn), null)
                },
                SessionDescription(SessionDescription.Type.OFFER, sdpText),
            )
        }
    }

    /** Remote ANSWER arrived (we are the initiator). */
    fun handleAnswer(peerId: String, sdpText: String) {
        wh.post {
            val c = conns[peerId] ?: return@post
            c.pc.setRemoteDescription(
                setObserver(c) {},
                SessionDescription(SessionDescription.Type.ANSWER, sdpText),
            )
        }
    }

    fun removePeer(peerId: String) {
        wh.post { teardown(peerId) }
    }

    /** Send to every open data channel; buffer briefly until open. */
    fun sendToAll(bytes: ByteArray) {
        wh.post {
            for (c in conns.values) {
                val ch = c.channel
                if (ch != null && ch.state() == DataChannel.State.OPEN) {
                    ch.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
                } else if (c.outgoing.size < 32) {
                    c.outgoing.add(bytes)
                }
            }
        }
    }

    fun close() {
        wh.post {
            for (id in ArrayList(conns.keys)) teardown(id)
            conns.clear()
            try {
                factory?.dispose()
                audioDeviceModule?.release()
            } catch (_: Throwable) {
            }
            factory = null
            audioDeviceModule = null
            webrtcThread.quitSafely()
        }
    }

    // ------------------------------------------------------------- internals

    private fun newConn(peerId: String, f: PeerConnectionFactory): Conn? {
        // LAN: host candidates only, no STUN/TURN
        val config = PeerConnection.RTCConfiguration(emptyList())
        val pc = f.createPeerConnection(config, MediaConstraints(), observerFor(peerId))
        if (pc == null) {
            Log.e(TAG, "createPeerConnection returned null for $peerId")
            return null
        }
        val conn = Conn(peerId, pc, localId < peerId)
        conns[peerId] = conn
        return conn
    }

    private fun observerFor(peerId: String): PeerConnection.Observer =
        object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                if (state == PeerConnection.IceConnectionState.FAILED) scheduleRetry(peerId)
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {}

            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) {
                    wh.post { maybeSendLocalSdp(peerId) }
                }
            }

            // No trickle ICE: candidates ride inside the SDP we send once
            // gathering completes.
            override fun onIceCandidate(candidate: IceCandidate?) {}

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}

            override fun onAddStream(stream: MediaStream?) {}

            override fun onRemoveStream(stream: MediaStream?) {}

            override fun onDataChannel(channel: DataChannel) {
                wh.post {
                    val c = conns[peerId] ?: return@post
                    c.channel = channel
                    channel.registerObserver(dcObserver(peerId))
                }
            }

            override fun onRenegotiationNeeded() {}
        }

    private fun offerObserver(peerId: String, conn: Conn): SdpObserver =
        object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp == null) return
                conn.pc.setLocalDescription(setObserver(conn) { maybeSendLocalSdp(peerId) }, sdp)
            }

            override fun onSetSuccess() {}

            override fun onCreateFailure(error: String?) {
                Log.w(TAG, "offer create failed: $error")
                scheduleRetry(conn.peerId)
            }

            override fun onSetFailure(error: String?) {
                Log.w(TAG, "offer set failed: $error")
                scheduleRetry(conn.peerId)
            }
        }

    private fun answerObserver(peerId: String, conn: Conn): SdpObserver =
        object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp == null) return
                conn.pc.setLocalDescription(setObserver(conn) { maybeSendLocalSdp(peerId) }, sdp)
            }

            override fun onSetSuccess() {}

            override fun onCreateFailure(error: String?) {
                scheduleRetry(peerId)
            }

            override fun onSetFailure(error: String?) {
                scheduleRetry(peerId)
            }
        }

    private fun setObserver(conn: Conn, onSuccess: () -> Unit): SdpObserver =
        object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {}
            override fun onSetSuccess() {
                onSuccess()
            }

            override fun onCreateFailure(error: String?) {}

            override fun onSetFailure(error: String?) {
                Log.w(TAG, "set description failed for ${conn.peerId}: $error")
                scheduleRetry(conn.peerId)
            }
        }

    /** Send our local SDP once ICE gathering finished (candidates included). */
    private fun maybeSendLocalSdp(peerId: String) {
        val c = conns[peerId] ?: return
        if (c.sdpSent) return
        val ld = c.pc.localDescription ?: return
        if (c.pc.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) return
        c.sdpSent = true
        signalSender?.invoke(peerId, if (c.initiator) "OFFER" else "ANSWER", ld.description)
    }

    private fun dcObserver(peerId: String): DataChannel.Observer =
        object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}

            override fun onStateChange() {
                wh.post {
                    val c = conns[peerId] ?: return@post
                    val ch = c.channel ?: return@post
                    val open = ch.state() == DataChannel.State.OPEN
                    if (open) flushOutgoing(c)
                    mainHandler.post { onPeerChannelState(peerId, open) }
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                val bb = buffer.data
                val arr = ByteArray(bb.remaining())
                bb.get(arr)
                mainHandler.post { onMessage(peerId, arr) }
            }
        }

    private fun flushOutgoing(c: Conn) {
        val ch = c.channel ?: return
        while (c.outgoing.isNotEmpty()) {
            val bytes = c.outgoing.removeAt(0)
            ch.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
        }
    }

    private fun teardown(peerId: String) {
        val c = conns.remove(peerId) ?: return
        try {
            c.channel?.unregisterObserver()
            c.channel?.close()
            c.pc.close()
            c.pc.dispose()
        } catch (t: Throwable) {
            Log.w(TAG, "teardown failed for $peerId", t)
        }
    }

    private fun scheduleRetry(peerId: String) {
        wh.post {
            val c = conns[peerId] ?: return@post
            if (c.retryScheduled) return@post
            c.retryScheduled = true
            wh.postDelayed({
                val cc = conns[peerId] ?: return@postDelayed
                cc.retryScheduled = false
                teardown(peerId)
                ensurePeerInternal(peerId)
            }, RETRY_DELAY_MS)
        }
    }
}