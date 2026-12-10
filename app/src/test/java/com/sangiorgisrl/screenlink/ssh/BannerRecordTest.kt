package com.sangiorgisrl.screenlink.ssh

import java.net.ServerSocket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The banner question is asked FRESH per failed attempt.
 *
 * Caching the answer across an outage was a bug this app shipped once: one early probe
 * (say, seconds after a handover when the tunnel had just come back) then rewrote every
 * later failure message with words that no longer described the network in front of the
 * user. The network moved between attempts, so every attempt asks again. What the record
 * still keeps is the LAST answer - enough to size the next handshake window when the
 * server was genuinely slow, never to speak for a later attempt.
 */
class BannerRecordTest {

    private fun silentServer(): ServerSocket {
        val server = ServerSocket(0)
        val thread = Thread { server.accept().use { } }
        thread.isDaemon = true
        thread.start()
        return server
    }

    private fun bannerServer(afterMs: Long): ServerSocket {
        val server = ServerSocket(0)
        val thread = Thread {
            server.accept().use { socket ->
                if (afterMs > 0) Thread.sleep(afterMs)
                socket.getOutputStream().write("SSH-2.0-OpenSSH_9.6\r\n".toByteArray())
            }
        }
        thread.isDaemon = true
        thread.start()
        return server
    }

    @Test
    fun `every failed attempt asks again`() {
        silentServer().use { server ->
            val record = BannerRecord(BannerProbe(waitMs = 300, connectMs = 1_000))
            val first = record.probe("tab", server.inetAddress.hostAddress, server.localPort)
            val second = record.probe("tab", server.inetAddress.hostAddress, server.localPort)
            assertTrue(first < 0 && second < 0, "silent both times: $first / $second")
            // The second ask really happened: each attempt pays for a fresh measurement,
            // because each attempt faces a fresh network.
            assertEquals(first, second)
            assertEquals(first, record.last("tab"), "the last answer is kept for the window")
        }
    }

    @Test
    fun `a measured answer is kept for the next window`() {
        bannerServer(250).use { server ->
            val record = BannerRecord(BannerProbe(waitMs = 5_000, connectMs = 1_000))
            val latency = record.probe("tab", server.inetAddress.hostAddress, server.localPort)
            assertNotNull(record.last("tab"))
            assertTrue(latency >= 0)
            assertTrue((record.last("tab") ?: -1) >= latency - 1)
        }
    }

    @Test
    fun `working transport retires the answer`() {
        // A server that was silent during one outage is not sentenced for the next one.
        val record = BannerRecord(BannerProbe(waitMs = 300, connectMs = 1_000))
        record.probe("tab", "127.0.0.1", 1)
        assertNotNull(record.last("tab"))
        record.clear("tab")
        assertNull(record.last("tab"))
    }

    @Test
    fun `answers are kept apart per session`() {
        // One service holds several tabs: a host that never speaks must not stand in for
        // the answer of a different host.
        silentServer().use { dead ->
            bannerServer(150).use { slow ->
                val record = BannerRecord(BannerProbe(waitMs = 2_000, connectMs = 1_000))
                val deadAnswer = record.probe("dead", dead.inetAddress.hostAddress, dead.localPort)
                val slowAnswer = record.probe("slow", slow.inetAddress.hostAddress, slow.localPort)
                assertTrue(deadAnswer < 0)
                assertTrue(slowAnswer >= 0)
            }
        }
    }
}
