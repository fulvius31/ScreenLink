package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AgentTimelinePagingTest {

    private fun user(id: String, at: Long) = AgentEvent.UserMessage(
        eventId = id, at = at, text = "msg $id",
    )

    private fun assistant(id: String, at: Long) = AgentEvent.AssistantMessage(
        eventId = id, at = at, text = "reply $id",
    )

    @Test
    fun `older page is rebuilt from the log before the oldest visible row`() {
        val events = listOf(
            user("u1", 1), assistant("a1", 2),
            user("u2", 3), assistant("a2", 4),
            user("u3", 5), assistant("a3", 6),
        )
        // The visible window starts at u3; the page before it must be u2/a2.
        val page = AgentTimelinePager.pageBefore(
            events = events.asSequence(),
            before = AgentTimelineEntry.UserMessage(id = "u3", at = 5, text = "x"),
            pageSize = 2,
        )
        assertEquals(listOf("u2", "a2"), page?.entries?.map { it.id })
        assertTrue(page?.hasOlder == true)

        val finalPage = AgentTimelinePager.pageBefore(
            events = events.asSequence(),
            before = page!!.entries.first(),
            pageSize = 2,
        )
        assertEquals(listOf("u1", "a1"), finalPage?.entries?.map { it.id })
        assertFalse(finalPage?.hasOlder == true)
    }

    @Test
    fun `tool rows match the event carrying their tool id`() {
        val events = listOf(
            user("u1", 1),
            AgentEvent.ToolStarted(eventId = "start-1", at = 2, toolId = "tool-1", name = "shell"),
            AgentEvent.ToolFinished(eventId = "finish-1", at = 3, toolId = "tool-1", status = "completed"),
            assistant("a1", 4),
        )
        // Oldest visible is the tool row; the page before it is just u1.
        val page = AgentTimelinePager.pageBefore(
            events = events.asSequence(),
            before = AgentTimelineEntry.ToolCall(id = "tool-1", at = 2, name = "shell"),
            pageSize = 5,
        )
        assertEquals(listOf("u1"), page?.entries?.map { it.id })
        assertFalse(page?.hasOlder == true)
    }

    @Test
    fun `unknown entry returns null instead of inventing a page`() {
        val events = listOf(user("u1", 1), assistant("a1", 2))
        assertNull(
            AgentTimelinePager.pageBefore(
                events = events.asSequence(),
                before = AgentTimelineEntry.Notice(id = "missing", at = 99, text = "nope"),
            )
        )
    }

    @Test
    fun `excluded ids are filtered out of the page`() {
        val events = listOf(user("u1", 1), assistant("a1", 2), user("u2", 3), assistant("a2", 4))
        val page = AgentTimelinePager.pageBefore(
            events = events.asSequence(),
            before = AgentTimelineEntry.UserMessage(id = "u2", at = 3, text = "x"),
            excludeIds = setOf("a1"),
            pageSize = 2,
        )
        // Prefix u1,a1 -> takeLast(2) -> u1,a1; a1 is excluded as already visible.
        assertEquals(listOf("u1"), page?.entries?.map { it.id })
        assertFalse(page?.hasOlder == true)
    }

    @Test
    fun `real page over a long log returns only the page slice and says older exists`() {
        val events = (1..50).map { i ->
            if (i % 2 == 0) assistant("a$i", i.toLong()) else user("u$i", i.toLong())
        }
        val page = AgentTimelinePager.pageBefore(
            events = events.asSequence(),
            before = AgentTimelineEntry.UserMessage(id = "u25", at = 25, text = "x"),
            pageSize = 4,
        )
        // Prefix is 1..24; last four rendered rows are u21,a22,u23,a24.
        assertEquals(listOf("u21", "a22", "u23", "a24"), page?.entries?.map { it.id })
        assertTrue(page?.hasOlder == true)
    }

    @Test
    fun `excluded rows are filtered before filling the page`() {
        val events = listOf(
            user("u1", 1), assistant("a1", 2),
            user("u2", 3), assistant("a2", 4),
            user("u3", 5), assistant("a3", 6),
        )
        val page = AgentTimelinePager.pageBefore(
            events = events.asSequence(),
            before = AgentTimelineEntry.UserMessage(id = "u3", at = 5, text = "x"),
            excludeIds = setOf("a2"),
            pageSize = 2,
        )
        assertEquals(listOf("a1", "u2"), page?.entries?.map { it.id })
    }

}
