package com.sangiorgisrl.screenlink.agent

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * How ScreenLink decides which OpenCode API a server speaks.
 *
 * Every case here is a reading measured against a live `opencode v2.4.2`, not a guess:
 *
 * - `GET /api/info` -> `200 application/json` with the right password,
 *   `401 {"_tag":"UnauthorizedError"}` with a wrong or empty one.
 * - `GET /session`, `/session/:id`, `/config/providers`, `/event` -> **`200 text/html`**,
 *   the server's own web app, **whatever the credentials are**.
 *
 * That combination is the trap: a status-only probe sees a 200 on a v1 path and calls the
 * server v1, after which every v1 route answers `405` and the user is told their server is
 * the wrong version when what changed was the password. So only a **JSON** body counts as
 * evidence, and a refused credential is decided before any v1 reading.
 */
class OpenCodeVersionDetectionTest {

    private val json = true
    private val markup = false

    @Test
    fun `a json answer on the v2 route is v2`() {
        assertEquals(
            OpenCodeVersionReading.Detected(OpenCodeApiVersion.V2),
            OpenCodeProtocol.readApiVersion(
                info = OpenCodeProbeAnswer(200, json),
                session = OpenCodeProbeAnswer(200, markup),
            ),
        )
    }

    @Test
    fun `a refused password outranks the html the v1 path serves`() {
        // Measured: /api/info 401 + /session 200 text/html. Reading the 200 as a v1
        // API is what makes every later call 405 and blames the server's version.
        assertEquals(
            OpenCodeVersionReading.RefusedPassword(401),
            OpenCodeProtocol.readApiVersion(
                info = OpenCodeProbeAnswer(401, json),
                session = OpenCodeProbeAnswer(200, markup),
            ),
        )
        assertEquals(
            OpenCodeVersionReading.RefusedPassword(403),
            OpenCodeProtocol.readApiVersion(
                info = OpenCodeProbeAnswer(403, json),
                session = OpenCodeProbeAnswer(200, markup),
            ),
        )
    }

    @Test
    fun `only a json body on the v1 path makes a server v1`() {
        assertEquals(
            OpenCodeVersionReading.Detected(OpenCodeApiVersion.V1),
            OpenCodeProtocol.readApiVersion(
                info = OpenCodeProbeAnswer(404, markup),
                session = OpenCodeProbeAnswer(200, json),
            ),
        )
        // The same status with markup is not a v1 session list: it is the web app a
        // v2 server serves for a path it does not know.
        assertEquals(
            OpenCodeVersionReading.KeepPolling,
            OpenCodeProtocol.readApiVersion(
                info = OpenCodeProbeAnswer(404, markup),
                session = OpenCodeProbeAnswer(200, markup),
            ),
        )
    }

    @Test
    fun `two deliberate 4xx answers end the wait, a silent one does not`() {
        assertEquals(
            OpenCodeVersionReading.NoUsableApi,
            OpenCodeProtocol.readApiVersion(
                info = OpenCodeProbeAnswer(404, json),
                session = OpenCodeProbeAnswer(405, json),
            ),
        )
        // Nothing listening yet: the server prints its listening line before the
        // HTTP layer can answer, so this is a retry, not a verdict.
        assertEquals(
            OpenCodeVersionReading.KeepPolling,
            OpenCodeProtocol.readApiVersion(
                info = OpenCodeProbeAnswer(null, markup),
                session = OpenCodeProbeAnswer(null, markup),
            ),
        )
    }

    @Test
    fun `a probe sees markup as markup, even with a success code`() {
        WebAppThenApi().use { fake ->
            val client = OpenCodeHttpClient("http://127.0.0.1:${fake.port}", "secret")
            // 200 + HTML: up, but not this API.
            assertEquals(200, client.probeAnswer("/session").status)
            assertEquals(false, client.probeAnswer("/session").json)
            assertEquals(false, client.probe("/session"))
            // 200 + JSON: this API.
            assertEquals(200, client.probeAnswer("/api/info").status)
            assertEquals(true, client.probeAnswer("/api/info").json)
            assertEquals(true, client.probe("/api/info"))
            client.close()
        }
    }

    @Test
    fun `the live combination - 401 on the v2 route, html on the v1 route`() {
        WebAppThenApi(refuseInfo = true).use { fake ->
            val client = OpenCodeHttpClient("http://127.0.0.1:${fake.port}", "wrong-password")
            val reading = OpenCodeProtocol.readApiVersion(
                info = client.probeAnswer("/api/info"),
                session = client.probeAnswer("/session"),
            )
            client.close()
            // Not "this is a v1 server": the credential is what the server refused.
            assertEquals(OpenCodeVersionReading.RefusedPassword(401), reading)
            assertFalse(reading is OpenCodeVersionReading.Detected)
            assertTrue(
                reading is OpenCodeVersionReading.RefusedPassword,
                "a bad password must not be reported as a version",
            )
        }
    }
}

/**
 * A server that behaves like `opencode v2.4.2`: JSON on `/api/info`, and the web app
 * (`200 text/html`) on every v1 path. With [refuseInfo] the v2 route answers 401 instead,
 * which is what a mismatched server password does.
 */
private class WebAppThenApi(
    private val refuseInfo: Boolean = false,
) : AutoCloseable {
    private val listener = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val port: Int = listener.localPort

    init {
        Thread {
            while (!listener.isClosed) {
                runCatching {
                    listener.accept().use { socket ->
                        val input = socket.getInputStream()
                        val requestLine = input.readAsciiLine()
                        // Headers are read out and discarded: unread bytes can stall
                        // the client before it reads the response.
                        while (!input.readAsciiLine().isNullOrEmpty()) Unit
                        val path = requestLine.orEmpty().split(" ").getOrNull(1).orEmpty()
                        val answer = when {
                            path == "/api/info" && refuseInfo ->
                                intArrayOf(401) to
                                    """application/json|{"_tag":"UnauthorizedError"}"""
                            path == "/api/info" ->
                                intArrayOf(200) to """application/json|{"version":"2.4.2"}"""
                            else -> intArrayOf(200) to
                                """text/html|<!doctype html><html><body>web app</body></html>"""
                        }
                        val type = answer.second.substringBefore('|')
                        val payload = answer.second.substringAfter('|')
                            .toByteArray(StandardCharsets.UTF_8)
                        socket.getOutputStream().apply {
                            write(
                                (
                                    "HTTP/1.1 ${answer.first.first()} Answer\r\n" +
                                        "Content-Type: $type\r\n" +
                                        "Content-Length: ${payload.size}\r\n" +
                                        "Connection: close\r\n\r\n"
                                    ).toByteArray(StandardCharsets.US_ASCII)
                            )
                            write(payload)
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

    private fun InputStream.readAsciiLine(): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val read = read()
            if (read == -1) return if (bytes.size() == 0) null else bytes.toString(StandardCharsets.US_ASCII)
            if (read == '\n'.code) return bytes.toString(StandardCharsets.US_ASCII).trimEnd('\r')
            bytes.write(read)
        }
    }

    override fun close() {
        listener.close()
    }
}
