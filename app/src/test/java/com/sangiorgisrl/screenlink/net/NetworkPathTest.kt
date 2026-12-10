package com.sangiorgisrl.screenlink.net

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * When has the phone's network path moved enough that a socket dialled on the old one
 * can no longer be trusted?
 *
 * The case this exists for is a saved server that is only reachable through a VPN.
 * Android binds a socket to the network that was default when the socket was created
 * and never re-tags it, so a tunnel opened over Wi-Fi does not move to cellular, and a
 * tunnel opened while the VPN is re-establishing itself over the new radio keeps
 * leaving over the physical network. The app cannot repair a socket; it can only dial a
 * new one, and the first step is noticing that this one belongs to a path that is gone.
 */
class NetworkPathTest {

    private val wifi = Connectivity(paths = setOf(100L), defaultPath = 100L)
    private val cellular = Connectivity(paths = setOf(200L), defaultPath = 200L)
    private val vpnOverWifi = Connectivity(
        paths = setOf(100L, 300L),
        defaultPath = 300L,
        viaVpn = true,
        hasVpnPath = true,
    )
    private val offline = Connectivity(paths = emptySet(), defaultPath = null)

    @Test
    fun `a new default network is a move`() {
        assertTrue(NetworkPath.moved(wifi, cellular))
    }

    @Test
    fun `a network appearing or disappearing under an unchanged default is a move`() {
        // The handover a VPN user actually hits: Wi-Fi dies, the VPN network stays the
        // default, and the tunnel that ran through the Wi-Fi is now routed nowhere.
        val vpnOverCellular = Connectivity(
            paths = setOf(200L, 300L),
            defaultPath = 300L,
            viaVpn = true,
            hasVpnPath = true,
        )
        // The default network is the SAME in both readings: only the set of networks
        // underneath it changed, which is the whole point of watching both.
        assertEquals(vpnOverWifi.defaultPath, vpnOverCellular.defaultPath)
        assertTrue(NetworkPath.moved(vpnOverWifi, vpnOverCellular))
    }

    @Test
    fun `an unchanged path is not a move`() {
        assertFalse(NetworkPath.moved(wifi, wifi))
        assertFalse(NetworkPath.moved(vpnOverWifi, vpnOverWifi.copy(viaVpn = true)))
    }

    @Test
    fun `a tunnel coming up or going down is a move even if every handle stayed`() {
        // "I turned the VPN back on" is the event a user expects the app to act on, and a
        // VPN that re-establishes itself without a new Network object would otherwise look
        // like nothing happened at all: same handles, same default, different routing.
        val noTunnel = Connectivity(paths = setOf(100L), defaultPath = 100L)
        val tunnelUp = Connectivity(paths = setOf(100L), defaultPath = 100L, hasVpnPath = true)
        assertTrue(NetworkPath.moved(noTunnel, tunnelUp))
        assertTrue(NetworkPath.moved(tunnelUp, noTunnel))
        // The tunnel taking over this app's route, with the handle alone saying nothing
        // about it. Handles would not notice; the VPN flags are the safety net for that.
        val routeIsTunnel = Connectivity(
            paths = setOf(100L),
            defaultPath = 100L,
            viaVpn = true,
            hasVpnPath = true,
        )
        assertTrue(NetworkPath.moved(Connectivity(paths = setOf(100L), defaultPath = 100L), routeIsTunnel))
    }

    @Test
    fun `losing and regaining the network is a coming back`() {
        assertTrue(NetworkPath.cameBack(offline, wifi))
        // A path that was already there is a change, not a return: the caller probes
        // existing tunnels instead of dialling held tabs immediately.
        assertFalse(NetworkPath.cameBack(wifi, cellular))
        assertFalse(NetworkPath.cameBack(offline, offline))
    }

    @Test
    fun `offline means there is nothing to dial`() {
        assertFalse(offline.online)
        assertTrue(wifi.online)
        assertTrue(vpnOverWifi.online)
    }

    @Test
    fun `the first re-dial waits for the network to settle, not for the server`() {
        // The failure this wait is for is the VPN tunnel not being re-established yet,
        // so the FIRST wait is the one that has to cover the re-establishment.
        assertEquals(NetworkPath.SETTLE_MS, NetworkPath.dialDelayMs(1))
        assertEquals(NetworkPath.SETTLE_MS, NetworkPath.dialDelayMs(0))
    }

    @Test
    fun `later re-dials back off but stay capped`() {
        val delays = (2..12).map { NetworkPath.dialDelayMs(it) }
        // Growing: a phone walking between cells benefits from waiting for the route
        // rather than spending its attempts on it.
        assertTrue(delays.zipWithNext().all { (before, after) -> after >= before })
        // Bounded: a server that is simply down must not be hammered.
        assertTrue(delays.all { it in NetworkPath.SETTLE_MS..NetworkPath.MAX_BACKOFF_MS })
        assertEquals(NetworkPath.MAX_BACKOFF_MS, NetworkPath.dialDelayMs(40))
    }

    @Test
    fun `automatic dials are finite`() {
        assertTrue(NetworkPath.mayDial(1))
        assertTrue(NetworkPath.mayDial(NetworkPath.MAX_AUTO_DIALS))
        assertFalse(NetworkPath.mayDial(NetworkPath.MAX_AUTO_DIALS + 1))
        assertFalse(NetworkPath.mayDial(0))
        assertFalse(NetworkPath.mayDial(-1))
    }
}
