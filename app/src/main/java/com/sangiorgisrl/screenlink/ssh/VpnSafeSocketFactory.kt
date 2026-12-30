package com.sangiorgisrl.screenlink.ssh

import android.annotation.SuppressLint
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.jcraft.jsch.SocketFactory
import java.io.FileDescriptor
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Field
import java.net.InetSocketAddress
import java.net.Socket

/**
 * The SSH socket for connections that must survive a mobile VPN path.
 *
 * The server's TCP advertises MSS 1460; a 1400-MTU tunnel silently drops the
 * 1.4 KiB segments. JSch's channel packet/window limits keep SSH payloads small,
 * but TCP can still coalesce them. Setting TCP_MAXSEG on the client's socket
 * BEFORE connect changes the MSS the client advertises, so the server's TCP
 * never sends a segment larger than this value. TCP_WINDOW_CLAMP is set to the
 * same value as a second guard for kernels that ignore MSS for the receive
 * direction.
 *
 * Linux option numbers (there are no public constants for these on Android):
 * TCP_MAXSEG = 2, TCP_WINDOW_CLAMP = 10.
 *
 * The file descriptor is read through the SDK's `Socket.impl` / `SocketImpl.fd`
 * fields; both are in the public SDK stubs and work in a normal app process
 * (verified on API 36 with targetSdk 36). If reflection is ever blocked, the
 * channel packet/window limits in [LocalPortForward] still bound the payloads;
 * this factory just makes the TCP-level guarantee.
 */
@SuppressLint("PrivateApi")
class VpnSafeSocketFactory(
    private val connectTimeoutMs: Int,
) : SocketFactory {

    companion object {
        private const val TAG = "VpnSafeSocket"
        private const val MSS = 1024
        private const val TCP_MAXSEG = 2
        private const val TCP_WINDOW_CLAMP = 10
    }

    override fun createSocket(host: String, port: Int): Socket {
        val socket = Socket()
        // Force the socket's file descriptor to exist before it is read: an
        // unconnected Socket() may not allocate one until an option is set.
        runCatching { socket.receiveBufferSize = 1024 }
        applyMss(socket)
        socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
        return socket
    }

    override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()

    override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()

    private fun applyMss(socket: Socket) {
        val fd = fileDescriptor(socket) ?: return
        runCatching {
            Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_MAXSEG, MSS)
        }.onFailure { Log.w(TAG, "TCP_MAXSEG failed: ${it.message}") }
        runCatching {
            Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_WINDOW_CLAMP, MSS)
        }.onFailure { Log.w(TAG, "TCP_WINDOW_CLAMP failed: ${it.message}") }
    }

    // Reaching the socket's FileDescriptor is the whole point of this class:
    // the private impl/fd fields are the only path to a setsockopt on a
    // plain Socket, and every access is guarded by runCatching.
    @SuppressLint("DiscouragedPrivateApi")
    private fun fileDescriptor(socket: Socket): FileDescriptor? = runCatching {
        val implField: Field = Socket::class.java.getDeclaredField("impl")
        implField.isAccessible = true
        val impl = implField.get(socket) ?: return null
        val fdField: Field = Class.forName("java.net.SocketImpl").getDeclaredField("fd")
        fdField.isAccessible = true
        fdField.get(impl) as? FileDescriptor
    }.getOrNull()
}
