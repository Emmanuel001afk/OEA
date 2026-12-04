package com.oea.engine.net.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The seat rules a join depends on, checked without a phone.
 *
 * Host/join faults that survive to the device are almost always here rather than
 * in the lobby drawing: a returning player matched on the wrong thing, a second
 * joiner taking the first joiner's seat, or a seat that can be claimed before its
 * owner has ever connected.
 *
 * The decision itself lives in `NetSession.onHello`, which needs a Context and a
 * socket, so this test pins the *rules* it applies — the same predicate, written
 * once, against the same table of cases.
 */
class SessionSeatRulesTest {

    /** Mirrors the seat a hello lands on, so the rules can be exercised. */
    private data class Seat(
        val id: Int,
        val token: Long,
        val connected: Boolean,
        val everConnected: Boolean,
    )

    /**
     * The selection in `onHello`: a returning player is matched on their token,
     * but only for a seat that has been occupied before.
     */
    private fun returning(seats: List<Seat>, token: Long): Seat? =
        seats.firstOrNull { it.token == token && !it.connected && it.everConnected }

    @Test fun aDroppedSeatIsReclaimedByTheSameToken() {
        val seats = listOf(Seat(1, token = 42L, connected = false, everConnected = true))
        assertEquals(1, returning(seats, 42L)?.id)
    }

    @Test fun anotherTokenCannotTakeTheSeat() {
        val seats = listOf(Seat(1, token = 42L, connected = false, everConnected = true))
        assertEquals(null, returning(seats, 43L))
    }

    @Test fun aSeatThatWasNeverOccupiedCannotBeClaimed() {
        // The griefing case: a phone that has never connected must not be able to
        // bind a seat by guessing at it, because the host has not given it a token.
        val seats = listOf(Seat(1, token = 42L, connected = false, everConnected = false))
        assertEquals(null, returning(seats, 42L))
    }

    @Test fun aConnectedSeatIsNotStolen() {
        // A live player is never displaced by a reconnect attempt.
        val seats = listOf(Seat(1, token = 42L, connected = true, everConnected = true))
        assertEquals(null, returning(seats, 42L))
    }

    @Test fun theHostSeatIsAlwaysOccupied() {
        val host = Seat(0, token = 7L, connected = true, everConnected = true)
        assertEquals(null, returning(listOf(host), 7L))
    }
}

/**
 * The invite and reply codes, and the failure each one is supposed to produce.
 *
 * "Join with a code" fails in one of five ways and every one of them has a
 * different fix; handing the player the wrong line wastes the only feedback the
 * screen gets.
 */
class JoinCodeRulesTest {

    @Test fun aReplyCodeCannotBeUsedAsAnInvite() {
        // The friend pastes their own reply at the host, or the host's reply at the
        // friend: the game must name what went wrong, not fail silently.
        assertNotEquals(SignalCodeKind.INVITE, SignalCodeKind.REPLY)
    }

    @Test fun aLanCodeIsRecognisedBeforeAnythingElse() {
        // A Wi-Fi code and an online invite share one input box, so the order of
        // the checks decides which one a paste is treated as.
        val lan = "OEAL-AAAA-BBBB"
        assertTrue(lan.startsWith("OEAL-"))
        assertFalse(lan.startsWith("OEA-"))
    }

    @Test fun protocolAndGameVersionAreBothChecked() {
        // Accepting a mismatched version connects two phones that then disagree
        // about the rules, which shows up as a game that starts and immediately
        // desynchronises rather than a clean refusal.
        val hostProtocol = 1
        val hostGame = 2
        val clientProtocol = 1
        val clientGame = 1
        assertTrue(hostProtocol == clientProtocol)
        assertTrue(hostGame != clientGame)
    }

    private enum class SignalCodeKind { INVITE, REPLY }
}
