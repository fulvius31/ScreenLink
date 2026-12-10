package com.sangiorgisrl.screenlink.ssh

import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * One question, asked without credentials: does the host ever speak first?
 *
 * A dial can reach the port (the TCP handshake completes) and then go silent, and the two
 * reasons look identical from inside the handshake:
 *
 *  - the server is SLOW to start the session - sshd doing a reverse DNS lookup for a source
 *    address it has never seen (a phone arriving over a VPN from mobile data), PAM or LDAP
 *    in front of the login, a loaded host. OpenSSH-based clients wait 30 s or more for that
 *    and never mention it, so "another SSH app connects fine" while this one reports a stall
 *    is exactly what a too-short handshake window looks like;
 *  - the path drops the SSH session after accepting the connection: a tunnel MTU too large
 *    for the mobile link, or a firewall that lets the SYN through and discards the rest.
 *
 * The SSH identification line is sent by the server BEFORE anything else, unauthenticated,
 * so reading it distinguishes the two: a banner that arrives after 20 s of silence says the
 * server is slow (and says by how much, which is what the next dial's handshake window is
 * sized from); no banner at all says the session is being eaten.
 *
 * Nothing is sent and no credential is involved - the client only listens.
 */
class BannerProbe(
    /** How long to wait for the first byte. Longer than any handshake window the app uses,
     *  so the answer is never "I gave up first". */
    private val waitMs: Int = 45_000,
    /** How long the TCP connection itself may take. */
    private val connectMs: Int = 10_000,
) {

    /**
     * What the port said.
     *
     * [bannerLatencyMs] is null when nothing arrived (or the connection failed): the port
     * accepted the connection and stayed quiet. When it is not null, the host spoke, and
     * the number is how long it made a client wait - which is the figure a handshake window
     * has to exceed.
     */
    data class Answer(val bannerLatencyMs: Long?, val sawSshBanner: Boolean)

    fun probe(host: String, port: Int): Answer {
        val started = System.nanoTime()
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), connectMs)
                socket.soTimeout = waitMs
                // The identification line ends with a newline and is capped at 255
                // characters by RFC 4253 4.2, so a bounded read is the whole message.
                val input = socket.getInputStream()
                val buffer = ByteArray(256)
                var read = 0
                while (read < buffer.size) {
                    val byte = input.read()
                    if (byte == -1) break
                    buffer[read++] = byte.toByte()
                    if (byte == '\n'.code) break
                }
                val latency = (System.nanoTime() - started) / 1_000_000
                // Nothing arrived is answered the same way whether the peer hung up or kept
                // the connection open in silence: what matters is that it never spoke.
                if (read == 0) Answer(null, false) else Answer(latency, String(buffer, 0, read).startsWith("SSH-"))
            }
        }.getOrElse { error ->
            // A timeout here is the answer, not a failure: the port accepted the connection
            // and never spoke. Anything else (refused, no route, DNS) says the same thing
            // about this dial.
            if (error is SocketTimeoutException) Answer(null, false) else Answer(null, false)
        }
    }
}
