package com.sangiorgisrl.screenlink.agent

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The stream-json shapes measured on `agy` 1.6.5 (init / step_update /
 * result, `user` input). The parser must turn them into the same events
 * every other harness produces.
 */
class AgyStreamJsonProtocolTest {

    private val state = AgyStreamJsonProtocol.State()

    @Test
    fun `user messages are the documented stdin shape`() {
        val line = JSONObject(AgyStreamJsonProtocol.userMessage("hello"))
        assertEquals("user", line.optString("event"))
        assertEquals("hello", line.optJSONObject("message")?.optString("content"))
    }

    @Test
    fun `init starts the session with the conversation id`() {
        val events = AgyStreamJsonProtocol.parseEvent(
            """{"event":"init","conversation_id":"conv-1","init":{"cwd":"/x","tools":["run_command"],"permission_mode":"request-review","model":"gemini-helium-high"}}""",
            state,
        )
        val started = events.single() as AgentEvent.SessionStarted
        assertEquals("conv-1", started.remoteSessionId)
        assertEquals("gemini-helium-high", started.model)
        // No model in the payload: nothing invented.
        val bare = AgyStreamJsonProtocol.parseEvent(
            """{"event":"init","conversation_id":"conv-2","init":{"cwd":"/x","tools":[],"permission_mode":"request-review"}}""",
            state,
        )
        assertNull((bare.single() as AgentEvent.SessionStarted).model)
    }

    @Test
    fun `agent response deltas stream and the result settles the turn`() {
        val events = mutableListOf<AgentEvent>()
        events += AgyStreamJsonProtocol.parseEvent(
            """{"event":"step_update","step_update":{"conversation_id":"c","step_index":1,"state":"ACTIVE","step_type":"agent_response","text_delta":"apple"}}""",
            state,
        )
        events += AgyStreamJsonProtocol.parseEvent(
            """{"event":"step_update","step_update":{"conversation_id":"c","step_index":1,"state":"DONE","step_type":"agent_response","text_delta":"\n","duration_seconds":1.5,"usage":{"input_tokens":10,"output_tokens":4,"thinking_tokens":2,"cache_read_tokens":0,"total_tokens":14}}}""",
            state,
        )
        events += AgyStreamJsonProtocol.parseEvent(
            """{"event":"result","result":{"conversation_id":"c","status":"SUCCESS","response":"apple\n","duration_seconds":1.6,"num_turns":1,"usage":{"input_tokens":10,"output_tokens":4,"thinking_tokens":2,"cache_read_tokens":0,"total_tokens":14}}}""",
            state,
        )
        // Only the ACTIVE chunk is a visible delta; the DONE chunk here is
        // just the trailing newline, which the final message carries.
        assertEquals(1, events.count { it is AgentEvent.AssistantDelta })
        val message = events.filterIsInstance<AgentEvent.AssistantMessage>().single()
        assertEquals("apple\n", message.text)
        val finished = events.filterIsInstance<AgentEvent.TurnFinished>().single()
        assertEquals("succeeded", finished.status)
        assertEquals(10L, finished.usage?.inputTokens)
        assertEquals(4L, finished.usage?.outputTokens)
        assertEquals(2L, finished.usage?.reasoningTokens)
    }

    @Test
    fun `a tool step opens once and finishes with its output`() {
        val events = mutableListOf<AgentEvent>()
        events += AgyStreamJsonProtocol.parseEvent(
            """{"event":"step_update","step_update":{"conversation_id":"c","step_index":4,"state":"ACTIVE","step_type":"tool","tool_name":"run_command","tool_info":{"name":"run_command","parameters":{"CommandLine":"echo hello"}}}}""",
            state,
        )
        events += AgyStreamJsonProtocol.parseEvent(
            """{"event":"step_update","step_update":{"conversation_id":"c","step_index":4,"state":"DONE","step_type":"tool","tool_name":"run_command","tool_info":{"name":"run_command","parameters":{"CommandLine":"echo hello"},"output":"hello\r\n"}}}""",
            state,
        )
        val started = events.filterIsInstance<AgentEvent.ToolStarted>()
        assertEquals(1, started.size)
        assertEquals("run_command", started.single().name)
        assertEquals("agy-step-4", started.single().toolId)
        val output = events.filterIsInstance<AgentEvent.ToolOutput>().single()
        assertEquals("hello\r\n", output.text)
        assertTrue(output.replace)
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals("completed", finished.status)
    }

    @Test
    fun `a tool step that ends without ACTIVE still gets a card`() {
        val events = AgyStreamJsonProtocol.parseEvent(
            """{"event":"step_update","step_update":{"conversation_id":"c","step_index":2,"state":"DONE","step_type":"tool","tool_name":"run_command","tool_info":{"name":"run_command","parameters":{},"error":{"type":"exit","message":"boom"}}}}""",
            state,
        )
        assertEquals(1, events.count { it is AgentEvent.ToolStarted })
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals("error", finished.status)
    }

    @Test
    fun `user input and checkpoint steps stay silent`() {
        assertTrue(
            AgyStreamJsonProtocol.parseEvent(
                """{"event":"step_update","step_update":{"conversation_id":"c","step_index":0,"state":"DONE","step_type":"user_input"}}""",
                state,
            ).isEmpty(),
        )
        assertTrue(
            AgyStreamJsonProtocol.parseEvent(
                """{"event":"step_update","step_update":{"conversation_id":"c","step_index":4,"state":"DONE","step_type":"checkpoint","duration_seconds":0.5}}""",
                state,
            ).isEmpty(),
        )
    }

    @Test
    fun `an error result reports the error and ends the turn`() {
        val events = AgyStreamJsonProtocol.parseEvent(
            """{"event":"result","result":{"conversation_id":"c","status":"ERROR","response":"","error":"invalid model selection","duration_seconds":0,"num_turns":0,"usage":{"input_tokens":0,"output_tokens":0,"thinking_tokens":0,"cache_read_tokens":0,"total_tokens":0}}}""",
            state,
        )
        assertEquals(2, events.size)
        val error = events[0] as AgentEvent.Error
        assertEquals("invalid model selection", error.message)
        assertEquals(true, error.terminal)
        // Without the finished event the session row would stay RUNNING.
        val finished = events[1] as AgentEvent.TurnFinished
        assertEquals("failed", finished.status)
    }

    @Test
    fun `malformed and unknown lines produce nothing`() {
        assertTrue(AgyStreamJsonProtocol.parseEvent("not json", state).isEmpty())
        assertTrue(
            AgyStreamJsonProtocol.parseEvent("""{"event":"future_thing"}""", state).isEmpty(),
        )
    }

    @Test
    fun `models output parses slug and label, skipping the fetch header`() {
        val models = AgyStreamJsonProtocol.modelsFromOutput(
            "Fetching available models...\n" +
                "gemini-helium-high\tGemini Helium (High)\n" +
                "gemini-4-hydrogen-medium\tGemini Hydrogen (Medium)\n" +
                "\n",
        )
        assertEquals(
            listOf(
                AgentModelChoice(id = "gemini-helium-high", label = "Gemini Helium (High)"),
                AgentModelChoice(id = "gemini-4-hydrogen-medium", label = "Gemini Hydrogen (Medium)"),
            ),
            models,
        )
    }
}
