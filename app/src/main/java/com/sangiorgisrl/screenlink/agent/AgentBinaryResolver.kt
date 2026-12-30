package com.sangiorgisrl.screenlink.agent

import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.ssh.SshClient

/** A resolved harness plus the login PATH its launch and probes should use. */
internal data class ResolvedHarness(
    val binaryPath: String?,
    val loginPath: String,
)

/**
 * Resolve the harness binary using the PATH captured from the remote login
 * shell. Detection already asks that shell for its PATH, so using the same
 * value at launch avoids the common "installed but not on the app's safe PATH"
 * failure for npm/nvm/Homebrew/OpenCode installs.
 */
internal object AgentBinaryResolver {

    fun resolve(ssh: SshClient, session: Session, harness: AgentHarness): ResolvedHarness {
        val loginPath = AgentRemoteEnvironment.loginPath(ssh, session)
        return ResolvedHarness(
            binaryPath = resolve(ssh, session, harness, loginPath),
            loginPath = loginPath,
        )
    }

    fun resolveOrThrow(ssh: SshClient, session: Session, harness: AgentHarness): ResolvedHarness {
        val resolved = resolve(ssh, session, harness)
        if (resolved.binaryPath == null) {
            throw AgentException(
                "${harness.binary} was not found on the remote login PATH. " +
                    "Install it and sign in on the server, then reconnect."
            )
        }
        return resolved
    }

    fun resolve(
        ssh: SshClient,
        session: Session,
        harness: AgentHarness,
        loginPath: String,
    ): String? {
        val result = runCatching {
            ssh.exec(
                session,
                AgentCommandBuilder.resolveBinaryCommand(harness, loginPath),
                timeoutMs = 10_000,
            )
        }.getOrNull() ?: return null
        if (result.exitStatus != 0) return null
        return AgentCommandBuilder.parseResolvedBinary(result.stdout)
    }
}
