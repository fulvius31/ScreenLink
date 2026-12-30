package com.sangiorgisrl.screenlink.settings

import com.sangiorgisrl.screenlink.net.Connectivity

/**
 * The pure decision behind the network-aware SSH policy.
 *
 * Keeping it here means the services do not have to know the rules, and the JVM
 * tests can exercise every combination without Android.
 */
object VpnSafePolicy {

    /**
     * Whether the agent's SSH socket should use the MSS clamp and small channel
     * packets.
     *
     * AUTO is the point of the feature: Wi-Fi paths have the headroom, mobile paths
     * do not. ALWAYS is the manual override for a tunnel that rides cellular while
     * Wi-Fi is present (the one case the Wi-Fi/cellular heuristic cannot see).
     */
    fun shouldClamp(mode: VpnSafeMode, path: Connectivity): Boolean = when (mode) {
        VpnSafeMode.AUTO -> !path.hasWifi
        VpnSafeMode.ALWAYS -> true
        VpnSafeMode.NEVER -> false
    }

    /**
     * Whether the SSH session should offer the post-quantum KEX.
     *
     * Only on a Wi-Fi path: the ML-KEM handshake adds ~1 KB, which a mobile VPN path
     * drops. The user can turn it off entirely; the mode does not disable it on
     * Wi-Fi (ALWAYS still clamps the data path, which would split the larger KEX into
     * safe segments anyway).
     */
    fun postQuantum(enabled: Boolean, path: Connectivity): Boolean =
        enabled && path.hasWifi
}
