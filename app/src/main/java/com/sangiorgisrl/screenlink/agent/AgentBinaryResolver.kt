package com.sangiorgisrl.screenlink.agent

import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.ssh.SshClient

/**
 * Resolve the harness binary through the remote login shell. Detection already
 * uses that shell, so using its absolute result at launch avoids the common
 * "installed but not on the app's safe PATH" failure for npm/nvm/homebrew
 * installs. Resolution is best-effort; a bare binary name remains the fallback.
 */
internal object AgentBinaryResolver {
    fun resolve(ssh: SshClient, session: Session, harness: AgentHarness): String? {
        val result = runCatching {
            ssh.exec(session, AgentCommandBuilder.resolveBinaryCommand(harness), timeoutMs = 10_000)
        }.getOrNull() ?: return null
        if (result.exitStatus != 0) return null
        // A login profile may print a banner before or after command -v. The
        // resolver's own output is the absolute path, so take the first absolute
        // line rather than assuming it is the last one.
        val path = result.stdout.lineSequence()
            .map { it.trim() }
            .firstOrNull { AgentCommandBuilder.isSafeBinaryPath(it) }
            ?: return null
        return path
    }
}
