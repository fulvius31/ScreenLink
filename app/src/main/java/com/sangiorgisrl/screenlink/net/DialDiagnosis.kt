package com.sangiorgisrl.screenlink.net

import androidx.annotation.StringRes
import com.sangiorgisrl.screenlink.R

/** Which half of a dial a timeout ate. */
enum class TimeoutPhase {
    /** The TCP connection itself was never answered. */
    ConnectStalled,

    /** The host took the connection, then stopped talking during the SSH handshake. */
    HandshakeStalled,
}

/**
 * What a timed-out dial says, given what the phone's network path was at that moment.
 *
 * "Timed out reaching 10.8.1.10:22" is what the user sees; it is also the message that
 * sends them off checking the wrong thing, because a timeout has several causes that need
 * different fixes and the app can tell most of them apart:
 *
 *  - the tunnel is **not up**, so the SYN left over the plain network and died somewhere
 *    on the way to a private address;
 *  - the tunnel is up but **not carrying this app** (a per-app VPN list, split
 *    tunnelling), which reads to the user as "my other apps reach it, ping works";
 *  - the tunnel **is** carrying this app and the host still did not answer on that port
 *    (the tunnel's allowed addresses, a firewall, a host that is down);
 *  - the phone **restricts this app's background mobile data**, which drops its packets
 *    before routing is even consulted - the one case that explains "Wi-Fi works, another SSH
 *    client works, ping works, this app times out";
 *  - the host **answered** and then went quiet mid-handshake, which is the shape a tunnel
 *    MTU larger than the mobile link takes - ICMP with a small payload works, SSH does
 *    not, and this is the one case the app can name from the exception alone.
 *
 * Pure, and tested without an Android framework: the reading comes in as [Connectivity].
 */
object DialDiagnosis {

    /**
     * [JSch] wraps the socket's own failure in its own sentence, so the marker that
     * matters is inside the message: a failed connect says "connect timed out", a socket
     * that stopped answering says "read timed out".
     */
    fun phaseOf(error: Throwable): TimeoutPhase {
        var cause: Throwable? = error
        var depth = 0
        while (cause != null && depth < MAX_CAUSE_DEPTH) {
            val message = cause.message?.lowercase()
            if (message != null) {
                if (CONNECT_MARKERS.any(message::contains)) return TimeoutPhase.ConnectStalled
                if (HANDSHAKE_MARKERS.any(message::contains)) return TimeoutPhase.HandshakeStalled
            }
            cause = cause.cause
            depth++
        }
        // No marker: an unanswered dial is the common case, and the wording for it names
        // the address rather than a handshake, which is the safer guess.
        return TimeoutPhase.ConnectStalled
    }

    /**
     * The sentence for a timeout, or null when [path] says nothing worth adding - in
     * which case the plain "timed out reaching X" wording stays.
     */
    @StringRes
    fun timeoutRes(phase: TimeoutPhase, path: Connectivity?): Int? {
        if (phase == TimeoutPhase.HandshakeStalled) return R.string.err_timeout_handshake_stalled
        if (path == null || !path.online || !path.capsKnown) return null
        // A phone that will not let this app put a packet on mobile data in the background
        // makes every other detail irrelevant: the SYN is dropped before the VPN is even
        // consulted, and it explains the combination that looks impossible - Wi-Fi works,
        // another SSH client works, ping works, this app times out.
        if (path.backgroundDataRestricted) return R.string.err_timeout_background_data_restricted
        return when {
            path.viaVpn -> R.string.err_timeout_through_vpn
            path.hasVpnPath -> R.string.err_timeout_vpn_not_for_this_app
            else -> R.string.err_timeout_no_vpn
        }
    }

    /**
     * What a banner probe's answer means.
     *
     * [BannerProbe] measures the time from dialing to the host's first byte. A large
     * figure says the server is slow to START a session, and the next dial has to wait
     * it out. A small figure is the OPPOSITE verdict: the host answers in milliseconds,
     * so the stall this app hit is not server slowness - it is somewhere in the key
     * exchange or authentication that follows, on a path that carries the small packets
     * and apparently not the bigger ones. Reporting the first when the measurement says
     * the second sends the user off blaming the wrong machine.
     */
    enum class BannerVerdict {
        /** The port took the connection and never spoke. A path that eats sessions. */
        Silence,

        /** The host answered quickly: the stall is AFTER the banner, mid-handshake. */
        PostBannerStall,

        /** The host eventually spoke, slowly: a server slow to start a session. */
        LateBanner,
    }

    /**
     * A banner at or under this is indistinguishable from an instant one (the message
     * floors it to "1 s" anyway); over it, the server really made a client wait.
     */
    const val FAST_BANNER_MS = 5_000L

    /**
     * A fragment naming the network THIS attempt left on, or null when the phone could
     * not tell. A post-banner stall means the dial's own socket died mid-handshake while
     * a probe a second later sails through - so WHETHER that dial went out through the
     * tunnel or around it is the fact that separates "the tunnel raced us" from "the
     * tunnel carries us and something still eats the big packets". Withholding it leaves
     * the user guessing which of the two sentences they are reading.
     */
    @StringRes
    fun pathStateRes(path: Connectivity?): Int? {
        if (path == null || !path.capsKnown) return null
        if (!path.online) return R.string.path_state_offline
        return when {
            path.viaVpn -> R.string.path_state_through_vpn
            path.hasVpnPath -> R.string.path_state_plain_excluded
            else -> R.string.path_state_plain
        }
    }

    fun bannerVerdict(latencyMs: Long): BannerVerdict = when {
        latencyMs < 0 -> BannerVerdict.Silence
        latencyMs <= FAST_BANNER_MS -> BannerVerdict.PostBannerStall
        else -> BannerVerdict.LateBanner
    }

    private const val MAX_CAUSE_DEPTH = 32

    private val CONNECT_MARKERS = listOf("connect timed out", "connection timed out")

    private val HANDSHAKE_MARKERS = listOf("read timed out", "socket timeout")
}
