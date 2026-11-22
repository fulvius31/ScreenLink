package com.sangiorgisrl.screenlink.agent

import android.util.Log
import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.ssh.SshClient
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Starts a private OpenCode HTTP server over one SSH exec channel, forwards its
 * loopback port to Android, and owns the lifecycle of both.
 *
 * The server password is written to a 0600 remote temp file over stdin, sourced
 * by the server command, then removed when the session closes. It never appears
 * in the remote process command line or in the app's logs.
 */
class OpenCodeServerProcess(
    private val ssh: SshClient,
    private val sshSession: Session,
    private val workspace: String,
    private val sink: AgentEventSink,
    private val binaryPath: String? = null,
    private val onServerClosed: (() -> Unit)? = null,
) {
    companion object {
        private const val TAG = "OpenCodeServer"
        private const val READY_TIMEOUT_MS = 25_000L
        private const val PASSWORD_GRACE_MS = 750L
        private const val ATTEMPTS = 3
    }

    class Handle internal constructor(
        val baseUrl: String,
        val password: String,
        val remotePort: Int,
        private val localPort: Int,
        private val ssh: SshClient,
        private val sshSession: Session,
        private val server: SshLineChannel,
        private val envFile: String,
        private val pidFile: String,
        private val closing: AtomicBoolean,
    ) : AutoCloseable {
        override fun close() {
            if (!closing.compareAndSet(false, true)) return
            // Disconnect the protocol channel first, then terminate the
            // supervising shell's child by pid. OpenSSH does not reliably
            // deliver SIGHUP to a remote child when an exec channel closes, so
            // relying on the channel alone would leave the private HTTP server
            // listening after a disconnect.
            runCatching { server.close() }
            runCatching { sshSession.delPortForwardingL(localPort) }
            runCatching { ssh.exec(sshSession, AgentCommandBuilder.killPidFile(pidFile), 10_000) }
            runCatching { ssh.exec(sshSession, AgentCommandBuilder.deleteFile(envFile), 10_000) }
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
        val secret = randomSecret()
        val envFile = "/tmp/screenlink-opencode-${UUID.randomUUID()}.env"
        val pidFile = "/tmp/screenlink-opencode-${UUID.randomUUID()}.pid"
        val closing = AtomicBoolean(false)
        var server: SshLineChannel? = null
        var localPort: Int? = null
        try {
            val write = ssh.execWithInput(
                sshSession,
                AgentCommandBuilder.writeEnvFile(envFile),
                (
                    "OPENCODE_PASSWORD=$secret\n" +
                        "OPENCODE_SERVER_PASSWORD=$secret\n"
                    ).toByteArray(Charsets.UTF_8),
                timeoutMs = 10_000,
            )
            if (write.exitStatus != 0) {
                throw AgentException(
                    "Could not write the OpenCode server secret: ${write.stderr.ifBlank { write.stdout }}"
                )
            }
            val port = randomPort()
            val exec = ssh.openExecChannel(
                sshSession,
                AgentCommandBuilder.openCodeServer(workspace, port, envFile, pidFile, binaryPath),
                pty = false,
            )
            val lineChannel = SshLineChannel(exec)
            server = lineChannel
            val ready = CompletableDeferred<Unit>()
            var processReady = false
            // Some OpenCode builds generate a password when the environment is
            // not recognized and print it on the line immediately after the
            // listening line. Keep the value in a deferred so startup cannot read
            // the fallback secret before that line has been processed.
            val generatedPassword = CompletableDeferred<String>()
            lineChannel.startReader(
                onLine = { line ->
                    when {
                        line.contains("server listening on", ignoreCase = true) -> {
                            if (!ready.isCompleted) ready.complete(Unit)
                        }
                        line.contains("server password ", ignoreCase = true) -> {
                            val candidate = AgentSanitizer.clean(
                                line.substringAfter("server password ").trim()
                            ).takeIf { it.isNotBlank() }
                            if (candidate != null && !generatedPassword.isCompleted) {
                                generatedPassword.complete(candidate)
                            }
                        }
                        line.contains("error", ignoreCase = true) ||
                            line.contains("fatal", ignoreCase = true) -> {
                            Log.w(TAG, "OpenCode server: ${line.take(500)}")
                        }
                    }
                },
                onError = { message ->
                    if (!ready.isCompleted) ready.completeExceptionally(AgentException(message))
                },
                onClosed = {
                    if (!closing.get()) {
                        if (!ready.isCompleted) {
                            ready.completeExceptionally(
                                AgentException(
                                    "OpenCode server closed before listening" +
                                        lineChannel.stderrTail().takeIf { it.isNotBlank() }
                                            ?.let { ": ${it.take(1_000)}" }.orEmpty()
                                )
                            )
                        } else if (processReady) {
                            // The SSE stream is the primary output path, but a
                            // server process that exits after readiness should end
                            // the session immediately rather than waiting for a
                            // forwarded TCP connection to notice.
                            onServerClosed?.invoke()
                        }
                    }
                },
            )
            val started = withTimeoutOrNull(READY_TIMEOUT_MS) { ready.await() }
            if (started == null) {
                throw AgentException("OpenCode server did not listen within ${READY_TIMEOUT_MS / 1000}s")
            }
            // Current builds do not print a password when the environment was
            // honored. Give an older/generated-password build a brief chance to
            // emit it before choosing the env-file secret.
            val printedPassword = withTimeoutOrNull(PASSWORD_GRACE_MS) { generatedPassword.await() }
            localPort = sshSession.setPortForwardingL(0, "127.0.0.1", port)
            processReady = true
            return Handle(
                baseUrl = "http://127.0.0.1:$localPort",
                password = printedPassword ?: secret,
                remotePort = port,
                localPort = localPort,
                ssh = ssh,
                sshSession = sshSession,
                server = lineChannel,
                envFile = envFile,
                pidFile = pidFile,
                closing = closing,
            )
        } catch (e: Exception) {
            closing.set(true)
            runCatching { server?.close() }
            localPort?.let { runCatching { sshSession.delPortForwardingL(it) } }
            runCatching {
                ssh.exec(sshSession, AgentCommandBuilder.killPidFile(pidFile), 10_000)
            }
            runCatching {
                ssh.exec(sshSession, AgentCommandBuilder.deleteFile(envFile), 10_000)
            }
            throw e
        }
    }

    private fun randomSecret(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun randomPort(): Int = SecureRandom().nextInt(40_000) + 20_000
}
