package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Which model the agent hub preselects for a new session. The memory is a read
 * over the persisted sessions, so the rules are "which one counts as last" and
 * "when is there nothing to remember".
 */
class AgentModelMemoryTest {

    private fun session(
        id: String,
        connectionId: Long,
        model: String?,
        updatedAt: Long,
        harness: AgentHarness = AgentHarness.CODEX,
    ) = AgentSession(
        id = id,
        connectionId = connectionId,
        connectionName = "Lab server",
        harness = harness,
        workspace = "/srv/api",
        model = model,
        permissionMode = AgentPermissionMode.ASK,
        remoteSessionId = null,
        title = "api",
        status = AgentSessionStatus.IDLE,
        createdAt = updatedAt,
        updatedAt = updatedAt,
    )

    @Test
    fun `the model of the most recently used session on this connection wins`() {
        val sessions = listOf(
            session("old", connectionId = 1L, model = "gpt-5-mini", updatedAt = 1_000),
            session("new", connectionId = 1L, model = "gpt-5", updatedAt = 2_000),
        )
        assertEquals("gpt-5", AgentModelMemory.lastUsed(sessions, connectionId = 1L))
    }

    @Test
    fun `another connection's model is never offered`() {
        val sessions = listOf(
            session("other", connectionId = 2L, model = "gpt-5", updatedAt = 9_000),
            session("mine", connectionId = 1L, model = "gpt-5-mini", updatedAt = 1_000),
        )
        assertEquals("gpt-5-mini", AgentModelMemory.lastUsed(sessions, connectionId = 1L))
    }

    @Test
    fun `a session without a model is not a memory`() {
        // A session started with the field empty has no model until the harness
        // reports one; offering "the default" as a remembered model would be
        // inventing a value.
        val sessions = listOf(
            session("default", connectionId = 1L, model = null, updatedAt = 9_000),
            session("blank", connectionId = 1L, model = "   ", updatedAt = 8_000),
            session("typed", connectionId = 1L, model = " gpt-5 ", updatedAt = 1_000),
        )
        assertEquals("gpt-5", AgentModelMemory.lastUsed(sessions, connectionId = 1L))
        assertNull(AgentModelMemory.lastUsed(sessions.take(2), connectionId = 1L))
    }

    @Test
    fun `no connection selected means no memory`() {
        val sessions = listOf(session("a", connectionId = 0L, model = "gpt-5", updatedAt = 1_000))
        assertNull(AgentModelMemory.lastUsed(sessions, connectionId = -1L))
        assertNull(AgentModelMemory.lastUsed(sessions, connectionId = 0L))
        assertNull(AgentModelMemory.lastUsed(emptyList(), connectionId = 1L))
    }
}
