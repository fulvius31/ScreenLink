package com.sangiorgisrl.screenlink.agent

import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.ssh.SshClient
import java.util.Collections
import java.util.WeakHashMap

/**
 * The PATH built by the remote account's own login shell, captured once per
 * SSH session.
 *
 * sshd runs exec commands with the account's shell, but a non-interactive
 * `sh -lc` does not read `.zshrc`, so npm/nvm/OpenCode installs that only exist
 * in the user's interactive PATH look "not installed". This object asks
 * `$SHELL -l -i -c` once, sanitizes the answer, and reuses it for every binary
 * probe and launch on that session.
 *
 * The cache is keyed weakly by the JSch session, so a disconnected session
 * cannot pin a stale PATH for the life of the app.
 */
internal object AgentRemoteEnvironment {

    private val cache = Collections.synchronizedMap(WeakHashMap<Session, String>())
    private val locks = Collections.synchronizedMap(WeakHashMap<Session, Any>())

    /**
     * Return the sanitized login PATH for [session], or an empty string when
     * neither the user's shell nor the `sh -lc` fallback can provide one.
     * Callers still get the builder's common install directories.
     */
    fun loginPath(ssh: SshClient, session: Session): String {
        cache[session]?.let { return it }
        val lock = synchronized(locks) { locks.getOrPut(session) { Any() } }
        synchronized(lock) {
            cache[session]?.let { return it }
            val captured = capture(ssh, session)
            cache[session] = captured
            return captured
        }
    }

    private fun capture(ssh: SshClient, session: Session): String {
        val primary = runCatching {
            ssh.exec(session, AgentCommandBuilder.loginPathCommand(), timeoutMs = 15_000)
        }.getOrNull()
        if (primary?.exitStatus == 0) {
            AgentCommandBuilder.parseLoginPath(primary.stdout)
                .takeIf { it.isNotBlank() }
                ?.let { return it }
        }
        val fallback = runCatching {
            ssh.exec(session, AgentCommandBuilder.shLoginPathCommand(), timeoutMs = 15_000)
        }.getOrNull()
        return fallback
            ?.takeIf { it.exitStatus == 0 }
            ?.let { AgentCommandBuilder.parseLoginPath(it.stdout) }
            .orEmpty()
    }
}
