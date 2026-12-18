package com.yellowshooter.app

/**
 * Pure game state + rules. No Android dependencies, so it stays testable
 * and cheap. All mutation goes through the orchestrator (MainActivity),
 * driven by network events.
 */
enum class GameMode {
    DEATHMATCH, TEAM, PRACTICE;

    fun netName(): String = when (this) {
        DEATHMATCH -> "DM"
        TEAM -> "TEAM"
        PRACTICE -> "PRAC"
    }

    companion object {
        fun fromNetName(s: String?): GameMode = when (s) {
            "TEAM" -> TEAM
            "PRAC" -> PRACTICE
            else -> DEATHMATCH
        }
    }
}

data class PlayerState(
    val id: String,
    var name: String,
    var team: VestColor?,
    var kills: Int = 0,
    var deaths: Int = 0,
    var alive: Boolean = true,
    var lastKillTs: Long = 0L,
    var lastFireTs: Long = 0L,
)

class GameModel(val localId: String) {
    var mode: GameMode = GameMode.DEATHMATCH
    var targetScore: Int = 10
    val players = LinkedHashMap<String, PlayerState>()
    var hostId: String? = null
    var matchOver: Boolean = false

    fun ensureLocal(name: String): PlayerState =
        players.getOrPut(localId) { PlayerState(localId, name, null) }

    fun local(): PlayerState? = players[localId]

    /** What vest color this player wears (what others may shoot at). */
    fun wearColor(p: PlayerState): VestColor =
        if (mode == GameMode.TEAM) (p.team ?: VestColor.YELLOW) else VestColor.YELLOW

    /** null = kill is valid, otherwise a reason string. */
    fun validateKill(killerId: String, victimId: String, nowMs: Long): String? {
        val k = players[killerId] ?: return "unknown killer"
        val v = players[victimId] ?: return "unknown victim"
        if (killerId == victimId) return "self kill"
        if (!k.alive) return "killer dead"
        if (!v.alive) return "victim already dead"
        if (matchOver) return "match over"
        if (nowMs - k.lastKillTs < 600) return "killer cooldown"
        if (mode == GameMode.TEAM) {
            val kt = k.team ?: return "killer teamless"
            val vt = v.team ?: return "victim teamless"
            if (kt == vt) return "same team"
        }
        return null
    }

    fun applyKill(killerId: String, victimId: String, nowMs: Long) {
        val k = players[killerId] ?: return
        val v = players[victimId] ?: return
        k.kills++
        k.lastKillTs = nowMs
        v.alive = false
        v.deaths++
        recomputeMatchOver()
    }

    fun applyRespawn(id: String) {
        players[id]?.alive = true
    }

    fun applyRestart() {
        for (p in players.values) {
            p.kills = 0
            p.deaths = 0
            p.alive = true
            p.lastKillTs = 0
        }
        matchOver = false
    }

    private fun recomputeMatchOver() {
        if (mode == GameMode.TEAM) {
            matchOver = teamKills(VestColor.YELLOW) >= targetScore ||
                    teamKills(VestColor.RED) >= targetScore
        } else {
            matchOver = players.values.any { it.kills >= targetScore }
        }
    }

    fun teamKills(team: VestColor): Int =
        players.values.filter { it.team == team }.sumOf { it.kills }

    fun leaderboard(): List<PlayerState> =
        players.values.sortedWith(compareByDescending<PlayerState> { it.kills }.thenBy { it.name })

    /** Assigns a newcomer to the smaller team (ties -> YELLOW). */
    fun assignTeamForNewcomer(): VestColor {
        if (mode != GameMode.TEAM) return VestColor.YELLOW
        val y = players.values.count { it.team == VestColor.YELLOW }
        val r = players.values.count { it.team == VestColor.RED }
        return if (y <= r) VestColor.YELLOW else VestColor.RED
    }

    fun resetTeamsIfModeChanged() {
        if (mode != GameMode.TEAM) {
            for (p in players.values) p.team = null
        }
    }
}