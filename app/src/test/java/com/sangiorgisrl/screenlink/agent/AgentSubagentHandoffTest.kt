package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class AgentSubagentHandoffTest {

    private fun parent(
        harness: AgentHarness,
        port: Int? = null,
        owner: String? = null,
    ) = AgentSession(
        id = "parent-session",
        connectionId = 1,
        connectionName = "Lab",
        harness = harness,
        workspace = "/srv/app",
        model = null,
        permissionMode = AgentPermissionMode.ASK,
        remoteSessionId = "remote-parent",
        title = "Parent",
        status = AgentSessionStatus.CONNECTED,
        createdAt = 1,
        updatedAt = 1,
        externalServerPort = port,
        externalServerOwnerId = owner,
    )

    @Test
    fun `an opencode child of a private parent borrows the parent screen`() {
        val handoff = subagentServerHandoff(parent(AgentHarness.OPENCODE), "parent-session")
        assertNull(handoff.port)
        assertEquals("parent-session", handoff.ownerSessionId)
    }

    @Test
    fun `an opencode child copies an external server port and owner`() {
        val external = subagentServerHandoff(
            parent(AgentHarness.OPENCODE, port = 41234),
            "parent-session",
        )
        assertEquals(41234, external.port)
        assertNull(external.ownerSessionId)

        val owned = subagentServerHandoff(
            parent(AgentHarness.OPENCODE, port = 41234, owner = "root-session"),
            "parent-session",
        )
        assertEquals(41234, owned.port)
        assertEquals("root-session", owned.ownerSessionId)
    }

    @Test
    fun `a grandchild keeps the root owner instead of nesting ownership`() {
        val rootOwned = subagentServerHandoff(
            parent(AgentHarness.OPENCODE, port = null, owner = "root-session"),
            "child-session",
        )
        assertNull(rootOwned.port)
        assertEquals("root-session", rootOwned.ownerSessionId)

        val rootExternal = subagentServerHandoff(
            parent(AgentHarness.OPENCODE, port = 41234, owner = "root-session"),
            "child-session",
        )
        assertEquals(41234, rootExternal.port)
        assertEquals("root-session", rootExternal.ownerSessionId)
    }

    @Test
    fun `codex and claude children have no opencode server handoff`() {
        assertEquals(
            SubagentServerHandoff(null, null),
            subagentServerHandoff(parent(AgentHarness.CODEX, port = 1234, owner = "x"), "p"),
        )
        assertEquals(
            SubagentServerHandoff(null, null),
            subagentServerHandoff(parent(AgentHarness.CLAUDE, port = 1234, owner = "x"), "p"),
        )
    }
}
