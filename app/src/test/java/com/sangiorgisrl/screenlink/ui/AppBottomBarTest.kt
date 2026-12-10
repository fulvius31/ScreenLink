package com.sangiorgisrl.screenlink.ui

import com.sangiorgisrl.screenlink.agent.AgentSession
import com.sangiorgisrl.screenlink.agent.AgentSessionStatus
import com.sangiorgisrl.screenlink.agent.AgentHarness
import com.sangiorgisrl.screenlink.agent.AgentPermissionMode
import com.sangiorgisrl.screenlink.i18n.UiText
import com.sangiorgisrl.screenlink.session.LiveTerminalStore
import com.sangiorgisrl.screenlink.transfer.TransferQueueView
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * The rules behind the bottom bar: which screen is highlighted, and what the
 * badges count. Both are pure functions of the navigation graph and the app's own
 * stores, so they are testable without a device - and a wrong answer here is a bar
 * that lies about what is running.
 */
class AppBottomBarTest {

    @Test
    fun `the bar highlights the screen the graph is actually on`() {
        assertEquals(AppDestination.HOME, destinationForRoute(Routes.HOME))
        assertEquals(AppDestination.TERMINAL, destinationForRoute(Routes.TERMINAL))
        assertEquals(AppDestination.TRANSFERS, destinationForRoute(Routes.TRANSFERS))
        // The hub's route is a pattern with an optional argument: the graph hands
        // back the pattern, not a concrete url.
        assertEquals(AppDestination.AGENTS, destinationForRoute(Routes.AGENTS))
    }

    @Test
    fun `the terminal tab is one destination whatever server it was opened for`() {
        // The tab's route carries an optional server id so a launcher opened from a
        // connection can pre-select it. It has to stay a QUERY argument on a path-less
        // route: the highlight rule matches the first path segment, and a second segment
        // (`terminal/{id}`) would read as a sub-screen and un-light the item that is up.
        assertEquals("terminal", Routes.TERMINAL_BASE)
        // The argument is always spelled, -1 meaning "no preference" - the same rule the
        // agent hub and the Files screen use, so nothing depends on how the navigator
        // treats an optional argument it was not given.
        assertEquals("terminal?connectionId=-1", Routes.terminal())
        assertEquals("terminal?connectionId=7", Routes.terminal(7L))
        assertEquals(AppDestination.TERMINAL, destinationForRoute(Routes.TERMINAL))
        assertEquals(AppDestination.TERMINAL, destinationForRoute(Routes.terminal(7L)))
        // Pressing the item arrives with no server picked, which is what keeps the tab from
        // dialling a connection the user only wanted to look at.
        assertEquals(Routes.terminal(), AppDestination.TERMINAL.route)
    }

    @Test
    fun `the agents tab and its sub-screens are not the same place`() {        // The hub is a bare "agents"; the new-session form and the transcript hang
        // off the same base. Base-only matching would light up the tab under both.
        assertEquals("agents", Routes.AGENTS)
        assertEquals(AppDestination.AGENTS, destinationForRoute(Routes.AGENTS))
        assertNull(destinationForRoute(Routes.AGENT_NEW))
        assertNull(destinationForRoute(Routes.agentNew(7L)))
        // The argument is always spelled, so the server a session starts on is never
        // decided by how the navigator treats a missing optional argument.
        assertEquals("agents/new?connectionId=-1", Routes.agentNew())
        assertEquals("agents/new?connectionId=7", Routes.agentNew(7L))
    }

    @Test
    fun `a screen that is not one of the four highlights nothing`() {
        // The agent transcript shares the hub's "agents" prefix. Highlighting the
        // hub while a transcript is open would also make a tap on the item look
        // like it should go back.
        assertNull(destinationForRoute(Routes.AGENT_CHAT))
        assertNull(destinationForRoute(Routes.agentChat("ses-1")))
        assertNull(destinationForRoute(Routes.FILES))
        assertNull(destinationForRoute(Routes.files(3L)))
        assertNull(destinationForRoute(Routes.OVERVIEW))
        assertNull(destinationForRoute(Routes.FORM_NEW))
        assertNull(destinationForRoute(Routes.KEYS))
        assertNull(destinationForRoute(null))
    }

    @Test
    fun `every item navigates to a route the graph declares`() {
        // A bar item that navigates somewhere the graph has no composable for fails
        // at tap time, which is the worst place to discover it.
        AppDestination.entries.forEach { item ->
            assertEquals(
                item,
                destinationForRoute(item.route),
                "${item.name} navigates to ${item.route}, which its own rule does not recognise",
            )
        }
    }

    @Test
    fun `the badge counts terminal transports that are up`() {
        fun tab(id: String, state: LiveTerminalStore.SessionState) = LiveTerminalStore.Tab(
            request = LiveTerminalStore.TabRequest(
                id = id,
                connectionId = 1L,
                mode = "shell",
                sessionName = null,
            ),
            state = state,
            label = UiText.Literal(id),
        )
        val tabs = listOf(
            tab("a", LiveTerminalStore.SessionState.Connecting),
            tab("b", LiveTerminalStore.SessionState.Finished(UiText.Literal("closed"))),
            tab("c", LiveTerminalStore.SessionState.Error(UiText.Literal("refused"))),
        )
        // Connecting counts: the session already exists on the server.
        assertEquals(1, liveTerminalCount(tabs))
        assertEquals(0, liveTerminalCount(emptyList()))
    }

    @Test
    fun `the agent badge counts live sessions and points at an approval`() {
        fun session(id: String, status: AgentSessionStatus) = AgentSession(
            id = id,
            connectionId = 1L,
            connectionName = "lab",
            harness = AgentHarness.OPENCODE,
            workspace = "/srv/app",
            model = null,
            permissionMode = AgentPermissionMode.ASK,
            remoteSessionId = null,
            title = id,
            status = status,
            createdAt = 1L,
            updatedAt = 1L,
        )
        val sessions = listOf(
            session("a", AgentSessionStatus.RUNNING),
            session("b", AgentSessionStatus.IDLE),
            session("c", AgentSessionStatus.WAITING_APPROVAL),
            session("d", AgentSessionStatus.STOPPED),
        )
        // The badge says "running", so it may only count sessions doing work. An
        // attached harness sitting in IDLE is reachable, but a number that claims it
        // is running work trains the user to ignore the badge.
        assertEquals(2, workingAgentCount(sessions))
        assertEquals(true, agentsAwaitingApproval(sessions))
        assertEquals(
            false,
            agentsAwaitingApproval(listOf(session("a", AgentSessionStatus.RUNNING))),
        )
    }

    @Test
    fun `the transfers badge is the queue's own rule, unchanged`() {
        // The bar must not invent its own idea of the queue state: Files already
        // promises one rule, and two rules for one queue means one of them lies.
        val summary = TransferQueueView.Summary(running = 2, queued = 1, completed = 0, failed = 4, cancelled = 0)
        val badge = TransferQueueView.badge(summary)
        assertEquals(TransferQueueView.BadgeKind.Active, badge.kind)
        assertEquals(3, badge.count)
        assertEquals("3", TransferQueueView.badgeLabel(badge))
        assertEquals(
            "99+",
            TransferQueueView.badgeLabel(
                TransferQueueView.badge(
                    TransferQueueView.Summary(
                        running = 200,
                        queued = 0,
                        completed = 0,
                        failed = 0,
                        cancelled = 0,
                    ),
                ),
            ),
        )
    }
}
