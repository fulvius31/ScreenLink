package com.sangiorgisrl.screenlink.net

/**
 * One reading of the network path this phone can put a socket on.
 *
 * The two numbers matter because Android decides routing **when the socket is
 * created**: a socket is marked with the network that was the default at that
 * moment, and that mark never moves. A tunnel dialled over Wi-Fi is not carried
 * onto mobile data when the Wi-Fi disappears, and a socket opened while a VPN is
 * still re-binding its routes keeps going out over the physical network instead of
 * the tunnel. The SSH session cannot be re-tagged, so the only way to keep talking
 * to a server that is reachable through the new path is to dial a **new** socket on
 * it. [NetworkPath.moved] is what says "the old socket can no longer reach what the
 * profile means now".
 *
 * Paths are [Long] network handles (`Network.getNetworkHandle`, stable for the life
 * of a network) rather than `Network` objects, so this stays a plain value the JVM
 * tests can build.
 */
data class Connectivity(
    /** Every network the phone currently offers (Wi-Fi, cellular, VPN, …). */
    val paths: Set<Long>,
    /** The network a **new** socket would be bound to; null when there is none. */
    val defaultPath: Long?,
    /** True when that default is a VPN: the shape the saved-server-only-on-VPN case takes. */
    val viaVpn: Boolean = false,
    /**
     * True when SOME network the phone offers is a VPN, whether or not this app's
     * traffic goes through it. A VPN that is up while [viaVpn] is false means the tunnel
     * is not carrying this app - a per-app VPN list or split tunnelling - which is a
     * different fault, with a different fix, from a tunnel that is simply not up.
     */
    val hasVpnPath: Boolean = false,
    /**
     * False when Android gave this reader no capability information at all, so both VPN
     * flags are simply unknown. A message that rules a VPN out has to know the difference
     * between "there is no tunnel" and "I could not tell".
     */
    val capsKnown: Boolean = true,
    /**
     * True when this phone restricts THIS APP's background mobile data (data saver with the
     * app not exempted, or an OEM "unrestricted data" switch left off).
     *
     * It matters because the rule is per-app and mobile-only: the same address works over
     * Wi-Fi, another SSH client on the same phone works, ping works, and yet a tunnel this
     * app dials while it is not on screen gets no answer at all - the packets are dropped,
     * not refused, so the dial times out. A foreground service reconnecting a dropped tab is
     * exactly that case.
     */
    val backgroundDataRestricted: Boolean = false,
    /**
     * True when a Wi-Fi network is present. Under a VPN the default network is the
     * tunnel, so this is read from the physical networks the phone offers, not from
     * [defaultPath]. It decides the network-aware SSH policy: Wi-Fi paths have the
     * headroom for post-quantum KEX and normal-sized packets; mobile paths do not.
     */
    val hasWifi: Boolean = false,
    /** True when a cellular network is present. See [hasWifi]. */
    val hasCellular: Boolean = false,
) {
    val online: Boolean get() = defaultPath != null

    companion object {
        /** Nothing is connected - the reading every holder starts from. */
        val offline = Connectivity(paths = emptySet(), defaultPath = null)
    }
}

/**
 * The rules for following a network path that moved under a live connection.
 *
 * Pure on purpose: the whole question - "is this the path I was dialled over, and
 * when may I dial again?" - is decided here, where it can be tested, and not
 * inside a service that needs an Android framework to run.
 */
object NetworkPath {

    /**
     * How long to hold before the first re-dial after the path moved.
     *
     * A VPN does not come back the instant the radio does: the tunnel has to be
     * re-established over the new network and its routes installed, and a socket
     * dialled before that lands on the physical network, where the server's address
     * does not answer. That first wait is the difference between "it reconnected"
     * and "it reconnected once the VPN was up"; the later ones are plain backoff.
     */
    const val SETTLE_MS = 2_000L

    /** Backoff cap between re-dials, so a server that is simply down is not hammered. */
    const val MAX_BACKOFF_MS = 20_000L

    /** Re-dials this app will make on its own before it hands the tab back to the user. */
    const val MAX_AUTO_DIALS = 6

    /**
     * True when a socket dialled on [before] cannot be assumed to reach the server on
     * [after].
     *
     * Either the default network changed - the new socket would be routed
     * differently - or the set of available networks changed, which is what a
     * handover under a VPN looks like: the VPN network itself may stay, but the
     * Wi-Fi (or cellular) network underneath it is gone, and with it the tunnel that
     * carried this connection.
     */
    fun moved(before: Connectivity, after: Connectivity): Boolean =
        before.defaultPath != after.defaultPath ||
            before.paths != after.paths ||
            // A VPN coming or going changes where a new socket lands even if every
            // network handle somehow stayed put, and it is exactly the event a user
            // calls "I turned the VPN back on".
            before.viaVpn != after.viaVpn ||
            before.hasVpnPath != after.hasVpnPath

    /** True when the path is back after having been gone (dial now, do not wait out the backoff). */
    fun cameBack(before: Connectivity, after: Connectivity): Boolean =
        !before.online && after.online

    /**
     * What to wait before re-dial number [attempt] (1 for the first).
     *
     * The first wait is the settle window, because the failure it is waiting for is
     * the tunnel not being re-established yet, not a slow server. After that the
     * wait doubles up to [MAX_BACKOFF_MS]: a server that is down stays down, and a
     * phone walking between cells benefits from waiting for the route rather than
     * spending its attempts.
     */
    fun dialDelayMs(attempt: Int): Long {
        if (attempt <= 1) return SETTLE_MS
        val backoff = SETTLE_MS shl (attempt - 1).coerceAtMost(6)
        return backoff.coerceIn(SETTLE_MS, MAX_BACKOFF_MS)
    }

    /** Whether dial number [attempt] is still allowed on its own. */
    fun mayDial(attempt: Int): Boolean = attempt in 1..MAX_AUTO_DIALS
}
