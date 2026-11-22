package com.sangiorgisrl.screenlink.agent

import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.ssh.SshClient

/** Creates the right protocol adapter for a persisted harness tag. */
class AgentAdapterFactory(private val ssh: SshClient) {
    fun create(
        sshSession: Session,
        agent: AgentSession,
        sink: AgentEventSink,
    ): AgentAdapter = when (agent.harness) {
        AgentHarness.CODEX -> CodexAppServerAdapter(ssh, sshSession, agent, sink)
        AgentHarness.CLAUDE -> ClaudeStreamJsonAdapter(ssh, sshSession, agent, sink)
        AgentHarness.OPENCODE -> OpenCodeAdapter(ssh, sshSession, agent, sink)
    }
}
