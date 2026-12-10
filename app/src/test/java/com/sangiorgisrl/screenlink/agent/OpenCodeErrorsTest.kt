package com.sangiorgisrl.screenlink.agent

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * What an OpenCode refusal looks like when it reaches the user.
 *
 * The mapping is the product here: the status number alone ("405") and the raw
 * body (an HTML page, or nothing at all) both leave the reader with a red row they
 * cannot act on, which is the bug these tests pin down. The second half drives a
 * real socket against a real refusal, because the transport used to hand over the
 * JDK's own text - a port number and nothing else.
 */
class OpenCodeErrorsTest {

    @Test
    fun `a refusal with no body still names the call and the reason`() {
        val text = refusal(405, "")
        assertTrue(text.contains("HTTP 405"), text)
        assertTrue(text.contains("POST /session/s-1/message"), text)
        assertTrue(text.contains("does not accept POST on that route"), text)
        assertTrue(text.contains("different API version"), text)
        // Nothing to quote, so no dangling "The server said:" with nothing after it.
        assertTrue(!text.contains("The server said"), text)
    }

    @Test
    fun `an html error page is reported as a route mismatch, not pasted into the transcript`() {
        val page = "<!DOCTYPE html><html><head>405: Method Not Allowed</head><body>" +
            "<h1>Method Not Allowed</h1>" + "x".repeat(1_900) + "</body></html>"
        val text = refusal(405, page, "text/html")
        assertTrue(text.contains("HTML page instead of JSON"), text)
        assertTrue(!text.contains("<html"), text)
        assertTrue(!text.contains("x".repeat(100)), text)
        assertTrue(text.length < 600, "markup dump reached the user: ${text.length} chars")
    }

    @Test
    fun `a json error body is quoted as one readable sentence`() {
        val text = refusal(404, "{\"name\":\"NotFoundError\",\"data\":{\"message\":\"Session not found\"}}")
        assertTrue(text.contains("The server said: Session not found"), text)
        assertTrue(text.contains("the server has no such route"), text)
    }

    @Test
    fun `a server-side failure names itself and keeps its message short`() {
        val long = "boom " + "y".repeat(5_000)
        val text = refusal(500, "{\"message\":\"$long\"}")
        assertTrue(text.contains("the OpenCode server itself failed"), text)
        assertTrue(text.contains("boom"), text)
        assertTrue(text.length < 400, "unbounded body: ${text.length} chars")
        assertTrue(!text.contains("\n"), "the detail must stay on one line: $text")
    }

    @Test
    fun `a rejected password is not described as a version problem`() {
        val text = refusal(401, "")
        assertTrue(text.contains("password"), text)
        assertTrue(!text.contains("API version"), text)
    }

    @Test
    fun `the transport sentence is the mapper sentence, byte for byte`() {
        assertEquals(OpenCodeErrors.httpFailure("POST", "/session/s-1/message", 405, ""), refusal(405, ""))
    }

    @Test
    fun `a probe keeps the status code it saw and still rejects a non-2xx answer`() {        Refuser(405, "").use { refuser ->
            val client = OpenCodeHttpClient("http://127.0.0.1:${refuser.port}", "secret")
            // A 405 is not this API, but the code is the answer the user needs: it
            // says the server is there and refuses this route.
            assertEquals(405, client.probeStatus("/api/info"))
            assertEquals(false, client.probe("/api/info"))
            client.close()
        }
        // Nothing is listening on this port: no code, and a different sentence.
        val dead = OpenCodeHttpClient("http://127.0.0.1:1", "secret")
        assertNull(dead.probeStatus("/api/info"))
        dead.close()
        assertEquals("/api/info did not answer", OpenCodeErrors.probeOutcome("/api/info", null))
        assertEquals("/api/info answered HTTP 405", OpenCodeErrors.probeOutcome("/api/info", 405))
    }

    @Test
    fun `an event stream refused by the server says so instead of the socket error`() {
        Refuser(405, "<html><body>405: Method Not Allowed</body></html>", "text/html").use { refuser ->
            val client = OpenCodeHttpClient("http://127.0.0.1:${refuser.port}", "secret")
            var closedWith: String? = null
            client.streamEvents("/event", onJson = { }, onClosed = { closedWith = it })
            val text = closedWith.orEmpty()
            assertTrue(text.contains("HTTP 405"), text)
            assertTrue(text.contains("GET /event"), text)
            // The JDK sentence named an ephemeral port and explained nothing.
            assertTrue(!text.contains("Server returned HTTP response code"), text)
            client.close()
        }
    }

    @Test
    fun `a refusal names the api line ScreenLink settled on`() {
        // "a different API version from the one ScreenLink detected" cannot be acted
        // on unless the sentence says which line that was: v1 and v2 failures look the
        // same otherwise, and their fixes are opposite.
        Refuser(405, "").use { refuser ->
            val client = OpenCodeHttpClient("http://127.0.0.1:${refuser.port}", "secret")
            client.detectedVersion = OpenCodeApiVersion.V1
            val failure = assertThrows(AgentException::class.java) {
                client.request("POST", "/session/s-1/summarize", "{}")
            }
            client.close()
            val text = failure.message.orEmpty()
            assertTrue(text.contains("detected the v1 API"), text)
            assertTrue(text.contains("POST /session/s-1/summarize"), text)
        }
        Refuser(404, "").use { refuser ->
            val client = OpenCodeHttpClient("http://127.0.0.1:${refuser.port}", "secret")
            client.detectedVersion = OpenCodeApiVersion.V2
            val failure = assertThrows(AgentException::class.java) {
                client.request("POST", "/api/session/s-1/compact", "{}")
            }
            client.close()
            assertTrue(failure.message.orEmpty().contains("detected the v2 API"), failure.message.orEmpty())
        }
    }

    private fun refusal(status: Int, body: String, contentType: String = "text/plain"): String {
        Refuser(status, body, contentType).use { refuser ->
            val client = OpenCodeHttpClient("http://127.0.0.1:${refuser.port}", "secret")
            val failure = assertThrows(AgentException::class.java) {
                client.request("POST", "/session/s-1/message", "{}")
            }
            client.close()
            return failure.message.orEmpty()
        }
    }
}

/**
 * Loopback HTTP responder that answers every request the same way, so a
 * server-side refusal can be reproduced without a remote box. Written on a plain
 * [ServerSocket]: the JDK's own HTTP server is not on the unit-test classpath.
 */
private class Refuser(
    private val status: Int,
    private val body: String,
    private val contentType: String = "text/plain",
) : AutoCloseable {
    private val listener = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val port: Int = listener.localPort

    init {
        Thread {
            while (!listener.isClosed) {
                runCatching {
                    listener.accept().use { socket ->
                        val input = socket.getInputStream()
                        // Read the request out, including its body: bytes left
                        // unread can stall the client before it reads the response.
                        input.readAsciiLine() // request line
                        var contentLength = 0
                        while (true) {
                            val header = input.readAsciiLine()
                            if (header.isNullOrEmpty()) break
                            if (header.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLength = header.substringAfter(':').trim().toIntOrNull() ?: 0
                            }
                        }
                        if (contentLength > 0) input.readNBytes(contentLength)
                        val payload = body.toByteArray(StandardCharsets.UTF_8)
                        socket.getOutputStream().apply {
                            write(
                                (
                                    "HTTP/1.1 $status Refused\r\n" +
                                        "Content-Type: $contentType\r\n" +
                                        "Content-Length: ${payload.size}\r\n" +
                                        "Connection: close\r\n\r\n"
                                    ).toByteArray(StandardCharsets.US_ASCII)
                            )
                            if (payload.isNotEmpty()) write(payload)
                            flush()
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        runCatching { listener.close() }
    }
}

/**
 * One ASCII line from the raw stream. A [java.io.BufferedReader] is not usable
 * here: it buffers the request body along with the headers, and the body could
 * then not be read to length.
 */
private fun InputStream.readAsciiLine(): String? {
    val buffer = ByteArrayOutputStream()
    while (true) {
        when (val next = read()) {
            -1 -> return if (buffer.size() == 0) null else buffer.toString(StandardCharsets.US_ASCII)
            '\n'.code -> return buffer.toString(StandardCharsets.US_ASCII).trimEnd('\r')
            else -> buffer.write(next)
        }
    }
}
