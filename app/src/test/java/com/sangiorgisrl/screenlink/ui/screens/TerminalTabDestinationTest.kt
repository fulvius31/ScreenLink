package com.sangiorgisrl.screenlink.ui.screens

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The Terminal item is a destination of its own: it opens on the tabs that are already
 * running, and when there are none it offers a session to start instead of leaving.
 *
 * That last part is what a unit test with fakes cannot see. The old screen had one line -
 * `LaunchedEffect(tabs.isEmpty()) { onBack() }` - and with the bar in place that line sent
 * a tap on the Terminal item straight back to Home, while every behavioural test stayed
 * green because the screen still behaved correctly once a tab existed. The same is true of
 * the panel's closing rule, the probe's release, and where the recent sessions live: all
 * four are wiring facts, so they are pinned by reading the wiring.
 *
 * Written as source scans for the same reason [DetachGuardTest] and
 * [com.sangiorgisrl.screenlink.ssh.SshCallPathTest] are: the regression is "a screen
 * stopped being reachable", and nothing else in the build would notice.
 */
class TerminalTabDestinationTest {

    private val screens: File by lazy {
        File(findRepoRoot(), "app/src/main/java/com/sangiorgisrl/screenlink/ui/screens")
    }

    private fun source(name: String): String {
        val file = File(screens, name)
        assertTrue(file.isFile, "missing $name")
        return file.readText()
    }

    /**
     * The bar's Terminal item lands on an empty tab. If the tab answers by popping itself,
     * the item is a shortcut to Home wearing a second icon: no launcher, no server list,
     * and the user is bounced for touching the thing they wanted.
     */
    @Test
    fun `an empty terminal tab does not leave the screen`() {
        val screen = source("TerminalScreen.kt")
        assertFalse(
            screen.contains("LaunchedEffect(tabs.isEmpty())"),
            "popping the tab when it has no sessions is the bug this destination exists to fix",
        )
        // No Back exit either: the tab has no Up arrow on the bar, so a callback that
        // leaves would be the only way out of an empty screen.
        assertFalse(
            screen.contains("onBack: () -> Unit"),
            "the terminal screen must not take a leave-the-screen callback",
        )
        // What replaces it: the launcher, mounted where the tabs are.
        assertTrue(
            screen.contains("TerminalLaunchPanel("),
            "an empty tab has to offer a session to start",
        )
        // And it needs a server picker, which means it needs the connection list and the
        // way to add a server without leaving.
        assertTrue(screen.contains("onAddConnection: () -> Unit"))
        assertTrue(screen.contains("probeFactory:"))
    }

    /**
     * A tap that produced no tab must leave the panel where the user can fix it. Closing
     * it on failure shows an empty screen with no way back to the form, so a rejected
     * session name - or no server picked - becomes a dead end.
     */
    @Test
    fun `the launcher closes only on a session that really opened`() {
        val screen = source("TerminalScreen.kt")
        // One rule, written once, for every way a session can be started from the panel.
        assertTrue(
            screen.contains("if (tabId != null) panelRequested = false"),
            "the panel may only close on a tab identity the store actually produced",
        )
        for (launch in listOf(
            "launch(viewModel.startShell())",
            "launch(viewModel.attachSession(session.socket))",
            "launch(viewModel.createSession(name))",
            "launch(viewModel.openRecent(row))",
        )) {
            assertTrue(
                screen.contains(launch),
                "$launch must go through the one close-on-success funnel rather than deciding " +
                    "to close by itself",
            )
        }
        // The regression shape is a handler that closes the panel whatever the store said:
        // a refused launch (no server picked, a name screen would not take) would then show
        // a tab-less screen with nothing left to tap.
        val ownClose = Regex("""on(OpenShell|Attach|CreateSession|OpenRecent)[^\n]*panelRequested = false""")
            .findAll(screen)
            .map { it.value }
            .toList()
        assertEquals(0, ownClose.size, "no launch handler may close the panel on its own: $ownClose")
    }

    /**
     * The GNU Screen list is read over a tunnel of its own, and the terminal session the
     * panel starts opens another one. Servers count concurrent connections against
     * MaxSessions, so the probe's tunnel has to go when the panel goes - including when
     * the user leaves the tab with the launcher still open.
     */
    @Test
    fun `the launcher's probe tunnel is released with the panel`() {
        val screen = source("TerminalScreen.kt")
        val effect = block(screen, "DisposableEffect(probeVm)")
        assertNotNull(effect, "no DisposableEffect keyed on the probe view model")
        assertTrue(
            effect!!.contains("releaseSshSession()"),
            "the probe's SSH session must be released when the launcher goes away",
        )
        // And the probe is only started when there is something to list: the Screen half,
        // on a server the user actually picked, derived from the collected launcher so a
        // new pick starts a probe without waiting for an unrelated recomposition.
        assertTrue(
            screen.contains("TerminalLaunchRules.probeWanted(launcher.connectionId, launcher.half)"),
            "the probe must be driven by the rule that refuses a tunnel with no server picked",
        )
        // The picked server itself is collected state, not an impure VM read in composition.
        assertTrue(
            screen.contains("viewModel.pickedConnection.collectAsStateWithLifecycle()"),
            "the picker label and probe must follow the selected connection reactively",
        )
    }

    /**
     * The recent sessions belong to the terminal, not to Home. Two lists of the same rows
     * drift: Home's chips replayed a session and pushed the terminal, while the launcher
     * can explain what it will attach to and remove a row it cannot honour.
     */
    @Test
    fun `only the terminal tab knows about recent sessions`() {
        val home = source("HomeScreen.kt")
        assertFalse(
            home.contains("RecentSessions") || home.contains("RecentChip"),
            "Home must not keep its own recent-session control",
        )
        assertTrue(
            source("TerminalLaunchPanel.kt").contains("RecentSessionsCard("),
            "the launcher owns the recent sessions, including removing a row",
        )
        val main = mainSource("MainActivity.kt")
        assertFalse(
            main.contains("onOpenRecent"),
            "Home's recent-session navigation is the second path that would bypass the launcher",
        )
    }

    /**
     * Opening a server's terminal has to pre-select THAT server. The tab's view model
     * survives between visits, so an unkeyed one would still hold whichever server was
     * picked last, and the launcher would connect somewhere else than the screen that
     * asked - the failure class this repository already met with "new session on server A
     * opening on server B".
     */
    @Test
    fun `a terminal opened for one server keeps that server`() {
        val main = mainSource("MainActivity.kt")
        // The route's own text, not a brace-balanced block: the first '{' inside the route
        // declaration belongs to the navArgument builder, so a block scan would stop there
        // and miss the argument it is supposed to be checking.
        val start = main.indexOf("route = Routes.TERMINAL,")
        assertTrue(start > 0, "the terminal route no longer declares its arguments at all")
        val end = main.indexOf(") { backStackEntry ->", start)
        assertTrue(end > start, "the terminal route's argument list no longer ends in a back stack entry")
        val entry = main.substring(start, end)
        assertTrue(
            entry.contains("navArgument(\"connectionId\")") &&
                entry.contains("defaultValue = -1L"),
            "the server id must arrive as an optional argument on a path-less route, so the " +
                "bar's first-segment match keeps highlighting the tab",
        )
        assertTrue(
            main.contains("key = \"terminal-screen-\$"),
            "the view model must be keyed by the id: a cached one pre-selects the wrong server",
        )
        assertTrue(
            main.contains("probeFactory = ::overviewVmFactory"),
            "the launcher reads the server through the Overview's probe: one path, one set of " +
                "host-key rules",
        )
    }

    // ---- helpers -------------------------------------------------------------

    private fun mainSource(name: String): String {
        val file = File(
            findRepoRoot(),
            "app/src/main/java/com/sangiorgisrl/screenlink/$name",
        )
        assertTrue(file.isFile, "missing $name")
        return file.readText()
    }

    /** The brace-balanced body opened by the first occurrence of [marker]. */
    private fun block(source: String, marker: String): String? {
        val start = source.indexOf(marker)
        if (start < 0) return null
        val open = source.indexOf('{', start)
        if (open < 0) return null
        var depth = 0
        for (i in open..source.lastIndex) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open + 1, i)
                }
            }
        }
        return null
    }

    private fun findRepoRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (File(dir, "app/src/main").isDirectory &&
                (File(dir, "settings.gradle.kts").isFile || File(dir, "settings.gradle").isFile)
            ) {
                return dir
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("could not locate the repository root from ${File("").absolutePath}")
    }
}
