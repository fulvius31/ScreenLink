package com.sangiorgisrl.screenlink.agent

import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.ssh.SshClient
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Opt-in smoke tests against the real Codex and Claude Code CLIs.
 *
 * These intentionally accept an authentication failure: the point is to prove
 * that the production command shape, SSH exec transport and stream protocol
 * reach the real harness and produce a terminal result. A machine without a
 * signed-in provider still exercises the full wire path. Start a real-PATH
 * loopback sshd with `tools/e2e/run-local-e2e.sh --real` or point the variables
 * below at an existing test server.
 */
class AgentHarnessRealSmokeTest {

    companion object {
        private val sshKeyPath = System.getenv("SCREENLINK_E2E_SSH_KEY")
        private val sshHost = System.getenv("SCREENLINK_E2E_SSH_HOST") ?: "127.0.0.1"
        private val realPort = System.getenv("SCREENLINK_E2E_REAL_SSH_PORT")?.toIntOrNull()
        // No personal defaults here: this file is published. The account and the remote
        // workspace come from the environment (tools/e2e/run-local-e2e.sh exports both)
        // or, for a manual run, from the machine executing the test.
        private val sshUser = System.getenv("SCREENLINK_E2E_SSH_USER")
            ?: System.getProperty("user.name")
        private val workspace = System.getenv("SCREENLINK_E2E_WORKSPACE")
            ?: System.getProperty("user.dir")
    }

    @BeforeEach
    fun requireRealHarnessServer() {
        Assumptions.assumeTrue(
            !sshKeyPath.isNullOrBlank() && realPort != null,
            "SCREENLINK_E2E_REAL_SSH_PORT and SCREENLINK_E2E_SSH_KEY are required for real CLI smoke tests",
        )
        Assumptions.assumeTrue(
            portIsOpen(),
            "No real-harness SSH server listening on $sshHost:$realPort",
        )
    }

    @Test
    fun `real Codex app-server starts a thread over SSH`(): Unit = runBlocking {
        val events = CopyOnWriteArrayList<AgentEvent>()
        val ssh = SshClient()
        val session = connectSession()
        val adapter = CodexAppServerAdapter(
            ssh,
            session,
            agent(AgentHarness.CODEX),
            AgentEventSink(capacity = 1024, tag = "real-codex-e2e"),
        )
        val collector = launch {
            adapter.events.collect { events += it }
        }
        try {
            withTimeout(60_000) {
                adapter.connect()
                val started = awaitEvent(events, "real Codex session start") {
                    it is AgentEvent.SessionStarted && it.remoteSessionId.isNotBlank()
                } as AgentEvent.SessionStarted
                assertTrue(started.remoteSessionId.isNotBlank())
            }
        } finally {
            // The harness runs in a detached Screen session, so close() alone
            // leaves it running on the host. Delete it the way the app does.
            runCatching { adapter.terminateRemote() }
            adapter.close()
            collector.cancel()
            session.disconnect()
        }
    }

    @Test
    fun `real Claude stream-json reaches a terminal result`(): Unit = runBlocking {
        val events = CopyOnWriteArrayList<AgentEvent>()
        val ssh = SshClient()
        val session = connectSession()
        val adapter = ClaudeStreamJsonAdapter(
            ssh,
            session,
            agent(AgentHarness.CLAUDE),
            AgentEventSink(capacity = 1024, tag = "real-claude-e2e"),
        )
        val collector = launch {
            adapter.events.collect { events += it }
        }
        try {
            withTimeout(180_000) {
                adapter.connect()
                adapter.sendPrompt("hello")
                awaitEvent(events, "real Claude session start") {
                    it is AgentEvent.SessionStarted && it.remoteSessionId.isNotBlank()
                }
                val finished = awaitEvent(
                    events,
                    "real Claude terminal result",
                    timeoutMs = 120_000,
                ) {
                    it is AgentEvent.TurnFinished
                } as AgentEvent.TurnFinished
                assertTrue(finished.status.isNotBlank())
                assertTrue(
                    events.any { it is AgentEvent.AssistantMessage || it is AgentEvent.Error },
                    "real Claude should emit either assistant text or an error before its result",
                )
            }
        } finally {
            // The harness runs in a detached Screen session, so close() alone
            // leaves it running on the host. Delete it the way the app does.
            runCatching { adapter.terminateRemote() }
            adapter.close()
            collector.cancel()
            session.disconnect()
        }
    }

    @Test
    fun `real OpenCode server starts and creates a session`(): Unit = runBlocking {
        Assumptions.assumeTrue(
            System.getenv("SCREENLINK_E2E_REAL_OPENCODE") == "1",
            "SCREENLINK_E2E_REAL_OPENCODE is not enabled; skipping real OpenCode smoke",
        )
        val events = CopyOnWriteArrayList<AgentEvent>()
        val ssh = SshClient()
        val session = connectSession()
        val adapter = OpenCodeAdapter(
            ssh,
            session,
            agent(AgentHarness.OPENCODE),
            AgentEventSink(capacity = 1024, tag = "real-opencode-e2e"),
        )
        val collector = launch {
            adapter.events.collect { events += it }
        }
        try {
            withTimeout(120_000) {
                adapter.connect()
                val started = awaitEvent(events, "real OpenCode session start") {
                    it is AgentEvent.SessionStarted && it.remoteSessionId.isNotBlank()
                } as AgentEvent.SessionStarted
                assertTrue(started.remoteSessionId.isNotBlank())
                awaitEvent(events, "real OpenCode SSE readiness") {
                    it is AgentEvent.Status && it.kind == AgentStatusKind.OPENCODE_CONNECTED
                }

                // The catalogue must come back as tappable choices against the
                // real v2 server, not as the empty answer a mis-routed request
                // used to produce.
                adapter.runCommand("models", "")
                val catalogue = awaitEvent(events, "real OpenCode model catalogue") {
                    it is AgentEvent.ModelChoices
                } as AgentEvent.ModelChoices
                assertTrue(
                    catalogue.models.isNotEmpty(),
                    "the real server answers /api/model with chat models",
                )
                assertTrue(
                    catalogue.models.all { it.id.contains('/') },
                    "OpenCode ids must be provider/model so a tap is a valid /model: " +
                        catalogue.models.joinToString { it.id },
                )
            }
        } finally {
            // The harness runs in a detached Screen session, so close() alone
            // leaves it running on the host. Delete it the way the app does.
            runCatching { adapter.terminateRemote() }
            adapter.close()
            collector.cancel()
            session.disconnect()
        }
    }

    private fun agent(harness: AgentHarness): AgentSession {
        val now = System.currentTimeMillis()
        return AgentSession(
            id = UUID.randomUUID().toString(),
            connectionId = 1L,
            connectionName = "Real CLI smoke",
            harness = harness,
            workspace = workspace,
            model = null,
            permissionMode = AgentPermissionMode.ASK,
            remoteSessionId = null,
            title = "Real CLI smoke ${harness.id}",
            status = AgentSessionStatus.CONNECTING,
            createdAt = now,
            updatedAt = now,
        )
    }

    private fun connectSession(): Session {
        val jsch = JSch()
        jsch.addIdentity(sshKeyPath!!)
        val session = jsch.getSession(sshUser, sshHost, realPort!!)
        session.setConfig("StrictHostKeyChecking", "no")
        session.setConfig("PreferredAuthentications", "publickey")
        session.setTimeout(15_000)
        session.connect(15_000)
        return session
    }

    private fun portIsOpen(): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(sshHost, realPort!!), 1_000)
        }
        true
    }.getOrDefault(false)

    private suspend fun awaitEvent(
        events: List<AgentEvent>,
        description: String,
        timeoutMs: Long = 30_000,
        predicate: (AgentEvent) -> Boolean,
    ): AgentEvent {
        val found = withTimeoutOrNull(timeoutMs) {
            while (true) {
                events.firstOrNull(predicate)?.let { return@withTimeoutOrNull it }
                delay(50)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
        return found ?: throw AssertionError(
            "Timed out waiting for $description; received: ${events.describe()}"
        )
    }

    private fun List<AgentEvent>.describe(): String = joinToString("\n") { event ->
        when (event) {
            is AgentEvent.SessionStarted -> "SessionStarted(${event.remoteSessionId})"
            is AgentEvent.AssistantMessage -> "AssistantMessage(${event.text})"
            is AgentEvent.Error -> "Error(${event.message})"
            is AgentEvent.TurnFinished -> "TurnFinished(${event.status})"
            is AgentEvent.Status -> "Status(${event.kind}, ${event.text.take(120).replace('\n', ' ')})"
            is AgentEvent.ModelChoices -> "ModelChoices(${event.models.size})"
            else -> event::class.simpleName.orEmpty()
        }
    }
}
