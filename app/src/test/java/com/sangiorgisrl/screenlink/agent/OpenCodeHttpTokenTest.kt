package com.sangiorgisrl.screenlink.agent

import com.sangiorgisrl.screenlink.ssh.LocalForwardAuth
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OpenCodeHttpTokenTest {

    @Test
    fun `the local token header is sent on HTTP requests`() {
        val token = "tok_abc_123"
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val captured = arrayOfNulls<String>(1)
            val ready = CountDownLatch(1)
            val thread = Thread {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val head = StringBuilder()
                    while (true) {
                        val line = reader.readLine() ?: break
                        head.append(line).append("\r\n")
                        if (line.isEmpty()) break
                    }
                    captured[0] = head.toString()
                    ready.countDown()
                    val body = "{}"
                    socket.getOutputStream().write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                            "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body")
                            .toByteArray(Charsets.ISO_8859_1),
                    )
                    socket.getOutputStream().flush()
                }
            }.apply { isDaemon = true; start() }
            val client = OpenCodeHttpClient("http://127.0.0.1:${server.localPort}", "pw", token)
            val answer = client.probeAnswer("/api/info")
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            assertEquals(200, answer.status)
            val head = captured[0].orEmpty()
            assertTrue(head.contains("${LocalForwardAuth.TOKEN_HEADER}: $token", ignoreCase = true), head)
            thread.join(5_000)
        }
    }
}
