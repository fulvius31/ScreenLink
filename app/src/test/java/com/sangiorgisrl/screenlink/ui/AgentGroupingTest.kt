package com.sangiorgisrl.screenlink.ui

import com.sangiorgisrl.screenlink.agent.AgentHarness
import com.sangiorgisrl.screenlink.agent.AgentPermissionMode
import com.sangiorgisrl.screenlink.agent.AgentSession
import com.sangiorgisrl.screenlink.agent.AgentSessionStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AgentGroupingTest {

    private fun session(
        id: String,
        updatedAt: Long,
        parent: String? = null,
    ) = AgentSession(
        id = id,
        connectionId = 1L,
        connectionName = "host",
        harness = AgentHarness.OPENCODE,
        workspace = "/tmp",
        model = null,
        permissionMode = AgentPermissionMode.ASK,
        remoteSessionId = null,
        title = id,
        status = AgentSessionStatus.IDLE,
        createdAt = updatedAt,
        updatedAt = updatedAt,
        parentSessionId = parent,
    )

    @Test
    fun `children nest under their parent regardless of recency`() {
        // The child is newer than the parent and than every other root: a
        // flat newest-first list would put it first. Grouping keeps it
        // under its parent, roots still newest-first.
        val rows = groupAgentSessions(
            listOf(
                session("child", 300, parent = "root"),
                session("root", 100),
                session("other", 200),
            )
        )
        assertEquals(listOf("other", "root", "child"), rows.map { it.session.id })
        assertEquals(listOf(0, 0, 1), rows.map { it.depth })
    }

    @Test
    fun `grandchildren nest one level deeper than their parent`() {
        val rows = groupAgentSessions(
            listOf(
                session("grandchild", 400, parent = "child"),
                session("child", 300, parent = "root"),
                session("root", 100),
            )
        )
        assertEquals(listOf("root", "child", "grandchild"), rows.map { it.session.id })
        assertEquals(listOf(0, 1, 2), rows.map { it.depth })
    }

    @Test
    fun `children of one parent are newest first`() {
        val rows = groupAgentSessions(
            listOf(
                session("old-child", 10, parent = "root"),
                session("root", 100),
                session("new-child", 20, parent = "root"),
            )
        )
        assertEquals(listOf("root", "new-child", "old-child"), rows.map { it.session.id })
    }

    @Test
    fun `an orphan child becomes a root instead of vanishing`() {
        val rows = groupAgentSessions(
            listOf(
                session("orphan", 50, parent = "missing"),
                session("root", 100),
            )
        )
        assertEquals(listOf("root", "orphan"), rows.map { it.session.id })
        assertEquals(listOf(0, 0), rows.map { it.depth })
    }

    @Test
    fun `a parent cycle is broken, not followed forever`() {
        val rows = groupAgentSessions(
            listOf(
                session("a", 200, parent = "b"),
                session("b", 100, parent = "a"),
            )
        )
        assertEquals(2, rows.size)
        assertEquals(setOf("a", "b"), rows.map { it.session.id }.toSet())
    }

    @Test
    fun `empty input gives empty output`() {
        assertEquals(emptyList<AgentListRow>(), groupAgentSessions(emptyList()))
    }
}
