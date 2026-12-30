package com.sangiorgisrl.screenlink.agent

import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.ssh.SshClient

/** Creates the right protocol adapter for a persisted harness tag. */
class AgentAdapterFactory(private val ssh: SshClient) {
    fun create(
        sshSession: Session,
        agent: AgentSession,
        sink: AgentEventSink,
        /**
         * Use the VPN-safe packet/window bounds for the OpenCode loopback forward.
         * False on Wi-Fi, where the path has the headroom and the normal packets are
         * faster. Other harnesses do not use a port-forward and ignore it.
         */
        vpnSafe: Boolean = true,
    ): AgentAdapter = when (agent.harness) {
        AgentHarness.CODEX -> CodexAppServerAdapter(ssh, sshSession, agent, sink)
        AgentHarness.CLAUDE -> ClaudeStreamJsonAdapter(ssh, sshSession, agent, sink)
        AgentHarness.OPENCODE -> OpenCodeAdapter(ssh, sshSession, agent, sink, vpnSafe)
        AgentHarness.ANTIGRAVITY -> AgyStreamJsonAdapter(ssh, sshSession, agent, sink)
    }
}
