package com.sangiorgisrl.screenlink.net

import com.jcraft.jsch.JSchException
import com.sangiorgisrl.screenlink.R
import java.net.SocketTimeoutException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * What a timed-out dial is allowed to claim.
 *
 * The user-visible symptom that motivated this is a VPN-only server that stops answering
 * after the phone switches to mobile data: "Timed out reaching 10.8.1.10:22" reads like a
 * wrong address, and sends people checking the wrong thing. The app knows which network it
 * dialed over, and JSch says which half of the dial died, so the sentence can name the
 * cause instead of guessing.
 */
class DialDiagnosisTest {

    private val wifi = Connectivity(paths = setOf(1L), defaultPath = 1L)
    private val vpnOverWifi = Connectivity(
        paths = setOf(1L, 300L),
        defaultPath = 300L,
        viaVpn = true,
        hasVpnPath = true,
    )
    // The VPN exists on the phone but this app's sockets are not riding it: a per-app VPN
    // list or a split tunnel. It is a DIFFERENT fault from having no tunnel at all, and
    // the wording has to say so or the user goes looking in the wrong settings.
    private val vpnUpButNotForThisApp = Connectivity(
        paths = setOf(1L, 300L),
        defaultPath = 1L,
        viaVpn = false,
        hasVpnPath = true,
    )

    // --- which half of the dial died ------------------------------------------------

    @Test
    fun `a socket that was never answered is a connect timeout`() {
        // JSch nests the JDK's sentence inside its own.
        assertEquals(
            TimeoutPhase.ConnectStalled,
            DialDiagnosis.phaseOf(JSchException("java.net.SocketTimeoutException: Connect timed out")),
        )
        assertEquals(TimeoutPhase.ConnectStalled, DialDiagnosis.phaseOf(SocketTimeoutException("Connect timed out")))
    }

    @Test
    fun `a host that answered and then went quiet is a handshake timeout`() {
        // This is the MTU shape: the three-way handshake is small, so it completes, and
        // the first real packet (the SSH banner) is the one too big for the tunnel.
        assertEquals(
            TimeoutPhase.HandshakeStalled,
            DialDiagnosis.phaseOf(JSchException("java.net.SocketTimeoutException: Read timed out")),
        )
    }

    @Test
    fun `a timeout with no marker is treated as the common case`() {
        assertEquals(TimeoutPhase.ConnectStalled, DialDiagnosis.phaseOf(JSchException("timed out")))
    }

    // --- what the path reading rules in ---------------------------------------------

    @Test
    fun `a handshake timeout names the handshake whatever the path was`() {
        listOf<Connectivity?>(wifi, vpnOverWifi, vpnUpButNotForThisApp, Connectivity.offline, null)
            .forEach { path ->
                assertEquals(
                    R.string.err_timeout_handshake_stalled,
                    DialDiagnosis.timeoutRes(TimeoutPhase.HandshakeStalled, path),
                )
            }
    }

    @Test
    fun `no tunnel at all says so`() {
        assertEquals(
            R.string.err_timeout_no_vpn,
            DialDiagnosis.timeoutRes(TimeoutPhase.ConnectStalled, wifi),
        )
    }

    @Test
    fun `a tunnel that is up but not carrying this app says THAT`() {
        assertEquals(
            R.string.err_timeout_vpn_not_for_this_app,
            DialDiagnosis.timeoutRes(TimeoutPhase.ConnectStalled, vpnUpButNotForThisApp),
        )
    }

    @Test
    fun `a tunnel that is carrying this app points at the tunnel and the host`() {
        assertEquals(
            R.string.err_timeout_through_vpn,
            DialDiagnosis.timeoutRes(TimeoutPhase.ConnectStalled, vpnOverWifi),
        )
    }

    @Test
    fun `a phone that blocks this app background mobile data is named first`() {
        // The combination this exists for: Wi-Fi works, another SSH client on the same phone
        // works, ping works, and yet ScreenLink times out on 5G. The packets of an app whose
        // background mobile data is restricted are dropped rather than refused, and that
        // outranks anything the VPN could be blamed for.
        val restricted = Connectivity(
            paths = setOf(1L),
            defaultPath = 1L,
            backgroundDataRestricted = true,
        )
        assertEquals(
            R.string.err_timeout_background_data_restricted,
            DialDiagnosis.timeoutRes(TimeoutPhase.ConnectStalled, restricted),
        )
        // Even when a tunnel is up and carrying the app: nothing leaves the app at all.
        val restrictedOnVpn = vpnOverWifi.copy(backgroundDataRestricted = true)
        assertEquals(
            R.string.err_timeout_background_data_restricted,
            DialDiagnosis.timeoutRes(TimeoutPhase.ConnectStalled, restrictedOnVpn),
        )
    }

    @Test
    fun `no path reading adds no claim`() {
        // A bare "timed out reaching X" stays honest when the app could not tell which
        // network it was on; inventing one would be worse than saying nothing.
        assertEquals(null, DialDiagnosis.timeoutRes(TimeoutPhase.ConnectStalled, null))
        assertEquals(null, DialDiagnosis.timeoutRes(TimeoutPhase.ConnectStalled, Connectivity.offline))
    }

    // --- the banner verdict: what the probe's number MEANS ---------------------------

    @Test
    fun `a port that never speaks is Silence`() {
        assertEquals(DialDiagnosis.BannerVerdict.Silence, DialDiagnosis.bannerVerdict(-1))
    }

    @Test
    fun `a banner that arrives instantly means the stall is AFTER the banner`() {
        // The measurement this exists for: the host answers in milliseconds while the
        // app's 15 s handshake still went quiet. Calling that "a slow server" sends the
        // user to the wrong machine - the truth is the key exchange after the banner, on
        // a path that carries small packets and not the bigger ones.
        assertEquals(DialDiagnosis.BannerVerdict.PostBannerStall, DialDiagnosis.bannerVerdict(0))
        assertEquals(
            DialDiagnosis.BannerVerdict.PostBannerStall,
            DialDiagnosis.bannerVerdict(DialDiagnosis.FAST_BANNER_MS),
        )
    }

    @Test
    fun `only a banner that really made the client wait is a slow server`() {
        assertEquals(
            DialDiagnosis.BannerVerdict.LateBanner,
            DialDiagnosis.bannerVerdict(DialDiagnosis.FAST_BANNER_MS + 1),
        )
        assertEquals(DialDiagnosis.BannerVerdict.LateBanner, DialDiagnosis.bannerVerdict(22_000))
    }

    // --- which network the attempt left on ------------------------------------------

    @Test
    fun `a stall names the network the attempt left on`() {
        // A post-banner stall means the dial's own socket died mid-handshake while a
        // probe seconds later sails through. Whether the attempt went THROUGH the tunnel
        // or AROUND it is the difference between "we raced the tunnel's re-establishment"
        // and "the tunnel carries us and something still eats the big packets" - the two
        // need opposite fixes, so the message has to say which one happened.
        assertEquals(R.string.path_state_through_vpn, DialDiagnosis.pathStateRes(vpnOverWifi))
        assertEquals(
            R.string.path_state_plain_excluded,
            DialDiagnosis.pathStateRes(vpnUpButNotForThisApp),
        )
        assertEquals(R.string.path_state_plain, DialDiagnosis.pathStateRes(wifi))
        assertEquals(R.string.path_state_offline, DialDiagnosis.pathStateRes(Connectivity.offline))
    }

    @Test
    fun `an unknown path adds no network claim to the stall`() {
        // Saying "through the tunnel" when the capabilities were never readable would be
        // inventing evidence; the no-argument sentence is the honest fallback.
        assertEquals(null, DialDiagnosis.pathStateRes(null))
        assertEquals(
            null,
            DialDiagnosis.pathStateRes(wifi.copy(paths = emptySet(), defaultPath = null, capsKnown = false)),
        )
    }
}
