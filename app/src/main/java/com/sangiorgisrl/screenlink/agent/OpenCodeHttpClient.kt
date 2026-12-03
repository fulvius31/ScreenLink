package com.sangiorgisrl.screenlink.agent

import android.util.Log
import java.io.BufferedReader
import java.io.IOException
import java.net.HttpURLConnection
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
) {
    companion object {
        private const val TAG = "OpenCodeHttp"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 60_000
    }

    private val auth = "Basic " + Base64.getEncoder().encodeToString(
        "opencode:$password".toByteArray(StandardCharsets.UTF_8)
    )
    private val closed = AtomicBoolean(false)
    private val active = Collections.synchronizedSet(mutableSetOf<HttpURLConnection>())

    fun probe(path: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val connection = open("GET", path, null, "application/json")
            conn = connection
            connection.responseCode in 200..299
        } catch (_: Exception) {
            false
        } finally {
            conn?.let {
                active.remove(it)
                runCatching { it.disconnect() }
            }
        }
    }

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
                throw AgentException("OpenCode HTTP $code: ${text.take(2_000)}")
            }
            text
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
            connection.readTimeout = 0
            active.add(connection)
            connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                readSse(reader, onJson)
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
        val conn = (URL(baseUrl + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
            setRequestProperty("Authorization", auth)
            setRequestProperty("Accept", accept)
            setRequestProperty("Cache-Control", "no-cache")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        if (body != null) {
            try {
                conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            } catch (e: Exception) {
                runCatching { conn.disconnect() }
                throw e
            }
        }
        return conn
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
