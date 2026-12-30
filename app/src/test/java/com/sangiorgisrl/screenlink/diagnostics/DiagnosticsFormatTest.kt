package com.sangiorgisrl.screenlink.diagnostics

import com.sangiorgisrl.screenlink.net.Connectivity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The support report has two jobs: carry the facts that explain a failure, and
 * say plainly what it does NOT carry. Both are pinned here, because a report
 * that quietly grows a secret would be a privacy regression nobody notices.
 */
class DiagnosticsFormatTest {

    private fun facts(lastCrash: String? = null) = DiagnosticsFacts(
        appName = "ScreenLink",
        versionName = "1.4.0",
        versionCode = 15,
        androidRelease = "15",
        sdkInt = 35,
        manufacturer = "Google",
        model = "Pixel 8",
        locale = "en-US",
        themeMode = "DARK",
        vpnSafeMode = "AUTO",
        postQuantumOnWifi = true,
        network = "Wi-Fi",
        lastCrash = lastCrash,
    )

    @Test
    fun `the report carries version device network and preferences`() {
        val report = Diagnostics.format(facts())
        assertTrue(report.contains("1.4.0 (15)"))
        assertTrue(report.contains("Android: 15 (SDK 35)"))
        assertTrue(report.contains("Google Pixel 8"))
        assertTrue(report.contains("Locale: en-US"))
        assertTrue(report.contains("Theme: DARK"))
        assertTrue(report.contains("Network-aware SSH: AUTO, post-quantum on Wi-Fi: on"))
        assertTrue(report.contains("Network: Wi-Fi"))
    }

    @Test
    fun `no crash is stated rather than left ambiguous`() {
        val report = Diagnostics.format(facts())
        assertTrue(report.contains("Last crash: none recorded"))
    }

    @Test
    fun `a recorded crash is included under its own heading`() {
        val report = Diagnostics.format(facts(lastCrash = "java.lang.IllegalStateException: boom"))
        assertTrue(report.contains("Last crash:"))
        assertTrue(report.contains("java.lang.IllegalStateException: boom"))
        assertFalse(report.contains("none recorded"))
    }

    @Test
    fun `the report says what it deliberately leaves out`() {
        val report = Diagnostics.format(facts())
        assertTrue(report.contains("No passwords, SSH keys or transcript text"))
    }

    @Test
    fun `the network is described from the one reader, including a VPN over mobile`() {
        assertEquals(
            "none",
            Diagnostics.describeNetwork(Connectivity(paths = emptySet(), defaultPath = null)),
        )
        assertEquals(
            "Wi-Fi",
            Diagnostics.describeNetwork(
                Connectivity(paths = setOf(1), defaultPath = 1, hasWifi = true),
            ),
        )
        assertEquals(
            "VPN over mobile",
            Diagnostics.describeNetwork(
                Connectivity(
                    paths = setOf(1, 2),
                    defaultPath = 2,
                    viaVpn = true,
                    hasVpnPath = true,
                    hasCellular = true,
                ),
            ),
        )
        assertEquals(
            "mobile (background data restricted)",
            Diagnostics.describeNetwork(
                Connectivity(
                    paths = setOf(1),
                    defaultPath = 1,
                    hasCellular = true,
                    backgroundDataRestricted = true,
                ),
            ),
        )
    }
}
