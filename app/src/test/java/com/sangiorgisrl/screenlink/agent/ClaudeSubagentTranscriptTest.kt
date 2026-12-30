package com.sangiorgisrl.screenlink.agent

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ClaudeSubagentTranscriptTest {

    @Test
    fun `discovery never guesses the project slug`() {
        val command = ClaudeSubagentTranscript.listCommand("parent-uuid-1")
        assertTrue(command.contains("-name 'parent-uuid-1'"))
        assertTrue(command.contains("CLAUDE_CONFIG_DIR"))
        // A session id is spliced into a shell command: anything else is refused.
        assertThrows<IllegalArgumentException> {
            ClaudeSubagentTranscript.listCommand("x'; rm -rf ~")
        }
        assertThrows<IllegalArgumentException> {
            ClaudeSubagentTranscript.readCommand("/etc/passwd")
        }
    }

    @Test
    fun `a transcript becomes history events in order`() {
        val events = ClaudeSubagentTranscript.parse(
            listOf(
                """{"type":"user","uuid":"u1","message":{"role":"user","content":"Map the repo"}}""",
                """{"type":"assistant","uuid":"a1","message":{"role":"assistant","content":[{"type":"text","text":"Looking now."},{"type":"tool_use","id":"toolu_1","name":"Grep","input":{"pattern":"TODO"}}]}}""",
                """{"type":"user","uuid":"u2","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_1","content":"found 2"}]}}""",
                """{"type":"assistant","uuid":"a2","message":{"role":"assistant","content":[{"type":"text","text":"Two TODOs."}]}}""",
            ).joinToString("\n")
        )
        assertEquals(6, events.size)
        val prompt = events[0] as AgentEvent.UserMessage
        assertTrue(prompt.history)
        assertEquals("Map the repo", prompt.text)
        assertTrue(events[1] is AgentEvent.AssistantMessage)
        assertTrue(events[2] is AgentEvent.ToolStarted)
        assertTrue(events[3] is AgentEvent.ToolOutput)
        assertTrue(events[4] is AgentEvent.ToolFinished)
        assertEquals("Two TODOs.", (events[5] as AgentEvent.AssistantMessage).text)
    }

    @Test
    fun `streaming snapshots of one block keep only the last`() {
        val events = ClaudeSubagentTranscript.parse(
            listOf(
                """{"type":"assistant","uuid":"a1","message":{"role":"assistant","content":[{"type":"text","id":"blk_1","text":"part"}]}}""",
                """{"type":"assistant","uuid":"a2","message":{"role":"assistant","content":[{"type":"text","id":"blk_1","text":"complete answer"}]}}""",
            ).joinToString("\n")
        )
        assertEquals(1, events.size)
        assertEquals("complete answer", (events.single() as AgentEvent.AssistantMessage).text)
    }

    @Test
    fun `an assistant line with several id-less text blocks keeps every block`() {
        val events = ClaudeSubagentTranscript.parse(
            """{"type":"assistant","uuid":"a1","message":{"role":"assistant","content":[{"type":"text","text":"First."},{"type":"text","text":"Second."}]} }""".trimEnd()
        )
        assertEquals(2, events.size)
        assertEquals("First.", (events[0] as AgentEvent.AssistantMessage).text)
        assertEquals("Second.", (events[1] as AgentEvent.AssistantMessage).text)
    }

    @Test
    fun `metaAll reads every sidecar in one command`() {
        val command = ClaudeSubagentTranscript.metaAllCommand(
            listOf("/p/subagents/agent-a1.jsonl", "/p/subagents/agent-b2.jsonl")
        )
        assertTrue(command.contains("/p/subagents/agent-a1.meta.json"))
        assertTrue(command.contains("/p/subagents/agent-b2.meta.json"))
        assertTrue(command.contains("for m in"))
    }

    @Test
    fun `a truncated final line is skipped, not fatal`() {
        val events = ClaudeSubagentTranscript.parse(
            """{"type":"user","uuid":"u1","message":{"role":"user","content":"go"}}
            {"type":"assistant","uuid":"a1","message":{"role":"assistant","content":[{"type":"tex"""
        )
        assertEquals(1, events.size)
    }

    @Test
    fun `meta labels a subagent without requiring every key`() {
        val info = ClaudeSubagentTranscript.metaFromJson(
            JSONObject("""{"agentType":"Explore","description":"Map repo","finished":true}"""),
        )
        assertEquals("Explore", info.agentType)
        assertEquals("Map repo", info.description)
        assertTrue(info.finished)

        val bare = ClaudeSubagentTranscript.metaFromJson(null)
        assertNull(bare.agentType)
        assertFalse(bare.finished)
        assertEquals("agent-1", ClaudeSubagentTranscript.agentIdOf("/x/subagents/agent-agent-1.jsonl"))
    }

    @Test
    fun `user content array keeps text blocks as a prompt`() {
        val events = ClaudeSubagentTranscript.parse(
            """{"type":"user","uuid":"u1","message":{"role":"user","content":[{"type":"text","text":"First."},{"type":"text","text":"Second."}]}}"""
        )
        val prompt = events.single() as AgentEvent.UserMessage
        assertEquals("First.\n\nSecond.", prompt.text)
        assertEquals("u1-text", prompt.eventId)
        assertTrue(prompt.history && prompt.fullHistory)
    }


    @Test
    fun `array text blocks stay in block order around tool results`() {
        val events = ClaudeSubagentTranscript.parse(
            """{"type":"user","uuid":"u1","message":{"role":"user","content":[{"type":"text","text":"before"},{"type":"tool_result","tool_use_id":"t1","content":"ok"},{"type":"text","text":"after"}]}}"""
        )
        assertEquals(listOf("before", "ok", "after"), events.map {
            when (it) {
                is AgentEvent.UserMessage -> it.text
                is AgentEvent.ToolOutput -> it.text
                else -> ""
            }
        }.filter { it.isNotEmpty() })
        assertEquals(2, events.count { it is AgentEvent.UserMessage })
    }

    @Test
    fun `uuid-less lines get distinct fallback ids`() {
        val events = ClaudeSubagentTranscript.parse(
            listOf(
                """{"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"one"}]}}""",
                """{"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"two"}]}}""",
                """{"type":"user","message":{"role":"user","content":"prompt one"}}""",
                """{"type":"user","message":{"role":"user","content":"prompt two"}}""",
            ).joinToString("\n")
        )
        assertEquals(4, events.size)
        assertEquals(4, events.map { it.eventId }.distinct().size)
    }

}
