package com.sangiorgisrl.screenlink.settings

import com.sangiorgisrl.screenlink.net.Connectivity
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The network-aware SSH policy.
 *
 * The failure this prevents: a mobile VPN path silently drops the server's 1.4 KiB
 * segments, so the agent must clamp its MSS there; Wi-Fi has the headroom and must
 * not pay the clamp cost. The user can override both halves from Settings.
 */
class VpnSafePolicyTest {

    private fun path(hasWifi: Boolean, hasCellular: Boolean) = Connectivity(
        paths = setOf(1L),
        defaultPath = 1L,
        hasWifi = hasWifi,
        hasCellular = hasCellular,
    )

    @Test
    fun `automatic clamps only outside Wi-Fi`() {
        assertFalse(VpnSafePolicy.shouldClamp(VpnSafeMode.AUTO, path(hasWifi = true, hasCellular = false)))
        assertTrue(VpnSafePolicy.shouldClamp(VpnSafeMode.AUTO, path(hasWifi = false, hasCellular = true)))
        // Both present is treated as Wi-Fi: the default physical path is the Wi-Fi.
        assertFalse(VpnSafePolicy.shouldClamp(VpnSafeMode.AUTO, path(hasWifi = true, hasCellular = true)))
    }

    @Test
    fun `always and never are explicit overrides`() {
        assertTrue(VpnSafePolicy.shouldClamp(VpnSafeMode.ALWAYS, path(hasWifi = true, hasCellular = false)))
        assertTrue(VpnSafePolicy.shouldClamp(VpnSafeMode.ALWAYS, path(hasWifi = false, hasCellular = true)))
        assertFalse(VpnSafePolicy.shouldClamp(VpnSafeMode.NEVER, path(hasWifi = true, hasCellular = false)))
        assertFalse(VpnSafePolicy.shouldClamp(VpnSafeMode.NEVER, path(hasWifi = false, hasCellular = true)))
    }

    @Test
    fun `post-quantum is offered only on Wi-Fi and only when enabled`() {
        val wifi = path(hasWifi = true, hasCellular = false)
        val cellular = path(hasWifi = false, hasCellular = true)
        assertTrue(VpnSafePolicy.postQuantum(enabled = true, wifi))
        assertFalse(VpnSafePolicy.postQuantum(enabled = true, cellular))
        assertFalse(VpnSafePolicy.postQuantum(enabled = false, wifi))
        assertFalse(VpnSafePolicy.postQuantum(enabled = false, cellular))
    }

    @Test
    fun `always still allows post-quantum on Wi-Fi`() {
        // The MSS clamp would split the larger KEX into safe segments, so the
        // explicit "always clamp" choice does not have to give up PQ on Wi-Fi.
        assertTrue(
            VpnSafePolicy.postQuantum(
                enabled = true,
                path(hasWifi = true, hasCellular = false),
            ),
        )
    }
}
