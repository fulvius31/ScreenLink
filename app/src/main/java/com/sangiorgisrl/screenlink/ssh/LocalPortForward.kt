package com.sangiorgisrl.screenlink.ssh

import android.util.Log
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.Session
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.SequenceInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A local port forward whose SSH channel packets fit a mobile VPN path.
 *
 * JSch's own `setPortForwardingL` builds a `ChannelDirectTCPIP` with its default
 * 16 KiB local packet size. The server then sends channel data in packets up to
 * that size, which TCP turns into 1.4 KiB segments. A VPN tunnel built for a
 * 1400-MTU mobile link silently drops those (the same blackhole that ate the
 * post-quantum KEX - see [SshAlgorithmPolicy]), so an OpenCode response or a
 * history page dies mid-transfer and the SSH session is written off. Advertising
 * a small max packet size keeps every server-to-phone SSH packet - and therefore
 * every TCP segment - under the path's drop threshold.
 *
 * The forward binds 127.0.0.1, which every app on Android shares. Each local
 * connection must therefore present a random per-forward token in the first HTTP
 * request head before a direct-tcpip channel is opened; the remote OpenCode server
 * ignores the extra header. Accepted sockets are handled on their own daemon
 * thread with a total authentication deadline so one slow local client cannot
 * block legitimate requests in the accept loop.
 */
class LocalPortForward(
    private val session: Session,
    private val remoteHost: String,
    private val remotePort: Int,
    /**
     * True on a mobile path: advertise 448-byte packets and an 896-byte window.
     * False on Wi-Fi: leave JSch's defaults (16 KiB / 1 MiB) for full speed.
     */
    private val vpnSafe: Boolean = true,
) : AutoCloseable {

    companion object {
        private const val TAG = "LocalPortForward"
        private const val CONNECT_TIMEOUT_MS = 15_000

        /**
         * One SSH channel data packet. Small enough that even two packets coalesced
         * by the server's TCP stay under a 1400-MTU VPN's drop threshold.
         */
        private const val PACKET_SIZE = 448

        /**
         * The channel window, in bytes. Two packets fit, and the server must wait
         * for our window adjust before sending more: TCP cannot coalesce three
         * packets into a segment the tunnel would drop.
         */
        private const val WINDOW_SIZE = PACKET_SIZE * 2
        private const val AUTH_TIMEOUT_MS = 5_000L
        private const val MAX_HEAD_BYTES = 64 * 1024

        private fun randomToken(): String {
            val bytes = ByteArray(24)
            SecureRandom().nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }

    // Bind IPv4 explicitly: the handle's baseUrl is http://127.0.0.1:<port>, and
    // getLoopbackAddress() may return ::1 on a dual-stack Android.
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val channels = Collections.synchronizedSet(mutableSetOf<ChannelDirectTCPIP>())
    private val sockets = Collections.synchronizedSet(mutableSetOf<Socket>())
    private val closing = AtomicBoolean(false)
    private var acceptThread: Thread? = null

    /**
     * Random token every local client must present in the first HTTP request
     * head. It never leaves this process; the remote server ignores the header.
     */
    val authToken: String = randomToken()

    /** The loopback port the app talks to; `http://127.0.0.1:<localPort>`. */
    val localPort: Int get() = server.localPort

    init {
        acceptThread = Thread({
            while (!closing.get()) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                if (closing.get()) {
                    runCatching { socket.close() }
                    break
                }
                sockets += socket
                Thread({ handleClient(socket) }, "screenlink-local-client").apply {
                    isDaemon = true
                    start()
                }
            }
        }, "screenlink-local-forward").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleClient(socket: Socket) {
        var handedOff = false
        try {
            socket.tcpNoDelay = true
            val head = readAuthorizedHead(socket)
            if (head == null) {
                writeUnauthorized(socket)
                return
            }
            if (closing.get()) return
            val channel = session.openChannel("direct-tcpip") as ChannelDirectTCPIP
            // Replay the request head we read for authentication, then stream the
            // rest of the socket unchanged to the remote.
            channel.setInputStream(
                SequenceInputStream(ByteArrayInputStream(head), socket.getInputStream()),
            )
            channel.setOutputStream(socket.getOutputStream())
            channel.setHost(remoteHost)
            channel.setPort(remotePort)
            channel.setOrgIPAddress(socket.inetAddress.hostAddress)
            channel.setOrgPort(socket.port)
            if (vpnSafe) {
                // Before connect: this is the max packet size the SERVER may use
                // for data sent back to us, and ours for data we send. The window
                // cap stops TCP coalescing several small packets into the 1.4 KiB
                // segment the VPN drops.
                channel.setLocalPacketSize(PACKET_SIZE)
                channel.setLocalWindowSizeMax(WINDOW_SIZE)
            }
            channel.connect(CONNECT_TIMEOUT_MS)
            if (closing.get()) {
                // close() ran while this channel was connecting; it could not see
                // the channel yet, so close it here instead of leaking it.
                runCatching { channel.disconnect() }
                runCatching { socket.close() }
            } else {
                channels.add(channel)
                handedOff = true
                // close() may have snapshotted the set before this add.
                if (closing.get()) {
                    channels.remove(channel)
                    runCatching { channel.disconnect() }
                    runCatching { socket.close() }
                }
                // Prune channels JSch has already closed (local socket EOF) so the
                // set does not grow for the forward's life.
                synchronized(channels) {
                    channels.removeAll { runCatching { it.isClosed }.getOrDefault(true) }
                }
            }
        } catch (e: Exception) {
            // The session may be disconnecting, or the remote port refused: drop
            // this local connection rather than holding it open.
            Log.w(
                TAG,
                "direct-tcpip channel to $remoteHost:$remotePort failed: " +
                    "${e.javaClass.simpleName}: ${e.message}",
                e,
            )
        } finally {
            if (!handedOff || closing.get()) {
                runCatching { socket.close() }
                sockets.remove(socket)
            }
        }
    }

    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        runCatching { server.close() }
        acceptThread?.interrupt()
        acceptThread = null
        val copy = synchronized(channels) { channels.toList() }
        copy.forEach { runCatching { it.disconnect() } }
        channels.clear()
        val openSockets = synchronized(sockets) { sockets.toList() }
        openSockets.forEach { runCatching { it.close() } }
        sockets.clear()
    }

    /**
     * Read the first HTTP request head with a TOTAL authentication deadline and a
     * byte cap, keeping it only when it carries [authToken]. Returns null on EOF,
     * timeout, over-cap input, or a missing/wrong token.
     */
    private fun readAuthorizedHead(socket: Socket): ByteArray? {
        val input = socket.getInputStream()
        val deadline = System.nanoTime() + AUTH_TIMEOUT_MS * 1_000_000L
        val head = LocalForwardAuth.readHead(
            token = authToken,
            maxBytes = MAX_HEAD_BYTES,
            deadlineNanos = deadline,
            nowNanos = { System.nanoTime() },
            readByte = {
                if (closing.get()) throw java.io.IOException("forward closing")
                val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L)
                socket.soTimeout = remainingMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val b = input.read()
                if (b < 0) throw java.io.EOFException("closed before request head")
                b
            },
        )
        socket.soTimeout = 0
        return head
    }

    private fun writeUnauthorized(socket: Socket) {
        runCatching {
            socket.getOutputStream().write(
                ("HTTP/1.1 401 Unauthorized\r\n" +
                    "Connection: close\r\n" +
                    "Content-Length: 0\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
            )
            socket.getOutputStream().flush()
        }
        runCatching { socket.close() }
        sockets.remove(socket)
    }
}

/**
 * Pure validation and bounded head reading for the loopback-forward token.
 * Header name comparison is case-insensitive; the token value is exact. Lines
 * are parsed with strict CRLF framing so this gate sees the same header the
 * remote HTTP server will parse.
 */
object LocalForwardAuth {
    const val TOKEN_HEADER = "X-ScreenLink-Token"

    fun isAuthorized(head: ByteArray, token: String): Boolean {
        if (token.isEmpty()) return false
        val text = String(head, Charsets.ISO_8859_1)
        if (!text.endsWith("\r\n\r\n")) return false
        // First line is the request line; headers follow CRLF-delimited.
        return text.substring(0, text.length - 4)
            .split("\r\n")
            .drop(1)
            .any { line ->
                val colon = line.indexOf(':')
                if (colon <= 0) return@any false
                line.substring(0, colon).trim().equals(TOKEN_HEADER, ignoreCase = true) &&
                    line.substring(colon + 1).trim() == token
            }
    }

    /**
     * Read bytes until CRLFCRLF (bounded), enforcing a monotonic deadline before
     * every byte. Returns the complete head only when [isAuthorized] passes.
     */
    fun readHead(
        token: String,
        maxBytes: Int = 64 * 1024,
        deadlineNanos: Long = Long.MAX_VALUE,
        nowNanos: () -> Long = { System.nanoTime() },
        readByte: () -> Int,
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        val window = ArrayDeque<Int>(4)
        while (out.size() < maxBytes) {
            if (nowNanos() > deadlineNanos) return null
            val b = try {
                readByte()
            } catch (_: Exception) {
                return null
            }
            if (b < 0) return null
            out.write(b)
            window.addLast(b)
            if (window.size > 4) window.removeFirst()
            if (window.size == 4 &&
                window.elementAt(0) == '\r'.code &&
                window.elementAt(1) == '\n'.code &&
                window.elementAt(2) == '\r'.code &&
                window.elementAt(3) == '\n'.code
            ) {
                val bytes = out.toByteArray()
                return if (isAuthorized(bytes, token)) bytes else null
            }
        }
        return null
    }
}
