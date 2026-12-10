package com.sangiorgisrl.screenlink.session

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The network-following fix, pinned where it can actually rot.
 *
 * A tunnel that cannot follow the phone onto a new network is a bug the user feels as
 * "it stopped working when I changed Wi-Fi / switched to 5G", and the fix is a chain of
 * call sites: someone has to READ the network path, NOTICE the move, ASK the tunnel
 * whether it survived, and decide through one shared rule whether to re-dial. Reuniting
 * that chain after someone moves one link is worth a source scan, which is what these
 * are.
 */
class TerminalNetworkFollowGuardTest {

    private val root: File by lazy { findRepoRoot() }
    private val mainDir = File(root, "app/src/main/java")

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

    private fun source(vararg parts: String) =
        File(mainDir, parts.joinToString(File.separator)).readText()

    private val terminalService by lazy {
        source("com", "sangiorgisrl", "screenlink", "session", "TerminalSessionService.kt")
    }

    private val javaSources by lazy {
        mainDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    private fun relative(file: File) =
        file.relativeTo(File(root, "app/src/main")).path.replace(File.separatorChar, '/')

    @Test
    fun `the network path is read in exactly one place`() {
        // Two readers of ConnectivityManager means two different answers to "which
        // network is this socket on", and a reconnect decided on a stale answer is the
        // bug this feature exists to fix.
        val readers = javaSources
            .filter { it.readText().contains("ConnectivityManager") }
            .map { relative(it) }
        assertEquals(
            listOf("java/com/sangiorgisrl/screenlink/net/ConnectivityMonitor.kt"),
            readers,
            "only ConnectivityMonitor may ask Android about the network",
        )
    }

    @Test
    fun `the terminal service watches the path and probes the tunnels when it moves`() {
        assertTrue(
            terminalService.contains(".current.collect"),
            "the terminal service stopped observing the network path: dropped tunnels " +
                "will only be noticed by the keepalive budget",
        )
        assertTrue(
            terminalService.contains("NetworkPath.moved("),
            "the terminal service no longer asks whether the network path moved",
        )
        assertTrue(
            terminalService.contains("probeNetworkPath()"),
            "a moved path must PROBE the tunnels: a handover that left them working " +
                "must not tear them down",
        )
    }

    @Test
    fun `every terminal transport end goes through one reconnect rule`() {
        // Deciding in two places is how a tab ends up reported closed by one path and
        // re-dialled by another.
        val deciders = javaSources
            .filter { it.readText().contains("TerminalFollow.decide(") }
            .map { relative(it) }
        assertEquals(
            listOf("java/com/sangiorgisrl/screenlink/session/TerminalSessionService.kt"),
            deciders,
            "the re-dial decision belongs to the terminal service alone",
        )
        assertTrue(terminalService.contains("fun finishTransport("))
    }

    @Test
    fun `the command-finished-versus-wire-died rule is not reimplemented`() {
        // Reading `exitStatus` by hand is how a reconnect would come to undo an `exit`.
        val classifiers = javaSources
            .filter { it.readText().contains("remoteCloseOrDied(") }
            // The rule's own home names it once, in its definition; this is about CALLS.
            .filterNot { relative(it) == "java/com/sangiorgisrl/screenlink/ssh/TransportEnd.kt" }
            .map { relative(it) }
        assertEquals(
            listOf("java/com/sangiorgisrl/screenlink/ssh/SshTermSession.kt"),
            classifiers,
            "TransportEnds.remoteCloseOrDied is the only reader of the channel exit status",
        )
        val term = source("com", "sangiorgisrl", "screenlink", "ssh", "SshTermSession.kt")
        assertTrue(term.contains("dropAsDeadLink()"), "the transport must be able to end as a dead link")
        assertTrue(
            terminalService.contains("finishTransport(TransportEnd.LinkDied"),
            "a tunnel that did not survive the handover must be ended as a DEAD link, " +
                "or its tab will be called closed instead of re-dialled",
        )
    }

    @Test
    fun `a tab the user closed is never dialled again`() {
        // The service must remember the launch per tab (so a handover can re-dial it)
        // and forget it when the tab is closed (so it does not come back).
        assertTrue(terminalService.contains("launches[launch.tabId] = launch"))
        assertTrue(terminalService.contains("fun forgetTab("), "a closed tab must be forgotten")
        assertTrue(
            terminalService.contains("forgetTab(tabId)"),
            "the disconnect path must forget the tab, not just its runner",
        )
    }

    @Test
    fun `the two waiting states a handover leaves are drawn and closable`() {
        // A state nobody draws is a tab that looks broken: the sealed SessionState makes
        // the terminal screen's `when` fail to compile when a state is missing, and this
        // pins that neither of the two new ones was quietly collapsed into "error".
        val screen = source("com", "sangiorgisrl", "screenlink", "ui", "screens", "TerminalScreen.kt")
        assertTrue(screen.contains("is SessionState.Reconnecting"))
        assertTrue(screen.contains("SessionState.AwaitingNetwork"))
        assertTrue(screen.contains("R.string.terminal_reconnecting_try"))
        assertTrue(screen.contains("R.string.terminal_awaiting_network_desc"))
        // Held tabs must still be closeable, or the service is left holding a tab nobody
        // can get rid of.
        val held = screen.substringAfter("SessionState.AwaitingNetwork -> StatusPanel")
            .substringBefore("is SessionState.Error")
        assertTrue(held.contains("closeTab"), "a held tab needs a way to give up")
        // Closing has to reach the service for these states too, or a planned re-dial
        // resurrects a tab the user deleted.
        val model = source("com", "sangiorgisrl", "screenlink", "ui", "viewmodel", "TerminalViewModel.kt")
        assertTrue(model.contains("needsServiceClose"), "closing must ask the store, not a state list")
    }

    @Test
    fun `the agent transports follow the same path`() {
        // The harness sessions are the other holders of a long-lived tunnel. Left out of
        // the fix, their rows would keep claiming a connection the phone can no longer
        // make, and the user would have to find the Reconnect button themselves.
        val agent = source("com", "sangiorgisrl", "screenlink", "session", "AgentSessionService.kt")
        assertTrue(agent.contains("probeNetworkPath()"), "the harness tunnels must be probed too")
        assertTrue(
            agent.contains("endedByNetworkPath"),
            "only a tunnel the network ended may be re-attached by itself: a session the " +
                "user stopped must stay stopped",
        )
        assertTrue(agent.contains("heldForNetwork"), "a session the network ended is held, not dropped")
        assertTrue(
            agent.contains("NetworkPath.MAX_AUTO_DIALS"),
            "re-attaching is bounded, or a host that is simply down is hammered forever",
        )
        // The probe is the one shared primitive, and only the two tunnel holders ask it.
        val probers = javaSources
            .filter { it.readText().contains("sendKeepAliveMsg()") }
            .map { relative(it) }
            .sorted()
        assertEquals(
            listOf(
                "java/com/sangiorgisrl/screenlink/session/AgentSessionService.kt",
                "java/com/sangiorgisrl/screenlink/session/TerminalSessionService.kt",
            ),
            probers,
            "both tunnel holders must ask the same question the same way",
        )
    }

    @Test
    fun `the one reader is started by the process and kept by both tunnel holders`() {
        // A monitor nobody starts leaves the fix reading an always-empty path; a monitor
        // started per feature is the same fix answering at different moments.
        val starters = javaSources
            .filter { it.readText().contains("connectivity.start()") }
            .map { relative(it) }
        assertEquals(
            listOf("java/com/sangiorgisrl/screenlink/ScreenLinkApp.kt"),
            starters,
            "the app process owns the reading; nothing else may start a reader",
        )
        for (holder in listOf(
            listOf("session", "TerminalSessionService.kt"),
            listOf("session", "AgentSessionService.kt"),
        )) {
            val path = "session/" + holder[1]
            assertTrue(
                source(*((listOf("com", "sangiorgisrl", "screenlink") + holder).toTypedArray()))
                    .contains("monitor.start()"),
                "$path must keep the reader alive while it holds tunnels",
            )
        }
    }

    @Test
    fun `a tab that gave up on one path is dialled again when the path changes`() {
        // The complaint this pins the fix for: the phone found a working route (the VPN
        // back up over 5G) but the tab had already spent its attempts on the old one and
        // sat reading "timed out" until the user tapped something.
        assertTrue(
            terminalService.contains("redialTabsOwedANewPath()"),
            "a new path must be treated as new evidence, not as another attempt",
        )
        assertTrue(terminalService.contains("networkFailedTabs"))
        assertTrue(
            terminalService.contains("endedByPath"),
            "only a transport that died of the PATH is owed another dial: a refused key or " +
                "a finished command must stay closed",
        )
    }

    @Test
    fun `a timeout says which path it died on`() {
        // "Timed out reaching 10.8.1.10:22" sends people checking the address when the
        // real answer is usually about the VPN: no tunnel, a tunnel that excludes this
        // app, or a tunnel whose MTU is too big for the link.
        assertTrue(
            terminalService.contains("val pathAtDial = app.connectivity.snapshot()") &&
                terminalService.contains("friendlySshError(error, endpoint, pathAtDial)"),
            "the terminal must say which network path the dial failed on, from a LIVE reading " +
                "taken at the dial: a data restriction changed in Settings fires no network event",
        )
        // A handshake that went quiet has two causes, and the SSH banner separates them: a
        // server slow to START a session (which just needs a longer window) versus a path
        // that eats the session. Guessing wrong here is a tab that never reconnects.
        assertTrue(
            terminalService.contains("bannerRecord.probe(tabId, address, port)"),
            "the app must ASK the port whether it ever speaks, FRESH per attempt",
        )
        assertTrue(
            terminalService.contains("DialDiagnosis.pathStateRes(pathAtDial)"),
            "a post-banner stall must say which network THIS attempt left on, from the " +
                "reading taken BEFORE the dial - tunnel or around it, opposite fixes",
        )
        assertTrue(
            terminalService.contains("DialDiagnosis.bannerVerdict(latency)"),
            "the probe's number must be read as a verdict: silence, post-banner stall, " +
                "or a genuinely slow server - not always the slow-server story",
        )
        assertTrue(
            terminalService.contains("awaitVpnCarriesThisApp()"),
            "an automatic re-dial must wait for a VPN this phone has to actually carry " +
                "this app, instead of burning attempts over the plain network mid-handover",
        )
        assertTrue(
            terminalService.contains("HandshakeWindow.forAttempt("),
            "re-dials must widen the handshake window instead of concluding the link is dead",
        )
        assertTrue(
            terminalService.contains("HandshakeWindow.learnedFrom(latency)"),
            "a banner measured SLOW must size the next dial, not be thrown away",
        )
        // Agent dials ask the SAME question: the user cannot tell a terminal failure from
        // an agent one, and an agent that re-attaches with the same 15 s window every
        // round is a harness that never comes back on a slow server.
        val agentService = source("com", "sangiorgisrl", "screenlink", "session", "AgentSessionService.kt")
        assertTrue(
            agentService.contains("bannerRecord.probe(sessionId, address, port)"),
            "an agent dial whose handshake went quiet must be probed too",
        )
        assertTrue(
            agentService.contains("awaitVpnCarriesThisApp()"),
            "agent re-attaches must wait for the tunnel like terminal re-dials do",
        )
        assertTrue(
            agentService.contains("app.sshConnector.connect(") &&
                agentService.contains("handshakeMs,") &&
                agentService.contains("smallMss = smallMss") &&
                agentService.contains("postQuantum = postQuantum") &&
                agentService.contains("VpnSafePolicy.shouldClamp(") &&
                agentService.contains("VpnSafePolicy.postQuantum("),
            "agent re-attach rounds must escalate the window and choose the transport from the path",
        )
        val overview = source("com", "sangiorgisrl", "screenlink", "ui", "viewmodel", "OverviewViewModel.kt")
        assertTrue(overview.contains("app.connectivity.snapshot()"))
        // Every wording exists in all three locales (TranslationParityTest enforces the
        // parity; this pins that the four diagnosis sentences are the ones it checks).
        val english = File(root, "app/src/main/res/values/strings.xml").readText()
        listOf(
            "err_timeout_no_vpn",
            "err_timeout_vpn_not_for_this_app",
            "err_timeout_through_vpn",
            "err_timeout_handshake_stalled",
            "err_timeout_background_data_restricted",
            "err_timeout_banner_late",
            "err_timeout_no_banner",
            "err_timeout_post_banner",
            "err_timeout_post_banner_on",
            "path_state_through_vpn",
            "path_state_plain",
            "path_state_plain_excluded",
            "path_state_offline",
        ).forEach { key ->
            assertTrue(english.contains("name=\"$key\""), "$key is missing from values/strings.xml")
        }
    }
}
