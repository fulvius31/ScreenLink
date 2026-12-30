package com.sangiorgisrl.screenlink.ssh

import java.net.InetAddress
import java.net.ServerSocket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * How long a server is allowed to take before it speaks, and how the app finds out.
 *
 * The failure that motivated both: a dial reaches the port (the TCP handshake completes) and
 * then the SSH handshake times out, while another SSH app on the same phone connects. That is
 * what a client with a 15 s handshake window does to a server that needs 20 s to produce its
 * banner - sshd doing a reverse DNS lookup for a source address it has never seen, over a VPN
 * that just came up from mobile data, is the usual shape of it. The other app waits longer and
 * never mentions the delay.
 */
class HandshakeWindowTest {

    // --- the growing window ----------------------------------------------------------

    @Test
    fun `the first dial keeps the snappy window`() {
        // A wrong address must not feel like a hang when the user is watching.
        assertEquals(HandshakeWindow.BASE_MS, HandshakeWindow.forAttempt(0))
        assertEquals(HandshakeWindow.BASE_MS, HandshakeWindow.forAttempt(1))
    }

    @Test
    fun `automatic re-dials wait longer, up to a ceiling`() {
        // A DNS lookup that is about to fail costs 20-30 s of silence, and a client that
        // gives up at 15 s reports a dead link for a server that is merely slow.
        assertTrue(HandshakeWindow.forAttempt(2) > HandshakeWindow.forAttempt(1))
        assertTrue(HandshakeWindow.forAttempt(3) > HandshakeWindow.forAttempt(2))
        assertEquals(HandshakeWindow.MAX_MS, HandshakeWindow.forAttempt(20))
        assertTrue(
            (1..20).map { HandshakeWindow.forAttempt(it) }.all {
                it in HandshakeWindow.BASE_MS..HandshakeWindow.MAX_MS
            },
        )
    }

    @Test
    fun `a measured banner sizes the next window past the delay it saw`() {
        // The app asked, heard the banner after 22 s, and must not then dial again with a
        // 30 s window that fails two seconds short of the server's habit.
        val learned = HandshakeWindow.learnedFrom(22_000)
        assertTrue(learned > 22_000, "$learned must exceed the measured 22000")
        assertTrue(learned <= HandshakeWindow.MAX_MS)
        // A host that never speaks cannot push the window past the ceiling.
        assertEquals(HandshakeWindow.MAX_MS, HandshakeWindow.learnedFrom(600_000))
    }

    // --- the question that separates the two stalls ----------------------------------

    @Test
    fun `a slow banner is measured rather than guessed`() {
        ServerSocket(0).use { server ->
            val thread = Thread {
                server.accept().use { socket ->
                    Thread.sleep(300)
                    socket.getOutputStream().write("SSH-2.0-OpenSSH_9.6\r\n".toByteArray())
                }
            }
            thread.isDaemon = true
            thread.start()
            val answer = BannerProbe(waitMs = 5_000).probe(server.inetAddress.hostAddress, server.localPort)
            assertNotNull(answer.bannerLatencyMs, "the host spoke, so the wait is known")
            assertTrue((answer.bannerLatencyMs ?: 0) >= 250, "the delay is measured, not rounded away")
            assertTrue(answer.sawSshBanner)
        }
    }

    @Test
    fun `a port that accepts and stays silent answers nothing`() {
        ServerSocket(0).use { server ->
            val thread = Thread {
                // Accepted and never written to: the shape of a middlebox that lets the
                // handshake through and eats the session.
                server.accept().use { }
            }
            thread.isDaemon = true
            thread.start()
            val answer = BannerProbe(waitMs = 400, connectMs = 1_000)
                .probe(server.inetAddress.hostAddress, server.localPort)
            assertNull(answer.bannerLatencyMs, "no banner arrived")
            assertTrue(!answer.sawSshBanner)
        }
    }

    @Test
    fun `something that is not an SSH banner is not counted as one`() {
        ServerSocket(0).use { server ->
            val thread = Thread {
                server.accept().use { socket ->
                    socket.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n".toByteArray())
                }
            }
            thread.isDaemon = true
            thread.start()
            val answer = BannerProbe(waitMs = 2_000).probe(server.inetAddress.hostAddress, server.localPort)
            assertNotNull(answer.bannerLatencyMs)
            assertTrue(!answer.sawSshBanner, "something else is listening on that port")
        }
    }

    @Test
    fun `a port that is not there is answered the same way as silence`() {
        // Nothing to learn from it, and no exception escaping into the failure wording.
        val closed = ServerSocket(0).localPort
        val answer = BannerProbe(waitMs = 500, connectMs = 500)
            .probe(InetAddress.getLoopbackAddress().hostAddress, closed)
        assertNull(answer.bannerLatencyMs)
    }

    @Test
    fun `the probe reads one line and stops`() {
        // RFC 4253 4.2 caps the identification line at 255 characters; reading more would
        // sit on a socket that has already said everything it will say.
        ServerSocket(0).use { server ->
            val thread = Thread {
                server.accept().use { socket ->
                    val out = socket.getOutputStream()
                    out.write(("SSH-2.0-" + "x".repeat(400) + "\r\n").toByteArray())
                    out.flush()
                }
            }
            thread.isDaemon = true
            thread.start()
            val answer = BannerProbe(waitMs = 2_000).probe(server.inetAddress.hostAddress, server.localPort)
            assertTrue(answer.sawSshBanner)
            assertNotNull(answer.bannerLatencyMs)
        }
    }
}
