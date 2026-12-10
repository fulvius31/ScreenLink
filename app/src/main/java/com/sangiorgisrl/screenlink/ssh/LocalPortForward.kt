package com.sangiorgisrl.screenlink.ssh

import android.util.Log
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.Session
import java.net.InetAddress
import java.net.ServerSocket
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
 * every TCP segment - under the path's drop threshold. This is the direction that
 * carries the large HTTP responses and history pages; client-to-server requests are
 * small enough that they do not approach the limit.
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
    }

    // Bind IPv4 explicitly: the handle's baseUrl is http://127.0.0.1:<port>, and
    // getLoopbackAddress() may return ::1 on a dual-stack Android.
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val channels = Collections.synchronizedSet(mutableSetOf<ChannelDirectTCPIP>())
    private val closing = AtomicBoolean(false)
    private var acceptThread: Thread? = null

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
                try {
                    socket.tcpNoDelay = true
                    val channel = session.openChannel("direct-tcpip") as ChannelDirectTCPIP
                    channel.setInputStream(socket.getInputStream())
                    channel.setOutputStream(socket.getOutputStream())
                    channel.setHost(remoteHost)
                    channel.setPort(remotePort)
                    channel.setOrgIPAddress(socket.inetAddress.hostAddress)
                    channel.setOrgPort(socket.port)
                    if (vpnSafe) {
                        // Before connect: this is the max packet size the SERVER
                        // may use for data sent back to us, and ours for data we
                        // send. The window cap stops TCP coalescing several small
                        // packets into the 1.4 KiB segment the VPN drops.
                        channel.setLocalPacketSize(PACKET_SIZE)
                        channel.setLocalWindowSizeMax(WINDOW_SIZE)
                    }
                    channel.connect(CONNECT_TIMEOUT_MS)
                    if (closing.get()) {
                        // close() ran while this channel was connecting; it could not
                        // see the channel yet, so close it here instead of leaking it.
                        runCatching { channel.disconnect() }
                        runCatching { socket.close() }
                    } else {
                        channels.add(channel)
                    }
                } catch (e: Exception) {
                    // The session may be disconnecting, or the remote port refused:
                    // drop this local connection rather than holding it open.
                    Log.w(TAG, "direct-tcpip channel to $remoteHost:$remotePort failed: " +
                        "${e.javaClass.simpleName}: ${e.message}", e)
                    runCatching { socket.close() }
                }
            }
        }, "screenlink-local-forward").apply {
            isDaemon = true
            start()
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
    }
}
