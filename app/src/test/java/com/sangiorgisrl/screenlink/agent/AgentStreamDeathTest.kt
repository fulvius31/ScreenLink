package com.sangiorgisrl.screenlink.agent

import com.sangiorgisrl.screenlink.R
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * What a dead harness stream means, and the wiring that acts on it.
 *
 * The failure this pins: the phone moves Wi-Fi to 5G, the terminal tab reconnects, and
 * the AGENT row sits attached to a zombie. A stale handover socket keeps ACCEPTING
 * writes - even the keepalive probe answers - so the SSH session never dies, but nothing
 * is ever read back; the harness's HTTP stream is the only part of the stack that reads,
 * and when it ends the runner used to treat that as an ordinary end. Every prompt then
 * answers with the JDK's `Failed to connect to /127.0.0.1:34567` - a loopback port the
 * user never chose, for a tunnel death the user cannot see.
 */
class AgentStreamDeathTest {

    // --- the loopback signature ------------------------------------------------------

    @Test
    fun `the jdk loopback refusal is recognised, and only it`() {
        assertTrue(
            AgentStreamDeath.isLocalForwardDeath("Failed to connect to /127.0.0.1:33805"),
        )
        // Other transport texts keep their own wording: they say something different.
        assertFalse(AgentStreamDeath.isLocalForwardDeath("Connection reset"))
        assertFalse(AgentStreamDeath.isLocalForwardDeath("Read timed out"))
        assertFalse(
            AgentStreamDeath.isLocalForwardDeath("Failed to connect to host.example.com:22"),
            "a failure to the HOST is not the local forward dying",
        )
        assertFalse(AgentStreamDeath.isLocalForwardDeath(null))
        assertEquals(
            R.string.agent_stream_dead,
            AgentStreamDeath.mapMessageRes("Failed to connect to /127.0.0.1:33805"),
        )
        assertEquals(null, AgentStreamDeath.mapMessageRes("Connection reset"))
    }

    // --- the re-attach decision -------------------------------------------------------

    @Test
    fun `a stream that dies while SSH claims to live is a zombie`() {
        // The whole point: writes answer, reads do not, and the stream is the reader.
        assertTrue(
            AgentStreamDeath.decideReattach(
                streamBroke = true,
                sshStillConnected = true,
                userStopped = false,
            ),
        )
    }

    @Test
    fun `the break signal drives the re-attach - it never cancels itself`() {
        // The regression this pins: the adapter's transportBroke flag was once fed to the
        // decision as "this end was already explained", so the very signal proving a dead
        // tunnel SUPPRESSED the re-attach that fixes it. The row stayed attached to a
        // transport that answered every prompt with a loopback error.
        assertTrue(
            AgentStreamDeath.decideReattach(streamBroke = true, sshStillConnected = false, userStopped = false),
            "a broke stream is a dead tunnel even when SSH has since noticed too",
        )
        assertTrue(
            AgentStreamDeath.decideReattach(streamBroke = false, sshStillConnected = false, userStopped = false),
            "a clean stream end over a DEAD SSH is still a path death",
        )
    }

    @Test
    fun `only a user stop, or the harness standing down over a live SSH, ends the runner`() {
        // Stopping a session must not be undone by an automatic re-dial.
        assertFalse(
            AgentStreamDeath.decideReattach(streamBroke = true, sshStillConnected = true, userStopped = true),
        )
        assertFalse(
            AgentStreamDeath.decideReattach(streamBroke = false, sshStillConnected = false, userStopped = true),
        )
        // A clean end over a still-connected SSH is the harness itself exiting;
        // restarting it would undo what just happened.
        assertFalse(
            AgentStreamDeath.decideReattach(streamBroke = false, sshStillConnected = true, userStopped = false),
        )
    }

    // --- the wiring, so the policy above is actually consulted -------------------------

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
        File(File(findRepoRoot(), "app/src/main/java"), parts.joinToString(File.separator)).readText()

    @Test
    fun `the service marks zombie stream deaths for re-attach and the adapter reports breaks`() {
        val service = source("com", "sangiorgisrl", "screenlink", "session", "AgentSessionService.kt")
        assertTrue(
            service.contains("AgentStreamDeath.decideReattach("),
            "the runner must ask the policy when its harness stream ends",
        )
        assertTrue(
            service.contains("endedByNetworkPath = true"),
            "a zombie stream death feeds the SAME hold the keepalive probe uses",
        )
        val adapter = source("com", "sangiorgisrl", "screenlink", "agent", "OpenCodeAdapter.kt")
        assertTrue(
            adapter.contains("transportBroke = true"),
            "an unasked stream death must be visible to the service",
        )
        assertTrue(
            adapter.contains("AgentStreamDeath.isLocalForwardDeath(detail)"),
            "the loopback text must be replaced, not shown to the user verbatim",
        )
        // The SAME text reaches the transcript from the PROMPT path (the client POSTs to
        // its own forward), so the translation belongs in the HTTP client too - a fix in
        // the stream callback alone leaves "Failed to connect to /127.0.0.1:..." on screen.
        val http = source("com", "sangiorgisrl", "screenlink", "agent", "OpenCodeHttpClient.kt")
        assertTrue(
            http.contains("AgentStreamDeath.isLocalForwardDeath(e.message)"),
            "open() must translate the loopback refusal at the source",
        )
        assertTrue(
            http.contains("mapTunnelFailure(e)"),
            "requestText() must translate where the lazy connect actually happens",
        )
        assertTrue(
            http.contains("noteTransportLost()"),
            "a dead forward must end the transport, not just rewrite the message",
        )
        // A reset during the bounded startup window is ambiguous: the local
        // listener can accept while the remote server is still binding. Remember
        // it, but only call it a tunnel death after the window.
        assertTrue(
            http.contains("probeSawDeadTransport"),
            "startup-race resets must not abort a server that is still binding",
        )
        assertTrue(
            adapter.contains("probeSawDeadTransport && reading == OpenCodeVersionReading.KeepPolling"),
            "connect() must judge a dead probe only after the startup window",
        )
    }

    @Test
    fun `the agent SSH socket clamps its TCP MSS for the VPN path`() {
        val ssh = source("com", "sangiorgisrl", "screenlink", "ssh", "SshClient.kt")
        assertTrue(
            ssh.contains("VpnSafeSocketFactory(timeoutMs)"),
            "the agent connection must use the MSS-clamping socket factory",
        )
        val factory = source("com", "sangiorgisrl", "screenlink", "ssh", "VpnSafeSocketFactory.kt")
        assertTrue(
            factory.contains("TCP_MAXSEG"),
            "the client must advertise an MSS the tunnel can carry",
        )
        assertTrue(
            factory.contains("TCP_WINDOW_CLAMP"),
            "the advertised window is the second guard when the kernel ignores MSS",
        )
    }

    @Test
    fun `a failed keepalive probe ends the run, not only the SSH session`() {
        val service = source("com", "sangiorgisrl", "screenlink", "session", "AgentSessionService.kt")
        assertTrue(
            service.contains("runJob?.cancel()"),
            "marking endedByNetworkPath is not enough: a runner stuck in collect must be ended",
        )
    }

    @Test
    fun `the agent forward advertises a VPN-safe packet size`() {
        val forward = source("com", "sangiorgisrl", "screenlink", "ssh", "LocalPortForward.kt")
        assertTrue(
            forward.contains("setLocalPacketSize(PACKET_SIZE)"),
            "JSch's setPortForwardingL advertises 16 KiB and lets the server send 1.4 KiB segments",
        )
        assertTrue(
            forward.contains("setLocalWindowSizeMax(WINDOW_SIZE)"),
            "a channel window larger than one packet lets TCP coalesce into the dropped size",
        )
        val server = source("com", "sangiorgisrl", "screenlink", "agent", "OpenCodeServerProcess.kt")
        assertTrue(
            server.contains("LocalPortForward(sshSession"),
            "the OpenCode forward must use the packet-size-bounded forward",
        )
        assertFalse(
            server.contains("sshSession.setPortForwardingL"),
            "setPortForwardingL must not come back: it is the 16 KiB packet path",
        )
        val ssh = source("com", "sangiorgisrl", "screenlink", "ssh", "SshClient.kt")
        assertTrue(
            ssh.contains("const val VPN_SAFE_PACKET_SIZE"),
            "the packet budget is a named transport property",
        )
        // The server's output is what the tunnel drops; every long-lived channel
        // must advertise the small max packet size before it connects.
        assertEquals(
            4,
            Regex("setLocalPacketSize\\(VPN_SAFE_PACKET_SIZE\\)").findAll(ssh).count(),
            "runExec (exec and execWithInput share it), openExecChannel, shell and SFTP all need the bound",
        )
        assertEquals(
            2,
            Regex("setLocalWindowSizeMax\\(VPN_SAFE_WINDOW_SIZE\\)").findAll(ssh).count(),
            "runExec (exec and execWithInput share it) and openExecChannel must not queue packets TCP can coalesce",
        )
    }
}
