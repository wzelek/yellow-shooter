package com.yellowshooter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameModelTest {

    private fun dmModel(): GameModel {
        val m = GameModel("p1")
        m.mode = GameMode.DEATHMATCH
        m.players["p1"] = PlayerState("p1", "Ana", null)
        m.players["p2"] = PlayerState("p2", "Ola", null)
        m.players["p3"] = PlayerState("p3", "Piotr", null)
        return m
    }

    private fun teamModel(): GameModel {
        val m = GameModel("p1")
        m.mode = GameMode.TEAM
        m.players["p1"] = PlayerState("p1", "Ana", VestColor.RED)
        m.players["p2"] = PlayerState("p2", "Ola", VestColor.YELLOW)
        m.players["p3"] = PlayerState("p3", "Piotr", VestColor.RED)
        return m
    }

    @Test
    fun validateBasics() {
        val m = dmModel()
        assertNull(m.validateKill("p1", "p2", 10_000))
        assertEquals("self kill", m.validateKill("p1", "p1", 10_000))
        assertEquals("unknown killer", m.validateKill("zz", "p2", 10_000))
        assertEquals("unknown victim", m.validateKill("p1", "zz", 10_000))
    }

    @Test
    fun deadPlayersRejected() {
        val m = dmModel()
        m.applyKill("p2", "p1", 10_000) // p1 dies
        assertEquals("killer dead", m.validateKill("p1", "p3", 20_000))
        assertEquals("victim already dead", m.validateKill("p3", "p1", 20_000))
    }

    @Test
    fun cooldownRejectsRapidKill() {
        val m = dmModel()
        m.applyKill("p1", "p2", 10_000)
        m.applyRespawn("p2")
        assertEquals("killer cooldown", m.validateKill("p1", "p2", 10_300))
        assertNull(m.validateKill("p1", "p2", 10_600))
    }

    @Test
    fun teamModeRules() {
        val m = teamModel()
        assertEquals("same team", m.validateKill("p1", "p3", 10_000)) // both RED
        assertNull(m.validateKill("p1", "p2", 10_000)) // RED vs YELLOW
        val res = m.applyKill("p1", "p2", 10_000)
        assertNotNull(res)
        assertEquals(1, res!!.points)
        assertEquals(1, m.teamScore(VestColor.RED))
        assertEquals(0, m.teamScore(VestColor.YELLOW))
    }

    @Test
    fun standardAndLongRangePoints() {
        val m = dmModel()
        val r1 = m.applyKill("p1", "p2", 10_000, areaFrac = 0.5f)
        assertEquals(1, r1!!.points)
        assertEquals(KillBonus.NONE, r1.bonus)
        m.applyRespawn("p2")
        val r2 = m.applyKill("p1", "p3", 20_000, areaFrac = 0.01f)
        assertEquals(2, r2!!.points)
        assertEquals(KillBonus.LONG_RANGE, r2.bonus)
        assertEquals(3, m.players["p1"]!!.score)
        m.applyRespawn("p3")
        val r3 = m.applyKill("p1", "p2", 30_000, areaFrac = 0f) // unknown area -> standard
        assertEquals(1, r3!!.points)
        assertEquals(4, m.players["p1"]!!.score)
    }

    @Test
    fun firstBloodAndStreaks() {
        val m = dmModel()
        val k1 = m.applyKill("p1", "p2", 10_000)
        assertTrue(k1!!.firstBlood)
        assertNull(k1.streakAnnouncement) // streak of 1 has no announcement
        assertEquals(1, k1.streak)

        m.applyRespawn("p2")
        val k2 = m.applyKill("p1", "p3", 20_000)
        assertEquals(2, k2!!.streak)
        assertEquals("DOUBLE KILL", k2.streakAnnouncement)
        assertFalse(k2.firstBlood)

        m.applyRespawn("p3")
        val k3 = m.applyKill("p1", "p2", 30_000)
        assertEquals("TRIPLE KILL", k3!!.streakAnnouncement)

        // p1 dies -> its streak breaks
        m.applyRespawn("p2")
        m.applyKill("p2", "p1", 40_000)
        assertEquals(0, m.players["p1"]!!.streak)

        m.applyRespawn("p1")
        val k5 = m.applyKill("p1", "p3", 50_000)
        assertEquals(1, k5!!.streak)
        assertNull(k5.streakAnnouncement)
    }

    @Test
    fun higherStreakAnnouncements() {
        val m = dmModel()
        // climb to a 5-streak: alternate victims so cooldown/team rules never bite
        val victims = listOf("p2", "p3", "p2", "p3", "p2")
        var t = 10_000L
        var last: KillResult? = null
        for (v in victims) {
            m.applyRespawn(v)
            last = m.applyKill("p1", v, t)
            t += 1000
        }
        assertEquals("KILLING SPREE", last!!.streakAnnouncement)
        assertEquals(5, last.streak)
        // the 5-streak milestone kill pays base + streak bonus
        assertEquals(GameModel.XP_PER_POINT + GameModel.XP_STREAK_BONUS, last.xp)
    }

    @Test
    fun xpAccounting() {
        val m = dmModel()
        val k1 = m.applyKill("p1", "p2", 10_000)
        assertEquals(GameModel.XP_PER_POINT, k1!!.xp)
        m.applyRespawn("p2")
        val k2 = m.applyKill("p1", "p3", 20_000) // double kill -> +50 bonus
        assertEquals(GameModel.XP_PER_POINT + GameModel.XP_STREAK_BONUS, k2!!.xp)
    }

    @Test
    fun matchOverStopsFurtherKills() {
        val m = dmModel()
        m.targetScore = 2
        m.applyKill("p1", "p2", 10_000)
        assertFalse(m.matchOver)
        m.applyRespawn("p2")
        m.applyKill("p1", "p2", 20_000) // score 2 -> over
        assertTrue(m.matchOver)
        assertEquals("match over", m.validateKill("p1", "p3", 30_000))
    }

    @Test
    fun teamMatchOver() {
        val m = teamModel()
        m.targetScore = 2
        m.applyKill("p1", "p2", 10_000) // RED +1
        m.applyRespawn("p2")
        m.applyKill("p3", "p2", 20_000) // RED +1 -> RED has 2
        assertTrue(m.matchOver)
    }

    @Test
    fun restartResetsEverything() {
        val m = dmModel()
        m.applyKill("p1", "p2", 10_000)
        m.applyRespawn("p2")
        m.applyKill("p1", "p3", 20_000)
        m.applyRestart()
        for (p in m.players.values) {
            assertEquals(0, p.score)
            assertEquals(0, p.kills)
            assertEquals(0, p.deaths)
            assertEquals(0, p.streak)
            assertEquals(0, p.bestStreak)
            assertTrue(p.alive)
        }
        assertFalse(m.matchOver)
        val res = m.applyKill("p1", "p2", 30_000)
        assertTrue(res!!.firstBlood) // first blood available again
    }

    @Test
    fun wearColorAndLeaderboard() {
        val dm = dmModel()
        assertEquals(VestColor.YELLOW, dm.wearColor(dm.players["p1"]!!))
        val tm = teamModel()
        assertEquals(VestColor.RED, tm.wearColor(tm.players["p1"]!!))
        assertEquals(VestColor.YELLOW, tm.wearColor(tm.players["p2"]!!))
        tm.applyKill("p1", "p2", 10_000)
        val lb = tm.leaderboard()
        assertEquals("p1", lb[0].id)
    }

    @Test
    fun newcomerTeamAssignment() {
        val m = teamModel() // RED:2, YELLOW:1
        assertEquals(VestColor.YELLOW, m.assignTeamForNewcomer()) // yellow is smaller
        m.players["p4"] = PlayerState("p4", "X", VestColor.YELLOW) // YELLOW:2, RED:2 -> tie
        assertEquals(VestColor.YELLOW, m.assignTeamForNewcomer())  // tie -> YELLOW
        m.players["p5"] = PlayerState("p5", "Y", VestColor.YELLOW) // YELLOW:3, RED:2
        assertEquals(VestColor.RED, m.assignTeamForNewcomer())     // red is smaller
    }

    @Test
    fun ranksProgression() {
        assertEquals(1, Ranks.levelForXp(0))
        assertEquals(1, Ranks.levelForXp(499))
        assertEquals(2, Ranks.levelForXp(500))
        assertEquals(11, Ranks.levelForXp(5000))
        assertEquals("Rekrut", Ranks.titleForLevel(1))
        assertEquals("Celny", Ranks.titleForLevel(3))
        assertEquals("Strzelec", Ranks.titleForLevel(5))
        assertEquals("Weteran", Ranks.titleForLevel(7))
        assertEquals("Elita", Ranks.titleForLevel(Ranks.levelForXp(4000)))
        assertEquals("Legenda", Ranks.titleForLevel(11))
    }
}