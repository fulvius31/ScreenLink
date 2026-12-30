package com.sangiorgisrl.screenlink.session

import com.sangiorgisrl.screenlink.net.Connectivity
import com.sangiorgisrl.screenlink.net.NetworkPath
import com.sangiorgisrl.screenlink.ssh.TransportEnd

/**
 * What the terminal does with a tab whose transport stopped.
 *
 * The product promise is that a Screen session outlives the tunnel - that is the
 * whole reason it runs inside GNU Screen on the server - so a tunnel that dies
 * underneath a tab the user is still in should be replaced, not reported. The
 * limits are what keeps that honest:
 *
 *  - **not when the user ended it** - closing the tab, or the remote command
 *    finishing (`exit`, a logout, a detached Screen window), is an answer, not a
 *    failure. Re-dialling there is the app undoing what the user just did;
 *  - **not when the failure is a refusal** - a rejected key or password, or a host
 *    key our own policy refused: the same credentials and the same key come back,
 *    and repeated handshakes over a refused key is what an attack looks like;
 *  - **not with no network** - there is nothing to dial over. The tab waits, and is
 *    dialled the moment a path exists again, instead of burning attempts;
 *  - **a bounded number of times, with the first wait reserved for the network to
 *    settle** - see [NetworkPath.dialDelayMs]. A phone that switches from Wi-Fi to
 *    cellular with the server behind a VPN has to wait for the tunnel to be
 *    re-established over the new radio, and a server that is simply down is left
 *    alone after [NetworkPath.MAX_AUTO_DIALS] tries.
 */
sealed interface FollowDecision {

    /** Leave the tab where it is; no new dial. The reason is already on screen. */
    data object LeaveClosed : FollowDecision

    /** Stop and say so: the next handshake would meet the same refusal. */
    data object NeedsHuman : FollowDecision

    /** Dial again in [delayMs], as re-dial number [attempt] (1 for the first). */
    data class Dial(val attempt: Int, val delayMs: Long) : FollowDecision

    /** Hold the tab until the phone has a network again, then dial without waiting. */
    data object AwaitNetwork : FollowDecision

    /** The automatic attempts ran out: hand the tab back with an error and a Retry. */
    data object GaveUp : FollowDecision
}

object TerminalFollow {

    /**
     * @param end how the transport ended, as the transport reported it.
     * @param attempts dials this tab has already re-made on its own since it last
     *   worked; pass 0 for the first. A successful connection resets it.
     * @param network the path the phone has right now.
     */
    fun decide(end: TransportEnd, attempts: Int, network: Connectivity): FollowDecision {
        if (end == TransportEnd.ClosedByApp || end == TransportEnd.RemoteClosed) {
            return FollowDecision.LeaveClosed
        }
        if (end == TransportEnd.Refused) return FollowDecision.NeedsHuman
        if (!network.online) return FollowDecision.AwaitNetwork
        val attempt = attempts + 1
        return if (NetworkPath.mayDial(attempt)) {
            FollowDecision.Dial(attempt = attempt, delayMs = NetworkPath.dialDelayMs(attempt))
        } else {
            FollowDecision.GaveUp
        }
    }
}
