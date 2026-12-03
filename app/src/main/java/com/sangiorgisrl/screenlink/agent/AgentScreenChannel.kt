package com.sangiorgisrl.screenlink.agent

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.ssh.SshClient

/**
 * Owns one detached harness process on the remote host.
 *
 * A harness must outlive the SSH connection: losing signal on a phone cannot
 * throw away a turn that has been running for twenty minutes. The process runs
 * inside a detached GNU Screen session and talks through two named pipes, so
 * closing the app's channel only removes one reader/writer from those pipes.
 * [attach] can then be called again, on a new SSH connection, and the same
 * process keeps streaming where it stopped.
 *
 * The distinction the callers have to respect:
 *  - [attach]/closing that channel = detach. The harness keeps running.
 *  - [kill] = the user ended the session. The harness is terminated.
 */
class AgentScreenChannel(
    private val ssh: SshClient,
    private val sshSession: Session,
    private val agentSessionId: String,
) {

    /** Whether GNU Screen is installed; a harness must not run unscreened. */
    fun screenIsAvailable(): Boolean =
        run("screenAvailableCommand") { AgentCommandBuilder.screenAvailableCommand() }
            .contains("SCREEN_OK")

    /**
     * Whether a detached session for this agent session is already running.
     *
     * `ALIVE`/`DEAD` are the only answers the probe is allowed to give. A probe
     * that times out (a slow host, a dropped packet) prints neither, and reading
     * that as DEAD would make the caller start a *second* harness after wiping the
     * live one's pipes. Unknown therefore throws, so connect fails with a clear
     * message instead of destroying a running session.
     */
    fun isAlive(): Boolean {
        val output = run("screenStatusCommand") {
            AgentCommandBuilder.screenStatusCommand(agentSessionId)
        }
        return when {
            output.contains("ALIVE") -> true
            output.contains("DEAD") -> false
            else -> throw AgentException(
                "Could not determine whether the detached session is alive; " +
                    "check the connection and retry"
            )
        }
    }

    /**
     * Launch [innerScript] detached. Throws when Screen is missing or the remote
     * refused to start it, with the harness's own output when there is any.
     */
    fun start(innerScript: String) {
        if (!screenIsAvailable()) {
            throw AgentException(
                "GNU Screen is not installed on this host, so the harness cannot be " +
                    "started in a way that survives a disconnect. Install screen (or " +
                    "tmux is not used by this app) and reconnect."
            )
        }
        val result = ssh.exec(
            sshSession,
            AgentCommandBuilder.startScreenSession(agentSessionId, innerScript),
            15_000,
        )
        if (result.exitStatus != 0) {
            // The script creates the pipe directory and both holders before it
            // starts Screen. A failed launch must not leave those behind.
            kill()
            val detail = (result.stderr.ifBlank { result.stdout }).trim().take(1_000)
            throw AgentException(
                "Could not start the detached harness session" +
                    if (detail.isBlank()) "" else ": $detail"
            )
        }
    }

    /**
     * Open the channel that carries the harness's stdio. The returned channel is
     * the caller's to wrap, read and close; closing it detaches and leaves the
     * harness running.
     */
    fun attach(): ChannelExec =
        ssh.openExecChannel(
            sshSession,
            AgentCommandBuilder.attachPipes(agentSessionId),
            pty = false,
        )

    /** Terminate the detached harness, its pipe holders and its pipe directory. */
    fun kill() {
        runCatching {
            ssh.exec(sshSession, AgentCommandBuilder.killScreenSession(agentSessionId), 10_000)
        }
    }

    /** Recent harness stderr, used to explain a process that died at once. */
    fun logTail(): String =
        run("agentLogTail") { AgentCommandBuilder.agentLogTail(agentSessionId) }.trim()

    /**
     * Launch a detached process that needs no stdio pipes (the OpenCode HTTP
     * server). Reuses the same kill/status bookkeeping as [start].
     */
    fun startDetached(innerScript: String) {
        if (!screenIsAvailable()) {
            throw AgentException(
                "GNU Screen is not installed on this host, so the OpenCode server " +
                    "cannot be started in a way that survives a disconnect."
            )
        }
        val result = ssh.exec(
            sshSession,
            AgentCommandBuilder.startScreenProcess(agentSessionId, innerScript),
            15_000,
        )
        if (result.exitStatus != 0) {
            val detail = (result.stderr.ifBlank { result.stdout }).trim().take(1_000)
            throw AgentException(
                "Could not start the detached OpenCode server" +
                    if (detail.isBlank()) "" else ": $detail"
            )
        }
    }

    /** Recent harness stdout and stderr, used to explain a process that died. */
    fun outputTail(): String =
        run("agentOutputTail") { AgentCommandBuilder.agentOutputTail(agentSessionId) }.trim()

    /** Read one small file the detached process wrote (port, env). */
    fun readFile(name: String): String? =
        run("readAgentFile") { AgentCommandBuilder.readAgentFile(agentSessionId, name) }
            .trim().takeIf { it.isNotBlank() }

    /**
     * Read a Codex profile file from the host. Null means the profile does not
     * exist there (the adapter reports that as a setup error, not a transport one).
     */
    fun readCodexProfile(profile: String): String? {
        val result = ssh.exec(
            sshSession,
            AgentCommandBuilder.readCodexProfileCommand(profile),
            10_000,
        )
        return if (result.exitStatus == 0) result.stdout else null
    }

    /** Write one small file into the session directory; returns false on failure. */
    fun writeFile(name: String, contents: String): Boolean = try {
        val result = ssh.execWithInput(
            sshSession,
            AgentCommandBuilder.writeAgentFileCommand(agentSessionId, name),
            contents.toByteArray(Charsets.UTF_8),
            timeoutMs = 10_000,
        )
        result.exitStatus == 0
    } catch (e: Exception) {
        false
    }

    private fun run(label: String, command: () -> String): String = try {
        ssh.exec(sshSession, command(), 10_000).stdout
    } catch (e: Exception) {
        throw AgentException("Could not run the $label check: ${e.message ?: "transport error"}")
    }
}
