package com.sangiorgisrl.screenlink.agent

import android.util.Log
import java.io.BufferedReader
import java.io.IOException
import java.net.HttpURLConnection
import com.sangiorgisrl.screenlink.ssh.isDeadTransport
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * Minimal HTTP/SSE client for a private OpenCode server reached through an SSH
 * local port forward. Basic auth uses the server password; the server is bound to
 * loopback on the remote host and is never exposed on the network.
 */
class OpenCodeHttpClient(
    private val baseUrl: String,
    password: String,
    /** Loopback-forward token from [com.sangiorgisrl.screenlink.ssh.LocalPortForward]. */
    private val localAuthToken: String? = null,
) {
    companion object {
        private const val TAG = "OpenCodeHttp"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 120_000
    }

    private val auth = "Basic " + Base64.getEncoder().encodeToString(
        "opencode:$password".toByteArray(StandardCharsets.UTF_8)
    )
    private val closed = AtomicBoolean(false)

    /** Whether this client has been closed - a stream death AFTER that is expected. */
    val isClosed: Boolean get() = closed.get()

    /**
     * Called once when a request proves the app's own local forward is gone. The
     * adapter uses it to end the transport so the runner re-attaches; the user
     * sees the honest sentence, not the JDK's loopback port.
     */
    @Volatile var onTransportLost: (() -> Unit)? = null

    /** True once a request saw the app's own loopback port refuse the connection. */
    @Volatile var transportLost = false
        private set

    /**
     * True when a capability probe saw a reset/EOF on the forward. That is
     * ambiguous during startup - the local listener can accept while the remote
     * server has not bound its port yet - so it is not treated as a dead transport
     * immediately; connect() uses it only after the bounded startup window.
     */
    @Volatile var probeSawDeadTransport = false
        private set

    private val active = Collections.synchronizedSet(mutableSetOf<HttpURLConnection>())

    /**
     * The API line detection settled on, recorded so a refusal can name it. Without
     * it, "the server speaks a different API version from the one ScreenLink detected"
     * hides the one fact that says whether the fix is the server or ScreenLink's
     * credential for it.
     */
    @Volatile var detectedVersion: OpenCodeApiVersion? = null

    private val detectedLabel: String?
        get() = detectedVersion?.let {
            if (it == OpenCodeApiVersion.V1) "the v1 API" else "the v2 API"
        }

    /**
     * True only when the path answered 2xx **with JSON**. A v2.4.2 server answers
     * every v1 path with `200 text/html` (its own web app), so a status code alone
     * cannot tell the two API lines apart - see [probeAnswer].
     */
    fun probe(path: String): Boolean = probeAnswer(path).let { answer ->
        answer.status?.let { it in 200..299 } == true && answer.json
    }

    /**
     * What a capability probe saw: the status code, and whether the body was JSON.
     *
     * A deliberate 405 and a dead socket are different facts, and the difference is
     * what the user needs to hear: one is a server that is up but speaks another API,
     * the other is a server that is not there. The JSON flag is the third fact: on
     * v2.4.2 an unknown path answers `200` with markup, which is neither of those.
     */
    fun probeAnswer(path: String): OpenCodeProbeAnswer {
        var conn: HttpURLConnection? = null
        return try {
            val connection = open("GET", path, null, "application/json")
            conn = connection
            val status = connection.responseCode
            val contentType = connection.contentType.orEmpty()
            OpenCodeProbeAnswer(
                status = status,
                // Prefer the declared type; fall back to the body's first character
                // when the server leaves the type out.
                json = when {
                    contentType.contains("json", ignoreCase = true) -> true
                    contentType.isNotBlank() -> false
                    else -> {
                        val head = runCatching {
                            (if (status in 200..299) connection.inputStream else connection.errorStream)
                                ?.bufferedReader(StandardCharsets.UTF_8)
                                ?.use { reader -> reader.readText().take(64) }
                        }.getOrNull().orEmpty().trimStart()
                        head.startsWith("{") || head.startsWith("[")
                    }
                },
            )
        } catch (e: IOException) {
            // A capability probe that cannot reach the app's OWN loopback port is
            // not a server that lacks an API: it is a dead forward. Record it so
            // connect() can say so and the runner can re-dial, rather than
            // reporting a version problem for a tunnel that no longer exists. A
            // reset/EOF is ambiguous while the server is still binding, so it is
            // only remembered and judged after the startup window.
            if (AgentStreamDeath.isLocalForwardDeath(e.message)) {
                noteTransportLost()
            } else if (isDeadTransport(e)) {
                probeSawDeadTransport = true
            }
            OpenCodeProbeAnswer(null, false)
        } catch (_: Exception) {
            OpenCodeProbeAnswer(null, false)
        } finally {
            conn?.let {
                active.remove(it)
                runCatching { it.disconnect() }
            }
        }
    }

    /** Status code a status-only probe saw, or null when the path never answered. */
    fun probeStatus(path: String): Int? = probeAnswer(path).status

    fun request(method: String, path: String, body: String? = null): JSONObject {
        val text = requestText(method, path, body)
        if (text.isBlank()) return JSONObject()
        runCatching { JSONObject(text) }.getOrNull()?.let { return it }
        // Some v1 endpoints return a bare JSON array; the callers that need an
        // object response treat that as empty and read the list via requestArray.
        if (runCatching { JSONArray(text) }.isSuccess) return JSONObject()
        // A 200 whose body is not JSON is NOT an empty answer. A v2 server serves
        // its web app for any path it does not know, so an old route comes back as
        // HTML with a success code. Reading that as "the server has nothing" tells
        // the user their models do not exist, which is a lie about their own box.
        throw AgentException(
            "OpenCode answered $path with a non-JSON body: ${text.take(120).replace('\n', ' ')}",
        )
    }

    /**
     * Read a list endpoint. v1's global permission route returns a bare array,
     * while v2 wraps lists in `{data:[...]}`. Both shapes are accepted.
     */
    fun requestArray(method: String, path: String, body: String? = null): JSONArray {
        val text = requestText(method, path, body)
        if (text.isBlank()) return JSONArray()
        runCatching { JSONArray(text) }.getOrNull()?.let { return it }
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return JSONArray()
        return obj.optJSONArray("data") ?: JSONArray()
    }

    private fun requestText(method: String, path: String, body: String?): String {
        val conn = open(method, path, body, "application/json")
        return try {
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(StandardCharsets.UTF_8)
                ?.use { it.readText() }
                .orEmpty()
            if (code !in 200..299) {
                throw AgentException(
                    OpenCodeErrors.httpFailure(method, path, code, text.take(2_000)) +
                        // "a different API version from the one ScreenLink detected" is
                        // only useful if it says which one that was: this sentence is how
                        // a wrong-version reading and a wrong password are told apart.
                        (detectedLabel?.let { " (ScreenLink detected $it)" } ?: ""),
                )
            }
            text
        } catch (e: IOException) {
            // URL.openConnection() does NOT connect: the refusal surfaces here,
            // when the status line is read. Translating it at this point is what
            // keeps the JDK's "Failed to connect to /127.0.0.1:<port>" out of
            // every prompt, command and approval surface - and a reset/EOF means
            // the channel behind the forward died too.
            mapTunnelFailure(e)
        } finally {
            active.remove(conn)
            runCatching { conn.disconnect() }
        }
    }

    /**
     * Blocking SSE reader. [onJson] is called for each complete `data:` event.
     * Closing the client disconnects the stream and unblocks the reader.
     */
    fun streamEvents(
        path: String,
        onJson: (JSONObject) -> Unit,
        onClosed: (String?) -> Unit,
    ) {
        var conn: HttpURLConnection? = null
        var failure: String? = null
        try {
            val connection = open("GET", path, null, "text/event-stream")
            conn = connection
            // The unbounded read timeout belongs to the socket, so it has to be
            // set before the status line is read: reading it opens the socket, and
            // a 60s cap would kill a healthy stream the first time the server goes
            // quiet.
            connection.readTimeout = 0
            active.add(connection)
            val code = connection.responseCode
            if (code !in 200..299) {
                val body = runCatching {
                    connection.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }
                }.getOrNull()
                // Without this check the JDK's own text reaches the transcript:
                // "Server returned HTTP response code: 405 for URL:
                // http://127.0.0.1:41233/event" - a port number the user cannot
                // act on, for a refusal the mapper can explain.
                throw AgentException(OpenCodeErrors.httpFailure("GET", path, code, body?.take(2_000)))
            }
            connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                readSse(reader, onJson)
            }
        } catch (e: IOException) {
            if (!closed.get()) {
                if (isTunnelFailure(e)) {
                    noteTransportLost()
                    failure = AgentStreamDeath.BROKE_MESSAGE
                } else {
                    failure = e.message ?: "OpenCode event stream closed"
                }
            }
        } catch (e: Exception) {
            if (!closed.get()) failure = e.message ?: "OpenCode event stream closed"
        } finally {
            conn?.let {
                active.remove(it)
                runCatching { it.disconnect() }
            }
            onClosed(failure)
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        val copy = synchronized(active) { active.toList() }
        copy.forEach { runCatching { it.disconnect() } }
        active.clear()
    }

    private fun open(
        method: String,
        path: String,
        body: String?,
        accept: String,
    ): HttpURLConnection {
        if (closed.get()) throw AgentException("OpenCode client is closed")
        val conn = try {
            (URL(baseUrl + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                setRequestProperty("Authorization", auth)
                localAuthToken?.takeIf { it.isNotEmpty() }?.let { token ->
                    setRequestProperty(
                        com.sangiorgisrl.screenlink.ssh.LocalForwardAuth.TOKEN_HEADER,
                        token,
                    )
                }
                setRequestProperty("Accept", accept)
                setRequestProperty("Cache-Control", "no-cache")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
        } catch (e: IOException) {
            mapTunnelFailure(e)
        }
        if (body != null) {
            try {
                conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            } catch (e: Exception) {
                runCatching { conn.disconnect() }
                if (e is IOException) mapTunnelFailure(e)
                throw e
            }
        }
        return conn
    }

    /**
     * A refusal of the app's OWN loopback port, or a reset/EOF on it, means the
     * local forward - the agent's tunnel into its harness - died. Say that at the
     * source and end the transport, so no surface (prompt, command, approval,
     * form) can show the JDK's bare "Failed to connect to /127.0.0.1:<port>" for a
     * port nobody chose. Any other failure keeps its own text.
     */
    private fun mapTunnelFailure(e: IOException): Nothing {
        if (isTunnelFailure(e)) {
            Log.w(
                TAG,
                "Local forward died at $baseUrl: ${e.javaClass.simpleName}: ${e.message}",
                e,
            )
            noteTransportLost()
            throw AgentException(AgentStreamDeath.BROKE_MESSAGE, e)
        }
        throw e
    }

    /**
     * A dead local forward and a dead transport are the same event here: the
     * harness is reached through the app's own loopback port, so a reset or EOF on
     * it means the channel behind it stopped existing. See AgentStreamDeath.
     */
    private fun isTunnelFailure(e: Throwable): Boolean =
        AgentStreamDeath.isLocalForwardDeath(e.message) || isDeadTransport(e)

    private fun noteTransportLost() {
        if (transportLost) return
        transportLost = true
        onTransportLost?.invoke()
    }

    private fun readSse(reader: BufferedReader, onJson: (JSONObject) -> Unit) {
        val data = StringBuilder()
        while (!closed.get()) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) {
                if (data.isNotEmpty()) {
                    val text = data.toString()
                    data.setLength(0)
                    val json = runCatching { JSONObject(text) }.getOrNull()
                    if (json != null) onJson(json) else Log.w(TAG, "Ignoring malformed SSE data")
                }
                continue
            }
            if (line.startsWith("data:")) {
                val chunk = line.substring(5).trimStart()
                if (chunk.isNotBlank() && chunk != "[DONE]") {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(chunk)
                }
            }
        }
    }
}
