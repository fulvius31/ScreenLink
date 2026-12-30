package com.sangiorgisrl.screenlink.session

import com.sangiorgisrl.screenlink.net.Connectivity
import com.sangiorgisrl.screenlink.net.NetworkPath
import com.sangiorgisrl.screenlink.ssh.TransportEnd
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * What the terminal decides when a tab's transport stops.
 *
 * The whole fix for "the SSH connection stopped working when I changed network" lives
 * in this table: a tunnel that died under a tab the user is still in is re-dialled,
 * everything else is left alone. Each row is a mistake the app would otherwise make -
 * resurrecting a session the user ended, hammering a server that refused the key,
 * spending the re-dial budget while the phone has no route at all.
 */
class TerminalFollowTest {

    private val online = Connectivity(paths = setOf(1L), defaultPath = 1L)
    private val offline = Connectivity(paths = emptySet(), defaultPath = null)

    @Test
    fun `a link that died under a live tab is re-dialled`() {
        val decision = TerminalFollow.decide(TransportEnd.LinkDied, attempts = 0, network = online)
        assertEquals(FollowDecision.Dial(attempt = 1, delayMs = NetworkPath.SETTLE_MS), decision)
    }

    @Test
    fun `a failed dial is retried too - the VPN may still be coming back up`() {
        // The honest failure right after a handover is "refused", "no route" or a
        // timeout, because the tunnel has not been re-established yet. Giving up on the
        // first one of those is what made the connection look permanently broken.
        assertTrue(
            TerminalFollow.decide(TransportEnd.Failed, attempts = 0, network = online)
                is FollowDecision.Dial,
        )
    }

    @Test
    fun `a session the remote ended is NOT re-dialled`() {
        // `exit`, a logout, or a Screen window that closed: the command finished, and a
        // new dial would undo what the user just did.
        assertEquals(
            FollowDecision.LeaveClosed,
            TerminalFollow.decide(TransportEnd.RemoteClosed, attempts = 0, network = online),
        )
    }

    @Test
    fun `a tab the user closed is NOT re-dialled`() {
        assertEquals(
            FollowDecision.LeaveClosed,
            TerminalFollow.decide(TransportEnd.ClosedByApp, attempts = 0, network = online),
        )
        // Not even when the phone happens to be offline at that moment.
        assertEquals(
            FollowDecision.LeaveClosed,
            TerminalFollow.decide(TransportEnd.ClosedByApp, attempts = 3, network = offline),
        )
    }

    @Test
    fun `a refusal stops instead of dialling again`() {
        // Same key, same credentials, same answer - and repeated handshakes against a
        // refused host key is the shape a man-in-the-middle probe has.
        assertEquals(
            FollowDecision.NeedsHuman,
            TerminalFollow.decide(TransportEnd.Refused, attempts = 0, network = online),
        )
        assertEquals(
            FollowDecision.NeedsHuman,
            TerminalFollow.decide(TransportEnd.Refused, attempts = 0, network = offline),
        )
    }

    @Test
    fun `with no network the tab is held, not failed and not counted`() {
        val decision = TerminalFollow.decide(TransportEnd.LinkDied, attempts = 2, network = offline)
        assertEquals(FollowDecision.AwaitNetwork, decision)
    }

    @Test
    fun `each re-dial counts the previous one and waits longer`() {
        val first = TerminalFollow.decide(
            TransportEnd.LinkDied,
            attempts = 0,
            network = online,
        ) as FollowDecision.Dial
        val second = TerminalFollow.decide(
            TransportEnd.LinkDied,
            attempts = 1,
            network = online,
        ) as FollowDecision.Dial
        assertEquals(1, first.attempt)
        assertEquals(2, second.attempt)
        assertTrue(second.delayMs >= first.delayMs)
    }

    @Test
    fun `the automatic attempts run out and hand the tab back`() {
        assertEquals(
            FollowDecision.GaveUp,
            TerminalFollow.decide(
                TransportEnd.LinkDied,
                attempts = NetworkPath.MAX_AUTO_DIALS,
                network = online,
            ),
        )
    }

    @Test
    fun `a stalled link is treated as a dead one`() {
        // The writer stopped being drained, so the session is dead in practice; keeping
        // it would drop the user's typing.
        assertTrue(
            TerminalFollow.decide(TransportEnd.Stalled, attempts = 0, network = online)
                is FollowDecision.Dial,
        )
    }
}
