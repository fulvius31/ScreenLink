package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * "Share transcript" must produce something a person can read outside the app:
 * the conversation and the tool evidence, in order, without the card/Markdown
 * shape that only makes sense on screen.
 */
class AgentTranscriptExportTest {

    private fun session() = AgentSession(
        id = "s1",
        connectionId = 1,
        connectionName = "buildbox",
        harness = AgentHarness.CODEX,
        workspace = "/home/me/project",
        model = "gpt-5",
        permissionMode = AgentPermissionMode.ASK,
        remoteSessionId = null,
        title = "Fix the build",
        status = AgentSessionStatus.IDLE,
        createdAt = 0,
        updatedAt = 0,
    )

    @Test
    fun `the transcript carries its identity and the conversation in order`() {
        val timeline = AgentTimeline(
            entries = listOf(
                AgentTimelineEntry.UserMessage(id = "u", at = 1, text = "Why is it red?"),
                AgentTimelineEntry.AssistantMessage(
                    id = "a", at = 2, text = "A missing import.", streaming = false,
                ),
                AgentTimelineEntry.ToolCall(
                    id = "t", at = 3, name = "shell",
                    input = "gradle test",
                    output = "BUILD FAILED",
                    status = "failed",
                    exitCode = 1,
                ),
                AgentTimelineEntry.Error(id = "e", at = 4, message = "turn aborted"),
                AgentTimelineEntry.TurnBoundary(id = "b", at = 5, status = "completed"),
            )
        )
        val text = AgentTranscriptExport.text(session(), timeline)

        assertTrue(text.contains("# Fix the build"))
        assertTrue(text.contains("buildbox · /home/me/project · codex"))
        assertTrue(text.contains("Model: gpt-5"))
        assertTrue(text.contains("You:"))
        assertTrue(text.contains("Why is it red?"))
        assertTrue(text.contains("Assistant:"))
        assertTrue(text.contains("A missing import."))
        assertTrue(text.contains("[Tool: shell] (failed)"))
        assertTrue(text.contains("gradle test"))
        assertTrue(text.contains("BUILD FAILED"))
        assertTrue(text.contains("[Error] turn aborted"))
        assertTrue(text.contains("[Turn completed]"))

        // Order is the point of a transcript, not just presence.
        assertTrue(text.indexOf("Why is it red?") < text.indexOf("A missing import."))
        assertTrue(text.indexOf("A missing import.") < text.indexOf("[Tool: shell]"))
    }

    @Test
    fun `a session without a model does not invent one`() {
        val text = AgentTranscriptExport.text(
            session().copy(model = null),
            AgentTimeline(),
        )
        assertFalse(text.contains("Model:"))
    }
}
