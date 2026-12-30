package com.sangiorgisrl.screenlink.ui

import com.sangiorgisrl.screenlink.agent.AgentHarness
import com.sangiorgisrl.screenlink.agent.AgentPermissionMode
import com.sangiorgisrl.screenlink.agent.AgentSession
import com.sangiorgisrl.screenlink.agent.AgentSessionStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AgentSessionFiltersTest {

    private fun session(
        id: String,
        title: String = id,
        workspace: String = "/work/$id",
        model: String? = null,
        status: AgentSessionStatus = AgentSessionStatus.IDLE,
        parent: String? = null,
        updatedAt: Long = 100L,
        connectionName: String = "host",
    ) = AgentSession(
        id = id,
        connectionId = 1L,
        connectionName = connectionName,
        harness = AgentHarness.OPENCODE,
        workspace = workspace,
        model = model,
        permissionMode = AgentPermissionMode.ASK,
        remoteSessionId = null,
        title = title,
        status = status,
        createdAt = updatedAt,
        updatedAt = updatedAt,
        parentSessionId = parent,
    )

    @Test
    fun `default filter keeps everything`() {
        val sessions = listOf(session("a"), session("b", parent = "a"))
        assertEquals(sessions, filterAgentSessions(sessions, AgentSessionFilter()))
    }

    @Test
    fun `query matches title workspace server and model case-insensitively`() {
        val sessions = listOf(
            session("a", title = "Screen fixes", workspace = "/x/screen-on-android", model = "homelab/fast"),
            session("b", title = "Other", workspace = "/y", model = "deepseek/v4", connectionName = "lab"),
        )
        assertEquals(listOf("a"), filterAgentSessions(sessions, AgentSessionFilter(query = "SCREEN")).map { it.id })
        assertEquals(listOf("a"), filterAgentSessions(sessions, AgentSessionFilter(query = "screen-on")).map { it.id })
        assertEquals(listOf("b"), filterAgentSessions(sessions, AgentSessionFilter(query = "deepseek")).map { it.id })
        assertEquals(listOf("a"), filterAgentSessions(sessions, AgentSessionFilter(query = "homelab/FAST")).map { it.id })
        assertEquals(emptyList<AgentSession>(), filterAgentSessions(sessions, AgentSessionFilter(query = "nope")))
    }

    @Test
    fun `status filter is exact`() {
        val sessions = listOf(
            session("a", status = AgentSessionStatus.RUNNING),
            session("b", status = AgentSessionStatus.IDLE),
            session("c", status = AgentSessionStatus.RUNNING),
        )
        assertEquals(
            listOf("a", "c"),
            filterAgentSessions(sessions, AgentSessionFilter(status = AgentSessionStatus.RUNNING)).map { it.id },
        )
        assertEquals(
            listOf("b"),
            filterAgentSessions(sessions, AgentSessionFilter(status = AgentSessionStatus.IDLE)).map { it.id },
        )
    }

    @Test
    fun `machine filter is exact and combines with the others`() {
        val sessions = listOf(
            session("a", connectionName = "build-box"),
            session("b", connectionName = "pi-lab"),
            session("c", connectionName = "build-box", status = AgentSessionStatus.RUNNING),
        )
        assertEquals(
            listOf("a", "c"),
            filterAgentSessions(sessions, AgentSessionFilter(machine = "build-box")).map { it.id },
        )
        assertEquals(
            listOf("b"),
            filterAgentSessions(sessions, AgentSessionFilter(machine = "pi-lab")).map { it.id },
        )
        assertEquals(
            listOf("c"),
            filterAgentSessions(
                sessions,
                AgentSessionFilter(machine = "build-box", status = AgentSessionStatus.RUNNING),
            ).map { it.id },
        )
        assertEquals(
            emptyList<AgentSession>(),
            filterAgentSessions(sessions, AgentSessionFilter(machine = "white")).map { it.id },
        )
    }

    @Test
    fun `a matching child keeps its parent as context`() {
        val sessions = listOf(
            session("root", title = "Parent work"),
            session("child", title = "Fix WPS", parent = "root", status = AgentSessionStatus.RUNNING),
        )
        // Status filter finds the running child; the idle parent stays so
        // the child still nests under it instead of becoming an orphan.
        val byStatus = filterAgentSessions(
            sessions, AgentSessionFilter(status = AgentSessionStatus.RUNNING),
        )
        assertEquals(listOf("root", "child"), byStatus.map { it.id })
        // Query finds the child by name; the parent comes along.
        val byQuery = filterAgentSessions(sessions, AgentSessionFilter(query = "wps"))
        assertEquals(listOf("root", "child"), byQuery.map { it.id })
    }

    @Test
    fun `grandparents are kept for a matching grandchild`() {
        val sessions = listOf(
            session("root"),
            session("child", parent = "root"),
            session("grandchild", title = "Deep work", parent = "child"),
        )
        val result = filterAgentSessions(sessions, AgentSessionFilter(query = "deep"))
        assertEquals(listOf("root", "child", "grandchild"), result.map { it.id })
    }

    @Test
    fun `input order is preserved`() {
        val sessions = listOf(session("new", updatedAt = 300), session("old", updatedAt = 100))
        assertEquals(
            listOf("new", "old"),
            filterAgentSessions(sessions, AgentSessionFilter(query = "")).map { it.id },
        )
    }
}
