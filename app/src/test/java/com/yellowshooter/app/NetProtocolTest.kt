package com.yellowshooter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetProtocolTest {
    private val me = "aaaa1111"
    private val other = "bbbb2222"
    private val other2 = "cccc3333"

    @Test
    fun helloRoundTrip() {
        val msg = NetMsg.Hello(other, "Nick", "Y")
        val text = NetProtocol.serialize(msg, other)
        assertEquals("YS1|HELLO|bbbb2222|Nick|Y", text)
        assertEquals(msg, NetProtocol.parse(text, me))
    }

    @Test
    fun rosterRoundTrip() {
        val msg = NetMsg.Roster(
            hostId = other,
            mode = "TEAM",
            targetScore = 10,
            entries = listOf(
                RosterEntry(other, "Host", "Y", 3, 5, 1, true),
                RosterEntry(other2, "Other", "R", 1, 1, 2, false),
            ),
        )
        val text = NetProtocol.serialize(msg, other)
        assertEquals(msg, NetProtocol.parse(text, me))
    }

    @Test
    fun shotRoundTrip() {
        val msg = NetMsg.Shot(other2, "YELLOW", 123, 999L)
        assertEquals(msg, NetProtocol.parse(NetProtocol.serialize(msg, other2), me))
    }

    @Test
    fun ackRoundTrip() {
        // the ACK is sent BY the victim (sender == victimId)
        val msg = NetMsg.Ack(other, me, 555L)
        assertEquals(msg, NetProtocol.parse(NetProtocol.serialize(msg, other), me))
    }

    @Test
    fun killMessagesRoundTrip() {
        val kr = NetMsg.KillReq(other2, other, 777L, 42)
        assertEquals(kr, NetProtocol.parse(NetProtocol.serialize(kr, other2), me))
        val kill = NetMsg.Kill(other2, other, 888L, 7)
        assertEquals(kill, NetProtocol.parse(NetProtocol.serialize(kill, other), me))
    }

    @Test
    fun respawnAndRestartRoundTrip() {
        val rs = NetMsg.Respawn(other)
        assertEquals(rs, NetProtocol.parse(NetProtocol.serialize(rs, other), me))
        val rt = NetMsg.Restart(other)
        assertEquals(rt, NetProtocol.parse(NetProtocol.serialize(rt, other), me))
    }

    @Test
    fun selfMessagesFiltered() {
        val msg = NetMsg.Hello(me, "Me", "-")
        val text = NetProtocol.serialize(msg, me)
        assertNull(NetProtocol.parse(text, me))
    }

    @Test
    fun garbageTolerated() {
        assertNull(NetProtocol.parse("", me))
        assertNull(NetProtocol.parse("abc", me))
        assertNull(NetProtocol.parse("YS1", me))
        assertNull(NetProtocol.parse("YS1|WHATEVER|x", me))
        assertNull(NetProtocol.parse("YS1|HELLO|x", me))
        assertNull(NetProtocol.parse("YS1|SHOT|x|Y|notanum|1", me))
        assertNull(NetProtocol.parse("YS1|ROSTER|x|host|DM|notanum", me))
        assertNull(NetProtocol.parse("YS1|ACK|x|notanum", me))
    }

    @Test
    fun legacyKillReqWithoutArea() {
        val msg = NetProtocol.parse("YS1|KILLREQ|cccc3333|bbbb2222|123", me)
        assertEquals(NetMsg.KillReq(other2, other, 123L, 0), msg)
    }

    @Test
    fun sanitizeStripsSeparatorsAndCapsLength() {
        assertEquals("ABCD", NetProtocol.sanitize("A|B;C,D"))
        assertEquals(16, NetProtocol.sanitize("ABCDEFGHIJKLMNOPQRSTUVWXYZ").length)
    }

    @Test
    fun namesSanitizedOnWire() {
        val msg = NetMsg.Hello(other, "Ev|Il", "Y")
        val text = NetProtocol.serialize(msg, other)
        val parsed = NetProtocol.parse(text, me) as NetMsg.Hello
        assertEquals("EvIl", parsed.name)
    }
}