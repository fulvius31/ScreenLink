package com.sangiorgisrl.screenlink.agent

import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.ssh.SshClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Probes a remote host for the three supported harnesses without opening a
 * terminal. Detection is best-effort: a missing binary, a non-login shell, or an
 * older CLI must produce an actionable status, not a failed screen.
 *
 * The login PATH is captured once per session, then every harness is resolved
 * and probed against that PATH. This is what makes a zsh account work: a bare
 * `sh -lc` probe would not see a binary installed into a `.zshrc` PATH.
 */
class AgentDetector(private val ssh: SshClient) {

    suspend fun detect(session: Session): Map<AgentHarness, AgentAvailability> =
        withContext(Dispatchers.IO) {
            val loginPath = AgentRemoteEnvironment.loginPath(ssh, session)
            coroutineScope {
                AgentHarness.entries.map { harness ->
                    async { harness to probe(session, harness, loginPath) }
                }.associate { it.await() }
            }
        }

    private fun probe(
        session: Session,
        harness: AgentHarness,
        loginPath: String,
    ): AgentAvailability {
        val binaryPath = AgentBinaryResolver.resolve(ssh, session, harness, loginPath)
        if (binaryPath == null) {
            return AgentAvailability(
                harness = harness,
                installed = false,
                detail = "not found on the remote login PATH",
            )
        }
        val versionResult = runCatching {
            ssh.exec(
                session,
                AgentCommandBuilder.versionCommand(harness, binaryPath, loginPath),
                timeoutMs = 10_000,
            )
        }.getOrNull()
        if (versionResult == null) {
            return AgentAvailability(harness, installed = false, detail = "probe failed")
        }
        val installed = versionResult.exitStatus == 0
        if (!installed) {
            return AgentAvailability(
                harness = harness,
                installed = false,
                detail = versionResult.stderr.ifBlank { versionResult.stdout }
                    .takeIf { it.isNotBlank() },
            )
        }
        val version = AgentVersionParser.parse(
            harness,
            versionResult.stdout.ifBlank { versionResult.stderr },
        )
        val auth = when (harness) {
            AgentHarness.CLAUDE -> claudeAuth(session, binaryPath, loginPath)
            AgentHarness.CODEX -> codexAuth(session, binaryPath, loginPath)
            AgentHarness.ANTIGRAVITY -> agyAuth(session, binaryPath, loginPath)
            AgentHarness.OPENCODE -> null
        }
        val serverSupported = if (harness == AgentHarness.OPENCODE) {
            runCatching {
                ssh.exec(
                    session,
                    AgentCommandBuilder.openCodeServeHelpCommand(binaryPath, loginPath),
                    timeoutMs = 10_000,
                )
            }.getOrNull()?.exitStatus == 0
        } else {
            false
        }
        return AgentAvailability(
            harness = harness,
            installed = true,
            version = version,
            authenticated = auth,
            serverSupported = serverSupported,
        )
    }

    private fun claudeAuth(session: Session, binaryPath: String, loginPath: String): Boolean? {
        val result = runCatching {
            ssh.exec(
                session,
                AgentCommandBuilder.claudeAuthCommand(binaryPath, loginPath),
                timeoutMs = 10_000,
            )
        }.getOrNull() ?: return null
        if (result.exitStatus != 0) {
            val detail = (result.stderr + "\n" + result.stdout).lowercase()
            // An older CLI without `auth status` is not the same as a signed-out
            // CLI. Let the user start it and surface the real failure instead of
            // blocking on a probe this version does not implement.
            return if (detail.contains("unknown command") ||
                detail.contains("not found") ||
                detail.contains("unrecognized")
            ) {
                null
            } else {
                false
            }
        }
        val method = runCatching {
            JSONObject(result.stdout).optString("authMethod")
        }.getOrNull()
        return when {
            method == null -> null
            method.isBlank() || method == "none" -> false
            else -> true
        }
    }

    private fun codexAuth(session: Session, binaryPath: String, loginPath: String): Boolean? {
        val result = runCatching {
            ssh.exec(
                session,
                AgentCommandBuilder.codexLoginStatusCommand(binaryPath, loginPath),
                timeoutMs = 10_000,
            )
        }.getOrNull() ?: return null
        if (result.exitStatus == 0) return true
        val detail = (result.stderr + "\n" + result.stdout).lowercase()
        return if (detail.contains("unknown command") || detail.contains("not found")) null else false
    }

    private fun agyAuth(session: Session, binaryPath: String, loginPath: String): Boolean? {
        // `agy usage` prints the account quota only when signed in, and
        // makes no model call - the cheap version of a headless probe.
        val result = runCatching {
            ssh.exec(
                session,
                AgentCommandBuilder.agyUsageCommand(binaryPath, loginPath),
                timeoutMs = 10_000,
            )
        }.getOrNull() ?: return null
        if (result.exitStatus == 0) return true
        val detail = (result.stderr + "\n" + result.stdout).lowercase()
        return if (detail.contains("unknown command") || detail.contains("not found")) null else false
    }
}
