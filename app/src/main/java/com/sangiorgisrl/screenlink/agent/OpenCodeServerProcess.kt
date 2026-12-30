package com.sangiorgisrl.screenlink.agent

import android.util.Log
import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.ssh.LocalPortForward
import com.sangiorgisrl.screenlink.ssh.SshClient
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Starts a private OpenCode HTTP server inside a detached GNU Screen session on
 * the remote host and forwards its loopback port to Android.
 *
 * The server is deliberately not a child of the SSH channel: a dropped
 * connection must not kill it, because the user's session, its pending
 * approvals and any running turn live in that process. Closing the app's
 * connection therefore only removes the port forward; [Handle.terminateRemote]
 * is what actually stops the server.
 *
 * The server password is written to a 0600 file in the session's own private
 * directory and kept there for the life of the session, so a reconnect on a new
 * SSH connection can re-attach to the same server instead of starting a second
 * one. It never appears in the remote command line or in the app's logs.
 */
class OpenCodeServerProcess(
    private val ssh: SshClient,
    private val sshSession: Session,
    private val workspace: String,
    private val sink: AgentEventSink,
    private val agentSessionId: String,
    private val binaryPath: String? = null,
    private val loginPath: String? = null,
    /**
     * Use the VPN-safe packet/window bounds for the loopback forward. False on
     * Wi-Fi, where the path has the headroom and the normal packets are faster.
     */
    private val vpnSafe: Boolean = true,
    private val onServerClosed: (() -> Unit)? = null,
) {
    companion object {
        private const val TAG = "OpenCodeServer"
        private const val READY_TIMEOUT_MS = 25_000L
        private const val READY_POLL_MS = 500L
        private const val ALIVE_POLL_MS = 5_000L
        private const val ATTEMPTS = 3
        /** `opencode server listening on http://127.0.0.1:PORT`. */
        private val LISTENING_PORT = Regex("""127\.0\.0\.1:(\d{1,5})""")
    }

    class Handle internal constructor(
        val baseUrl: String,
        val password: String,
        val remotePort: Int,
        private val forward: LocalPortForward,
        /** Local loopback token required by the forward; see LocalPortForward. */
        val localAuthToken: String,
        /** Null for a server the app did not start: there is no screen to watch or kill. */
        private val screen: AgentScreenChannel?,
        /** False when this handle merely observes another session's server screen. */
        private val ownsScreen: Boolean,
        private val closing: AtomicBoolean,
        /** True when this handle re-attached to a server that was already running. */
        val resumed: Boolean = false,
    ) : AutoCloseable {
        private val terminated = AtomicBoolean(false)

        /** The server is one ScreenLink owns (started or re-attached). */
        val owned: Boolean get() = ownsScreen && screen != null

        private var watcher: Thread? = null

        /**
         * Notice the detached server dying while the app is attached. The HTTP
         * and SSE layers usually see this first; this is the backstop for a
         * server that exits without ever serving a byte. External servers have
         * no screen to watch, so the HTTP layer is the only signal.
         */
        fun watchAlive() {
            val watched = screen ?: return
            if (watcher != null) return
            watcher = Thread({
                while (!closing.get() && !Thread.currentThread().isInterrupted()) {
                    try {
                        Thread.sleep(ALIVE_POLL_MS)
                    } catch (e: InterruptedException) {
                        break
                    }
                    if (closing.get()) break
                    val alive = try {
                        watched.isAlive()
                    } catch (e: Exception) {
                        // A broken transport is the runner's problem, not the
                        // server's; stop watching rather than end the session.
                        break
                    }
                    if (!alive) {
                        if (!closing.get()) onServerClosedCallback?.invoke()
                        break
                    }
                }
            }, "screenlink-opencode-watch").apply { isDaemon = true }
            watcher?.start()
        }

        /** Set by the owner when the server process itself goes away. */
        var onServerClosedCallback: (() -> Unit)? = null

        /** Stop forwarding only. The server keeps running for the next attach. */
        override fun close() {
            if (!closing.compareAndSet(false, true)) return
            watcher?.interrupt()
            watcher = null
            runCatching { forward.close() }
        }

        /**
         * The user ended the session: stop the server, remove the forward and
         * clean the directory. The forward is removed here as well as in [close]
         * because setting [closing] makes the later close() a no-op, and a leaked
         * forward keeps a local port bound to a dead remote port. An external
         * server is only detached from: killing it would stop a process the
         * user started and still wants.
         */
        fun terminateRemote() {
            // Idempotent: delete + service stop can both call this.
            if (!terminated.compareAndSet(false, true)) return
            closing.set(true)
            watcher?.interrupt()
            watcher = null
            runCatching { forward.close() }
            // Never kill a screen this handle only observes: attachExisting()
            // attaches to an owner session's server (or to a parent's server for
            // a sub-agent child), and deleting the attached row must not stop a
            // server another session still uses.
            if (ownsScreen) screen?.kill()
        }
    }

    suspend fun start(): Handle = withContext(Dispatchers.IO) {
        var last: Throwable? = null
        repeat(ATTEMPTS) { attempt ->
            try {
                return@withContext startOnce()
            } catch (e: CancellationException) {
                // Stopping the session must cancel startup, not retry it three
                // times while the foreground service is already shutting down.
                throw e
            } catch (e: Exception) {
                last = e
                Log.w(TAG, "OpenCode server attempt ${attempt + 1} failed", e)
                sink.offer(
                    AgentEvent.Status(
                        text = "OpenCode server did not start (attempt ${attempt + 1}/$ATTEMPTS)",
                        kind = AgentStatusKind.OPENCODE_SERVER_ATTEMPT,
                        arg1 = (attempt + 1).toString(),
                        arg2 = ATTEMPTS.toString(),
                    )
                )
            }
        }
        throw AgentException(
            "Could not start OpenCode server: ${last?.message ?: "unknown error"}",
            last,
        )
    }

    private suspend fun startOnce(): Handle {
        val screen = AgentScreenChannel(ssh, sshSession, agentSessionId)
        val closing = AtomicBoolean(false)
        var forward: LocalPortForward? = null
        var resuming = false
        try {
            // Unknown probe result must not be read as "fresh start": killing a
            // live server on an inconclusive probe loses its turn and approvals.
            resuming = runCatching { screen.isAlive() }.getOrDefault(true)
            val port: Int
            val password: String
            if (resuming) {
                port = screen.readFile("port")?.trim()?.toIntOrNull()
                    ?: throw AgentException(
                        "The OpenCode server that is still running did not record its port"
                    )
                password = storedPassword(screen)
                    ?: throw AgentException(
                        "The OpenCode server that is still running did not record its password"
                    )
                Log.i(TAG, "Re-attaching to the OpenCode server on remote port $port")
            } else {
                val requestedPort = randomPort()
                val secret = randomSecret()
                if (!screen.writeFile("env", envContents(secret))) {
                    throw AgentException("Could not write the OpenCode server secret")
                }
                if (!screen.writeFile("port", "$requestedPort\n")) {
                    throw AgentException("Could not record the OpenCode server port")
                }
                screen.startDetached(
                    AgentCommandBuilder.openCodeServeScript(
                        workspace = workspace,
                        port = requestedPort,
                        // Already shell-quoted and $HOME-expanding: the script
                        // runs in its own /bin/sh.
                        envFile = AgentCommandBuilder.agentFileExpression(agentSessionId, "env"),
                        binaryPath = binaryPath,
                        loginPath = loginPath,
                    )
                )
                val ready = awaitListening(screen, secret, requestedPort)
                port = ready.port
                password = ready.password
                // A build that prints its own password instead of honoring the
                // environment secret must have that value persisted: the next
                // re-attach authenticates from the env file, and the secret we
                // generated would answer 401 forever.
                if (ready.password != secret) {
                    if (!screen.writeFile("env", envContents(ready.password))) {
                        throw AgentException("Could not persist the OpenCode server password")
                    }
                }
                if (ready.port != requestedPort) {
                    if (!screen.writeFile("port", "${ready.port}\n")) {
                        throw AgentException("Could not persist the OpenCode server port")
                    }
                }
            }
            // Not JSch's setPortForwardingL: that channel advertises a 16 KiB
            // max packet, and the server's 1.4 KiB TCP segments are exactly what
            // a mobile VPN path drops. LocalPortForward advertises a packet size
            // that survives the tunnel.
            val started = LocalPortForward(sshSession, "127.0.0.1", port, vpnSafe)
            forward = started
            val handle = Handle(
                baseUrl = "http://127.0.0.1:${started.localPort}",
                password = password,
                remotePort = port,
                forward = started,
                localAuthToken = started.authToken,
                screen = screen,
                ownsScreen = true,
                closing = closing,
                resumed = resuming,
            )
            handle.onServerClosedCallback = { onServerClosed?.invoke() }
            handle.watchAlive()
            return handle
        } catch (e: Exception) {
            closing.set(true)
            forward?.let { runCatching { it.close() } }
            // A server this attempt started and could not make usable must not
            // stay listening with no owner. A server we merely re-attached to is
            // left alone: one failed SSH exec during a reconnect says nothing
            // about the server, and killing it would throw away the session.
            if (!resuming) runCatching { screen.kill() }
            throw e
        }
    }

    /**
     * Forward an already-running server instead of starting one. [password]
     * is the owner's recorded secret for an app-owned server, or empty for a
     * passwordless external one; a password-protected external server answers
     * 401 to the caller's probes and the connect fails with that diagnosis.
     * [ownerSessionId] is the local session whose screen owns the server, or
     * null for a server the user started by hand.
     */
    suspend fun attachExisting(
        remotePort: Int,
        password: String,
        ownerSessionId: String?,
    ): Handle = withContext(Dispatchers.IO) {
        val screen = ownerSessionId?.let { AgentScreenChannel(ssh, sshSession, it) }
        val started = LocalPortForward(sshSession, "127.0.0.1", remotePort, vpnSafe)
        val handle = Handle(
            baseUrl = "http://127.0.0.1:${started.localPort}",
            password = password,
            remotePort = remotePort,
            forward = started,
            localAuthToken = started.authToken,
            screen = screen,
            // The owner started this server; an attached session only borrows
            // the port forward and must never kill the owner's screen on delete.
            ownsScreen = false,
            closing = AtomicBoolean(false),
            resumed = true,
        )
        handle.onServerClosedCallback = { onServerClosed?.invoke() }
        handle.watchAlive()
        handle
    }

    private data class Listening(val password: String, val port: Int)

    /**
     * Wait for the detached server's "server listening on" line.
     *
     * Some builds do not honor the environment secret and print a generated
     * password instead; that value is what the client must use, so it is returned
     * here. The line also names the port the server actually bound, which is
     * preferred over the one we asked for: forwarding the requested port when the
     * server chose another one would point at nothing.
     */
    private suspend fun awaitListening(
        screen: AgentScreenChannel,
        secret: String,
        requestedPort: Int,
    ): Listening {
        val deadline = System.currentTimeMillis() + READY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val tail = runCatching { screen.outputTail() }.getOrNull().orEmpty()
            if (tail.contains("server listening on", ignoreCase = true)) {
                val listeningPort = LISTENING_PORT.find(tail)?.groupValues?.get(1)?.toIntOrNull()
                return Listening(
                    password = passwordFromLog(tail) ?: secret,
                    port = listeningPort?.takeIf { it in 1..65535 } ?: requestedPort,
                )
            }
            if (!screen.isAlive()) {
                // The tail is the only explanation for a server that died at
                // once, but it can carry the server's own password line, so it is
                // redacted before it reaches an exception (and from there the log
                // and the persisted lastError).
                val detail = redact(tail, secret).trim().takeIf { it.isNotBlank() }
                throw AgentException(
                    "OpenCode server closed before listening" +
                        detail?.let { ": ${it.take(1_000)}" }.orEmpty()
                )
            }
            delay(READY_POLL_MS)
        }
        throw AgentException("OpenCode server did not listen within ${READY_TIMEOUT_MS / 1000}s")
    }

    private fun storedPassword(screen: AgentScreenChannel): String? =
        screen.readFile("env")?.lineSequence()
            ?.firstOrNull { it.startsWith("OPENCODE_PASSWORD=") }
            ?.removePrefix("OPENCODE_PASSWORD=")
            ?.trim()
            ?.takeIf { it.isNotBlank() }

    /**
     * The password a build prints when it ignores the environment secret. Both
     * `server password: X` and `server password X` spellings are accepted, since
     * the separator is not part of any contract.
     */
    private fun passwordFromLog(tail: String): String? =
        AgentSanitizer.clean(
            tail.lineSequence()
                .firstOrNull { it.contains("server password", ignoreCase = true) }
                ?.substringAfter("server password", "")
                ?.trim()
                ?.trimStart(':', '=')
                ?.trim()
                .orEmpty()
        ).takeIf { it.isNotBlank() }

    /** Remove a known secret from remote output before it can be logged or persisted. */
    private fun redact(text: String, vararg secrets: String): String =
        secrets.filter { it.isNotBlank() }
            .fold(text) { acc, secret -> acc.replace(secret, "***") }

    private fun envContents(secret: String): String =
        "OPENCODE_PASSWORD=$secret\nOPENCODE_SERVER_PASSWORD=$secret\n"

    private fun randomSecret(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun randomPort(): Int = SecureRandom().nextInt(40_000) + 20_000
}
