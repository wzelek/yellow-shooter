package com.yellowshooter.app

/**
 * LAN wire protocol: text messages `YS1|TYPE|sender|...` shipped over
 * WebRTC data channels. Pure Kotlin — unit-testable without Android.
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
    data class KillReq(val killerId: String, val victimId: String, val ts: Long, val areaFracX: Int) : NetMsg()
    data class Kill(val killerId: String, val victimId: String, val ts: Long, val areaFracX: Int) : NetMsg()
    data class Respawn(val id: String) : NetMsg()
    data class Restart(val by: String) : NetMsg()
}

data class RosterEntry(
    val id: String,
    val name: String,
    val team: String,
    val kills: Int,
    val score: Int,
    val deaths: Int,
    val alive: Boolean,
)

object NetProtocol {
    private const val PREFIX = "YS1"

    /** Names must not contain protocol separators; cap length. */
    fun sanitize(s: String): String = s.replace(Regex("[|;,]"), "").take(16)

    fun serialize(msg: NetMsg, senderId: String): String = when (msg) {
        is NetMsg.Hello -> "$PREFIX|HELLO|$senderId|${sanitize(msg.name)}|${msg.team}"
        is NetMsg.Roster -> buildString {
            append("$PREFIX|ROSTER|").append(senderId).append('|')
            append(msg.hostId).append('|').append(msg.mode).append('|').append(msg.targetScore)
            for (e in msg.entries) {
                append('|').append(e.id).append(',').append(sanitize(e.name)).append(',')
                    .append(e.team).append(',').append(e.kills).append(',')
                    .append(e.score).append(',').append(e.deaths).append(',')
                    .append(if (e.alive) "1" else "0")
            }
        }
        is NetMsg.Shot -> "$PREFIX|SHOT|$senderId|${msg.color}|${msg.areaFracX}|${msg.ts}"
        is NetMsg.Ack -> "$PREFIX|ACK|$senderId|${msg.shooterId}|${msg.ts}"
        is NetMsg.KillReq -> "$PREFIX|KILLREQ|$senderId|${msg.victimId}|${msg.ts}|${msg.areaFracX}"
        is NetMsg.Kill -> "$PREFIX|KILL|${msg.killerId}|${msg.victimId}|${msg.ts}|${msg.areaFracX}"
        is NetMsg.Respawn -> "$PREFIX|RESPAWN|$senderId"
        is NetMsg.Restart -> "$PREFIX|RESTART|$senderId"
    }

    /**
     * Parses a wire message. Returns null for garbage, unknown types and
     * messages sent by [localId] (own broadcast echo).
     */
    fun parse(text: String, localId: String): NetMsg? {
        val p = text.split("|")
        if (p.size < 3 || p[0] != PREFIX) return null
        val sender = p[2]
        if (sender == localId) return null
        return when (p[1]) {
            "HELLO" -> if (p.size >= 5) NetMsg.Hello(sender, p[3], p[4]) else null
            "ROSTER" -> if (p.size >= 6) parseRoster(p) else null
            "SHOT" -> if (p.size >= 6) {
                val area = p[4].toIntOrNull() ?: return null
                val ts = p[5].toLongOrNull() ?: return null
                NetMsg.Shot(sender, p[3], area, ts)
            } else null
            "ACK" -> if (p.size >= 5) {
                val ts = p[4].toLongOrNull() ?: return null
                NetMsg.Ack(sender, p[3], ts)
            } else null
            "KILLREQ" -> if (p.size >= 5) {
                val ts = p[4].toLongOrNull() ?: return null
                val area = if (p.size >= 6) (p[5].toIntOrNull() ?: 0) else 0
                NetMsg.KillReq(sender, p[3], ts, area)
            } else null
            "KILL" -> if (p.size >= 5) {
                val ts = p[4].toLongOrNull() ?: return null
                val area = if (p.size >= 6) (p[5].toIntOrNull() ?: 0) else 0
                NetMsg.Kill(sender, p[3], ts, area)
            } else null
            "RESPAWN" -> NetMsg.Respawn(sender)
            "RESTART" -> NetMsg.Restart(sender)
            else -> null
        }
    }

    private fun parseRoster(p: List<String>): NetMsg.Roster? {
        return try {
            val entries = ArrayList<RosterEntry>()
            for (i in 6 until p.size) {
                val f = p[i].split(",")
                if (f.size < 7) continue
                entries.add(RosterEntry(f[0], f[1], f[2], f[3].toInt(), f[4].toInt(), f[5].toInt(), f[6] == "1"))
            }
            NetMsg.Roster(p[3], p[4], p[5].toInt(), entries)
        } catch (_: Exception) {
            null
        }
    }
}