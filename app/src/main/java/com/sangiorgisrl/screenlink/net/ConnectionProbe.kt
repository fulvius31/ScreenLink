package com.sangiorgisrl.screenlink.net

import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** What a reachability test found, in the terms the form can explain. */
sealed interface ProbeResult {
    /** The host answered and sent an SSH banner (the line starts with `SSH-`). */
    data class Reachable(val banner: String) : ProbeResult

    /** Something answered, but the first line is not an SSH banner. */
    data class NotSsh(val banner: String) : ProbeResult

    /** TCP connected, but the host never sent an SSH banner. */
    data object NoBanner : ProbeResult

    /** The host refused the port: wrong port, or nothing listening. */
    data object Refused : ProbeResult

    /** No TCP connection within the budget: wrong address, firewall or VPN. */
    data object TimedOut : ProbeResult

    /** DNS could not resolve the name. */
    data class UnknownHost(val host: String) : ProbeResult

    /** Any other failure, with the platform's message. */
    data class Failed(val message: String) : ProbeResult
}

/**
 * A cheap "is this address an SSH server?" check for the connection form.
 *
 * Deliberately unauthenticated: it opens TCP, reads the SSH identification line
 * and closes. No password, key or host-key decision is involved, so the form can
 * offer it before a connection is saved and without triggering the trust dialog.
 * The point is to catch a typo, a closed port or a VPN that is not carrying the
 * app before the user spends time on a full login.
 */
object ConnectionProbe {

    const val DEFAULT_TIMEOUT_MS = 6_000

    fun probe(
        host: String,
        port: Int,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    ): ProbeResult {
        val socket = Socket()
        var connected = false
        return try {
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            connected = true
            socket.soTimeout = timeoutMs
            val reader = socket.getInputStream().bufferedReader()
            // RFC 4253 allows lines before the identification string, so read a
            // few and look for the SSH banner instead of judging the first one.
            var firstLine: String? = null
            var sshBanner: String? = null
            for (i in 0 until 5) {
                val line = try {
                    reader.readLine()
                } catch (_: SocketTimeoutException) {
                    null
                } ?: break
                val trimmed = line.trim().take(200)
                if (trimmed.isEmpty()) continue
                if (firstLine == null) firstLine = trimmed
                if (trimmed.startsWith("SSH-")) {
                    sshBanner = trimmed
                    break
                }
            }
            when {
                sshBanner != null -> ProbeResult.Reachable(sshBanner!!)
                firstLine != null -> ProbeResult.NotSsh(firstLine!!)
                else -> ProbeResult.NoBanner
            }
        } catch (e: UnknownHostException) {
            ProbeResult.UnknownHost(host)
        } catch (e: SocketTimeoutException) {
            if (connected) ProbeResult.NoBanner else ProbeResult.TimedOut
        } catch (e: ConnectException) {
            ProbeResult.Refused
        } catch (e: IOException) {
            ProbeResult.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            runCatching { socket.close() }
        }
    }
}
