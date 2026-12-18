package com.yellowshooter.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Game messages. Transported over WebRTC data channels (see WebRtcMesh);
 * the UDP socket is only the discovery/signaling plane (HELLO, SDP chunks, BYE).
 */
sealed class NetMsg {
    data class Hello(val id: String, val name: String, val team: String) : NetMsg()
    data class Roster(
        val hostId: String,
        val mode: String,
        val targetScore: Int,
        val entries: List<RosterEntry>,
    ) : NetMsg()

    data class Shot(val shooterId: String, val color: String, val areaFracX: Int, val ts: Long) : NetMsg()
    data class Ack(val victimId: String, val shooterId: String, val ts: Long) : NetMsg()
    data class KillReq(val killerId: String, val victimId: String, val ts: Long) : NetMsg()
    data class Kill(val killerId: String, val victimId: String, val ts: Long) : NetMsg()
    data class Respawn(val id: String) : NetMsg()
    data class Restart(val by: String) : NetMsg()
}

data class RosterEntry(
    val id: String,
    val name: String,
    val team: String,
    val kills: Int,
    val deaths: Int,
    val alive: Boolean,
)

/**
 * Local multiplayer transport.
 *
 *  - UDP broadcast plane: discovery (HELLO), WebRTC signaling (chunked SDP),
 *    graceful leave (BYE). Port 4711.
 *  - WebRTC data channels (WebRtcMesh): ALL game traffic — ROSTER, SHOT, ACK,
 *    KILLREQ, KILL, RESPAWN, RESTART. DTLS-encrypted, NAT-ready by design.
 *
 * Host election stays deterministic: lowest player id among live peers.
 * All listener callbacks are delivered on the main thread.
 */
class NetManager(private val context: Context, val localId: String, var localName: String) {
    companion object {
        private const val TAG = "NetManager"
        private const val BASE_PORT = 4711
        private const val PORT_TRIES = 10
        private const val HEARTBEAT_MS = 1500L
        private const val PEER_TIMEOUT_MS = 6500L
        private const val SDP_CHUNK = 900
    }

    interface Listener {
        fun onNetMsg(msg: NetMsg, fromPeerId: String)
        fun onPeerJoined(id: String, name: String)
        fun onPeerLeft(id: String)
        fun onHostChanged(hostId: String?)
        /** Host only: build the current roster to broadcast. Null = skip. */
        fun buildRoster(): NetMsg.Roster?
        fun onNetError(reason: String)
    }

    private data class Peer(val id: String, var name: String, var lastSeen: Long)

    private data class SdpBuffer(val type: String, val total: Int, val chunks: HashMap<Int, String>)

    var listener: Listener? = null
    var localTeam: VestColor? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val peersLock = Any()
    private val peers = HashMap<String, Peer>()
    private val sdpLock = Any()
    private val sdpBuffers = HashMap<String, SdpBuffer>()
    private val broadcastAddr: InetAddress = InetAddress.getByName("255.255.255.255")

    private val mesh = WebRtcMesh(
        localId = localId,
        onMessage = { peerId, bytes -> onMeshMessage(peerId, bytes) },
        onPeerChannelState = { _, open -> Log.d(TAG, "channel ${if (open) "open" else "closed"}") },
    )

    @Volatile
    private var running = false
    private var socket: DatagramSocket? = null
    private var receiveThread: Thread? = null
    private var heartbeatThread: Thread? = null
    private var lastHostId: String? = null
    var port: Int = -1
        private set

    init {
        mesh.signalSender = { peerId, type, sdp -> sendSdpChunks(peerId, type, sdp) }
    }

    // ------------------------------------------------------------- lifecycle

    fun start() {
        if (running) return
        var s: DatagramSocket? = null
        var boundPort = -1
        for (p in BASE_PORT until BASE_PORT + PORT_TRIES) {
            try {
                s = DatagramSocket(p)
                s.broadcast = true
                boundPort = p
                break
            } catch (_: Exception) {
                // try next port
            }
        }
        if (s == null) {
            mainHandler.post { listener?.onNetError("Nie udało się otworzyć gniazda sieci LAN") }
            return
        }
        socket = s
        port = boundPort
        running = true

        mesh.init(context)
        // elect ourselves as host immediately (solo devices must not wait
        // for a packet that may never come)
        synchronized(peersLock) { recomputeHostLocked() }

        receiveThread = Thread({ receiveLoop() }, "ys-net-rx").apply { isDaemon = true; start() }
        heartbeatThread = Thread({ heartbeatLoop() }, "ys-net-tx").apply { isDaemon = true; start() }
        mainHandler.post { sendHello() }
    }

    fun stop() {
        if (!running) return
        running = false
        udpBroadcast("YS1|BYE|$localId")
        mesh.close()
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        receiveThread?.interrupt()
        heartbeatThread?.interrupt()
        synchronized(peersLock) { peers.clear() }
        synchronized(sdpLock) { sdpBuffers.clear() }
    }

    // ------------------------------------------------------- UDP rx (signaling)

    private fun receiveLoop() {
        val buf = ByteArray(2048)
        while (running) {
            try {
                val packet = DatagramPacket(buf, buf.size)
                socket?.receive(packet)
                val text = String(packet.data, 0, packet.length, Charsets.US_ASCII)
                handlePacket(text)
            } catch (_: Exception) {
                // socket closed or transient error
            }
        }
    }

    private fun handlePacket(text: String) {
        val p = text.split("|")
        if (p.size < 3 || p[0] != "YS1") return
        when (p[1]) {
            "HELLO" -> if (p.size >= 5) handleHello(p)
            "SIG" -> if (p.size >= 8) handleSig(p)
            "BYE" -> if (p.size >= 3) handleBye(p[2])
        }
    }

    private fun handleHello(p: List<String>) {
        val id = p[2]
        val name = p[3]
        if (id == localId) return // own broadcast echoed back
        var joined = false
        synchronized(peersLock) {
            val existing = peers[id]
            if (existing == null) {
                peers[id] = Peer(id, name, SystemClock.elapsedRealtime())
                joined = true
            } else {
                existing.name = name
                existing.lastSeen = SystemClock.elapsedRealtime()
            }
            recomputeHostLocked()
        }
        mesh.ensurePeer(id)
        if (joined) mainHandler.post { listener?.onPeerJoined(id, name) }
    }

    private fun handleSig(p: List<String>) {
        val from = p[2]
        val to = p[3]
        val type = p[4]
        val idx = p[5].toIntOrNull() ?: return
        val total = p[6].toIntOrNull() ?: return
        if (from == localId || total <= 0 || idx < 0 || idx >= total) return
        if (to != localId) return

        val key = "$from|$type"
        val complete = synchronized(sdpLock) {
            val b = sdpBuffers.getOrPut(key) { SdpBuffer(type, total, HashMap()) }
            b.chunks[idx] = p[7]
            if (b.chunks.size >= b.total) {
                sdpBuffers.remove(key)
                b
            } else {
                null
            }
        } ?: return

        val b64 = StringBuilder()
        for (i in 0 until complete.total) {
            val chunk = complete.chunks[i] ?: return
            b64.append(chunk)
        }
        val sdp = String(Base64.decode(b64.toString(), Base64.NO_WRAP), Charsets.ISO_8859_1)
        when (complete.type) {
            "OFFER" -> mesh.handleOffer(from, sdp)
            "ANSWER" -> mesh.handleAnswer(from, sdp)
            else -> Log.w(TAG, "unknown SDP type ${complete.type}")
        }
    }

    private fun handleBye(id: String) {
        if (id == localId) return
        removePeer(id)
    }

    // ------------------------------------------------------- UDP tx (signaling)

    private fun heartbeatLoop() {
        while (running) {
            try {
                Thread.sleep(HEARTBEAT_MS)
            } catch (_: InterruptedException) {
                break
            }
            if (!running) break
            sendHello()
            mainHandler.post {
                if (!running) return@post
                val now = SystemClock.elapsedRealtime()
                val stale = synchronized(peersLock) {
                    val list = peers.values.filter { now - it.lastSeen > PEER_TIMEOUT_MS }.map { it.id }
                    for (id in list) peers.remove(id)
                    recomputeHostLocked()
                    list
                }
                for (id in stale) {
                    mesh.removePeer(id)
                    mainHandler.post { listener?.onPeerLeft(id) }
                }
                listener?.buildRoster()?.let { broadcast(it) }
            }
        }
    }

    private fun sendHello() {
        val team = localTeam?.let { if (it == VestColor.YELLOW) "Y" else "R" } ?: "-"
        udpBroadcast("YS1|HELLO|$localId|${san(localName)}|$team")
    }

    private fun sendSdpChunks(peerId: String, type: String, sdp: String) {
        val b64 = Base64.encodeToString(sdp.toByteArray(Charsets.ISO_8859_1), Base64.NO_WRAP)
        val total = (b64.length + SDP_CHUNK - 1) / SDP_CHUNK
        for (i in 0 until total) {
            val part = b64.substring(i * SDP_CHUNK, minOf((i + 1) * SDP_CHUNK, b64.length))
            udpBroadcast("YS1|SIG|$localId|$peerId|$type|$i|$total|$part")
        }
    }

    private fun udpBroadcast(text: String) {
        sendBytes(text.toByteArray(Charsets.US_ASCII), broadcastAddr)
    }

    private fun sendBytes(bytes: ByteArray, addr: InetAddress) {
        val s = socket ?: return
        try {
            s.send(DatagramPacket(bytes, bytes.size, addr, port))
        } catch (e: Exception) {
            Log.w(TAG, "udp send failed", e)
        }
    }

    // ------------------------------------------------------ WebRTC rx (game)

    private fun onMeshMessage(peerId: String, bytes: ByteArray) {
        val text = String(bytes, Charsets.US_ASCII)
        val msg = parse(text) ?: return
        // liveness via the data plane too
        synchronized(peersLock) { peers[peerId]?.lastSeen = SystemClock.elapsedRealtime() }
        mainHandler.post { listener?.onNetMsg(msg, peerId) }
    }

    // ------------------------------------------------------ WebRTC tx (game)

    fun broadcast(msg: NetMsg) {
        mesh.sendToAll(serialize(msg).toByteArray(Charsets.US_ASCII))
    }

    fun currentHostId(): String? {
        synchronized(peersLock) { return lastHostId }
    }

    private fun removePeer(id: String) {
        val existed = synchronized(peersLock) {
            val had = peers.remove(id) != null
            recomputeHostLocked()
            had
        }
        mesh.removePeer(id)
        if (existed) mainHandler.post { listener?.onPeerLeft(id) }
    }

    private fun recomputeHostLocked() {
        val host = (peers.keys + localId).min()
        if (host != lastHostId) {
            lastHostId = host
            mainHandler.post { listener?.onHostChanged(host) }
        }
    }

    // -------------------------------------------------------- serialization

    private fun san(s: String): String = s.replace(Regex("[|;,]"), "").take(16)

    private fun serialize(msg: NetMsg): String = when (msg) {
        is NetMsg.Hello -> "YS1|HELLO|$localId|${san(msg.name)}|${msg.team}"
        is NetMsg.Roster -> buildString {
            append("YS1|ROSTER|").append(localId).append('|')
            append(msg.hostId).append('|').append(msg.mode).append('|').append(msg.targetScore)
            for (e in msg.entries) {
                append('|').append(e.id).append(',').append(san(e.name)).append(',')
                    .append(e.team).append(',').append(e.kills).append(',')
                    .append(e.deaths).append(',').append(if (e.alive) "1" else "0")
            }
        }
        is NetMsg.Shot -> "YS1|SHOT|$localId|${msg.color}|${msg.areaFracX}|${msg.ts}"
        is NetMsg.Ack -> "YS1|ACK|$localId|${msg.shooterId}|${msg.ts}"
        is NetMsg.KillReq -> "YS1|KILLREQ|$localId|${msg.victimId}|${msg.ts}"
        is NetMsg.Kill -> "YS1|KILL|${msg.killerId}|${msg.victimId}|${msg.ts}"
        is NetMsg.Respawn -> "YS1|RESPAWN|$localId"
        is NetMsg.Restart -> "YS1|RESTART|$localId"
    }

    private fun parse(text: String): NetMsg? {
        val p = text.split("|")
        if (p.size < 3 || p[0] != "YS1") return null
        val sender = p[2]
        if (sender == localId) return null
        return when (p[1]) {
            "HELLO" -> if (p.size >= 5) NetMsg.Hello(sender, p[3], p[4]) else null
            "ROSTER" -> if (p.size >= 6) parseRoster(p) else null
            "SHOT" -> if (p.size >= 6) {
                NetMsg.Shot(sender, p[3], p[4].toIntOrNull() ?: 0, p[5].toLongOrNull() ?: 0)
            } else null
            "ACK" -> if (p.size >= 5) NetMsg.Ack(sender, p[3], p[4].toLongOrNull() ?: 0) else null
            "KILLREQ" -> if (p.size >= 5) NetMsg.KillReq(sender, p[3], p[4].toLongOrNull() ?: 0) else null
            "KILL" -> if (p.size >= 5) NetMsg.Kill(sender, p[3], p[4].toLongOrNull() ?: 0) else null
            "RESPAWN" -> if (p.size >= 3) NetMsg.Respawn(sender) else null
            "RESTART" -> if (p.size >= 3) NetMsg.Restart(sender) else null
            else -> null
        }
    }

    private fun parseRoster(p: List<String>): NetMsg.Roster? {
        return try {
            val entries = ArrayList<RosterEntry>()
            for (i in 6 until p.size) {
                val f = p[i].split(",")
                if (f.size < 6) continue
                entries.add(RosterEntry(f[0], f[1], f[2], f[3].toInt(), f[4].toInt(), f[5] == "1"))
            }
            NetMsg.Roster(p[3], p[4], p[5].toInt(), entries)
        } catch (_: Exception) {
            null
        }
    }
}