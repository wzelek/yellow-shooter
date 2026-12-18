package com.yellowshooter.app

/**
 * Pure game state + rules. No Android dependencies, so it stays testable
 * (see app/src/test) and cheap. All mutation goes through the orchestrator
 * (MainActivity), driven by network events.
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

enum class KillBonus { NONE, LONG_RANGE }

/** Outcome of a validated kill — drives feed, banners, XP and scoring. */
data class KillResult(
    val killerId: String,
    val victimId: String,
    val points: Int,
    val bonus: KillBonus,
    val firstBlood: Boolean,
    val streak: Int,
    val streakAnnouncement: String?,
    val xp: Int,
)

data class PlayerState(
    val id: String,
    var name: String,
    var team: VestColor?,
    var kills: Int = 0,
    var score: Int = 0,
    var deaths: Int = 0,
    var alive: Boolean = true,
    var streak: Int = 0,
    var bestStreak: Int = 0,
    var lastKillTs: Long = 0L,
    var lastFireTs: Long = 0L,
)

class GameModel(val localId: String) {
    companion object {
        /** Blob smaller than this crop fraction counts as a long-range shot. */
        const val LONG_RANGE_AREA_FRAC = 0.02f
        const val XP_PER_POINT = 100
        const val XP_STREAK_BONUS = 50
        const val XP_PER_LEVEL = 500
    }

    var mode: GameMode = GameMode.DEATHMATCH
    var targetScore: Int = 10
    val players = LinkedHashMap<String, PlayerState>()
    var hostId: String? = null
    var matchOver: Boolean = false
    private var firstBloodDone = false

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

    fun applyKill(
        killerId: String,
        victimId: String,
        nowMs: Long,
        areaFrac: Float = 0f,
    ): KillResult? {
        val k = players[killerId] ?: return null
        val v = players[victimId] ?: return null

        val longRange = areaFrac > 0.0001f && areaFrac <= LONG_RANGE_AREA_FRAC
        val points = if (longRange) 2 else 1
        val firstBlood = !firstBloodDone
        if (firstBlood) firstBloodDone = true

        k.kills++
        k.score += points
        k.streak++
        if (k.streak > k.bestStreak) k.bestStreak = k.streak
        k.lastKillTs = nowMs
        v.alive = false
        v.deaths++
        v.streak = 0 // dying breaks the victim's streak

        val announcement = when (k.streak) {
            2 -> "DOUBLE KILL"
            3 -> "TRIPLE KILL"
            5 -> "KILLING SPREE"
            7 -> "RAMPAGE"
            10 -> "UNSTOPPABLE"
            else -> if (k.streak >= 12 && k.streak % 5 == 0) "UNSTOPPABLE x$k.streak" else null
        }
        val xp = points * XP_PER_POINT + (if (announcement != null) XP_STREAK_BONUS else 0)

        recomputeMatchOver()
        return KillResult(
            killerId = killerId,
            victimId = victimId,
            points = points,
            bonus = if (longRange) KillBonus.LONG_RANGE else KillBonus.NONE,
            firstBlood = firstBlood,
            streak = k.streak,
            streakAnnouncement = announcement,
            xp = xp,
        )
    }

    fun applyRespawn(id: String) {
        players[id]?.alive = true
    }

    fun applyRestart() {
        for (p in players.values) {
            p.kills = 0
            p.score = 0
            p.deaths = 0
            p.alive = true
            p.streak = 0
            p.bestStreak = 0
            p.lastKillTs = 0
        }
        matchOver = false
        firstBloodDone = false
    }

    private fun recomputeMatchOver() {
        if (mode == GameMode.TEAM) {
            matchOver = teamScore(VestColor.YELLOW) >= targetScore ||
                    teamScore(VestColor.RED) >= targetScore
        } else {
            matchOver = players.values.any { it.score >= targetScore }
        }
    }

    fun teamScore(team: VestColor): Int =
        players.values.filter { it.team == team }.sumOf { it.score }

    fun leaderboard(): List<PlayerState> =
        players.values.sortedWith(compareByDescending<PlayerState> { it.score }.thenBy { it.name })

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

/** Lifetime progression: XP -> level -> rank title. */
object Ranks {
    fun levelForXp(xp: Int): Int = 1 + xp / GameModel.XP_PER_LEVEL

    fun titleForLevel(level: Int): String = when {
        level >= 11 -> "Legenda"
        level >= 9 -> "Elita"
        level >= 7 -> "Weteran"
        level >= 5 -> "Strzelec"
        level >= 3 -> "Celny"
        else -> "Rekrut"
    }
}