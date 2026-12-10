package com.sangiorgisrl.screenlink.net

import java.net.InetAddress
import java.net.ServerSocket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The form's reachability test is deliberately unauthenticated: TCP plus the
 * SSH banner. These tests pin the three answers a user can act on - a real SSH
 * server, a port that accepts but says nothing, and a refused port - using a
 * loopback server, so the classification is not guessed from an error message.
 */
class ConnectionProbeTest {

    @Test
    fun `an SSH banner is reported as a reachable server`() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = server.localPort
        val thread = Thread {
            runCatching {
                server.accept().use { socket ->
                    socket.getOutputStream().write("SSH-2.0-OpenSSH_9.6\r\n".toByteArray())
                    socket.getOutputStream().flush()
                    Thread.sleep(100)
                }
            }
        }
        thread.start()
        try {
            val result = ConnectionProbe.probe("127.0.0.1", port, 2_000)
            assertTrue(result is ProbeResult.Reachable)
            assertEquals("SSH-2.0-OpenSSH_9.6", (result as ProbeResult.Reachable).banner)
        } finally {
            server.close()
            thread.join(2_000)
        }
    }

    @Test
    fun `a non-SSH banner is reported as not SSH, not as reachable`() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = server.localPort
        val thread = Thread {
            runCatching {
                server.accept().use { socket ->
                    socket.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n".toByteArray())
                    socket.getOutputStream().flush()
                    Thread.sleep(100)
                }
            }
        }
        thread.start()
        try {
            val result = ConnectionProbe.probe("127.0.0.1", port, 2_000)
            assertTrue(result is ProbeResult.NotSsh)
            assertEquals("HTTP/1.1 400 Bad Request", (result as ProbeResult.NotSsh).banner)
        } finally {
            server.close()
            thread.join(2_000)
        }
    }

    @Test
    fun `a port that accepts but sends nothing is not called reachable`() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = server.localPort
        val thread = Thread {
            runCatching {
                server.accept().use { Thread.sleep(1_000) }
            }
        }
        thread.start()
        try {
            val result = ConnectionProbe.probe("127.0.0.1", port, 200)
            assertEquals(ProbeResult.NoBanner, result)
        } finally {
            server.close()
            thread.join(2_000)
        }
    }

    @Test
    fun `a closed port is reported as refused`() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port = server.localPort
        server.close()
        val result = ConnectionProbe.probe("127.0.0.1", port, 1_000)
        assertEquals(ProbeResult.Refused, result)
    }
}
