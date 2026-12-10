package com.sangiorgisrl.screenlink.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ClaudeStreamJsonProtocolTest {

    private fun parse(json: String, state: ClaudeStreamJsonProtocol.State = ClaudeStreamJsonProtocol.State()): List<AgentEvent> =
        ClaudeStreamJsonProtocol.parse(JSONObject(json), state)

    @Test
    fun `initialize is a control request`() {
        val init = JSONObject(ClaudeStreamJsonProtocol.initializeRequest("init-1"))
        assertEquals("control_request", init.getString("type"))
        assertEquals("init-1", init.getString("request_id"))
        assertEquals("initialize", init.getJSONObject("request").getString("subtype"))
    }

    @Test
    fun `user input is the documented stream-json message`() {
        val message = JSONObject(
            ClaudeStreamJsonProtocol.userMessage("fix the tests", "session-1")
        )
        assertEquals("user", message.getString("type"))
        assertEquals("session-1", message.getString("session_id"))
        assertEquals("user", message.getJSONObject("message").getString("role"))
        val block = message.getJSONObject("message").getJSONArray("content").getJSONObject(0)
        assertEquals("text", block.getString("type"))
        assertEquals("fix the tests", block.getString("text"))
        assertTrue(message.has("parent_tool_use_id"))
    }

    @Test
    fun `a new Claude session sends an empty session id`() {
        val message = JSONObject(ClaudeStreamJsonProtocol.userMessage("hello"))
        assertEquals("", message.getString("session_id"))
    }

    @Test
    fun `allow once and deny use the permission result shapes`() {
        val allow = JSONObject(
            ClaudeStreamJsonProtocol.approvalResponse("req-1", ApprovalDecision.ALLOW_ONCE)
        )
        assertEquals("control_response", allow.getString("type"))
        assertEquals(
            "allow",
            allow.getJSONObject("response").getJSONObject("response").getString("behavior"),
        )

        val deny = JSONObject(
            ClaudeStreamJsonProtocol.approvalResponse("req-2", ApprovalDecision.DENY)
        )
        val denied = deny.getJSONObject("response").getJSONObject("response")
        assertEquals("deny", denied.getString("behavior"))
        assertTrue(denied.getString("message").contains("ScreenLink"))
        assertFalse(denied.getBoolean("interrupt"))
    }

    @Test
    fun `allow for session forwards session-scoped suggestions`() {
        val suggestions = JSONArray().put(
            JSONObject().apply {
                put("type", "addRules")
                put("behavior", "allow")
                put("destination", "session")
                put("rules", JSONArray().put(JSONObject().apply {
                    put("toolName", "Bash")
                    put("ruleContent", "pytest")
                }))
            }
        )
        val response = JSONObject(
            ClaudeStreamJsonProtocol.approvalResponse(
                "req-3",
                ApprovalDecision.ALLOW_SESSION,
                suggestions,
            )
        ).getJSONObject("response").getJSONObject("response")
        assertEquals("allow", response.getString("behavior"))
        assertEquals("session", response.getJSONArray("updatedPermissions")
            .getJSONObject(0).getString("destination"))
    }

    @Test
    fun `stream tool start and input deltas are normalized`() {
        val state = ClaudeStreamJsonProtocol.State()
        val start = parse(
            """
            {"type":"stream_event","event":{"type":"content_block_start","index":1,
             "content_block":{"type":"tool_use","id":"tool-1","name":"Bash","input":{}}}}
            """.trimIndent(),
            state,
        )
        val started = start.single() as AgentEvent.ToolStarted
        assertEquals("tool-1", started.toolId)
        assertEquals("Bash", started.name)
        assertNull(started.input, "an empty object is not useful tool input")

        val delta = parse(
            """
            {"type":"stream_event","event":{"type":"content_block_delta","index":1,
             "delta":{"type":"input_json_delta","partial_json":"{\"command\":"}}}
            """.trimIndent(),
            state,
        )
        val input = delta.single() as AgentEvent.ToolInputDelta
        assertEquals("tool-1", input.toolId)
        assertEquals("{\"command\":", input.text)
    }

    @Test
    fun `text and thinking deltas are normalized`() {
        val text = parse(
            """{"type":"stream_event","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"hello"}}}"""
        )
        assertEquals("hello", (text.single() as AgentEvent.AssistantDelta).text)
        val thinking = parse(
            """{"type":"stream_event","event":{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"why"}}}"""
        )
        assertEquals("why", (thinking.single() as AgentEvent.ReasoningDelta).text)
    }

    @Test
    fun `an assistant message carries text and tool uses`() {
        val events = parse(
            """
            {"type":"assistant","message":{"role":"assistant","content":[
              {"type":"text","text":"I will run the tests."},
              {"type":"tool_use","id":"tool-1","name":"Bash","input":{"command":"pytest"}}
            ]}}
            """.trimIndent()
        )
        assertEquals("I will run the tests.", (events[0] as AgentEvent.AssistantMessage).text)
        val tool = events[1] as AgentEvent.ToolStarted
        assertEquals("tool-1", tool.toolId)
        assertEquals("{\"command\":\"pytest\"}", tool.input)
    }

    @Test
    fun `a tool result is output plus a terminal status`() {
        val events = parse(
            """
            {"type":"user","message":{"role":"user","content":[
              {"type":"tool_result","tool_use_id":"tool-1","is_error":false,
               "content":[{"type":"text","text":"3 passed"}]}
            ]}}
            """.trimIndent()
        )
        assertEquals("3 passed", (events[0] as AgentEvent.ToolOutput).text)
        val finished = events[1] as AgentEvent.ToolFinished
        assertEquals("completed", finished.status)
    }

    @Test
    fun `a failed tool result is marked failed`() {
        val events = parse(
            """
            {"type":"user","message":{"role":"user","content":[
              {"type":"tool_result","tool_use_id":"tool-1","is_error":true,
               "content":[{"type":"text","text":"boom"}]}
            ]}}
            """.trimIndent()
        )
        assertEquals("boom", (events[0] as AgentEvent.ToolOutput).text)
        assertEquals("failed", (events[1] as AgentEvent.ToolFinished).status)
    }

    @Test
    fun `a successful result is visible even without assistant partials`() {
        val events = parse(
            """
            {"type":"result","subtype":"success","is_error":false,"result":"done",
             "usage":{"input_tokens":10,"output_tokens":5},"total_cost_usd":0.01}
            """.trimIndent()
        )
        assertEquals("done", (events[0] as AgentEvent.AssistantMessage).text)
        val finished = events[1] as AgentEvent.TurnFinished
        assertEquals("success", finished.status)
        assertEquals(10L, finished.usage?.inputTokens)
        assertEquals(5L, finished.usage?.outputTokens)
        assertEquals(0.01, finished.usage?.costUsd)
    }

    @Test
    fun `an error result is an error and a failed boundary`() {
        val events = parse(
            """{"type":"result","subtype":"error","is_error":true,"result":"rate limited"}"""
        )
        assertEquals("rate limited", (events[0] as AgentEvent.Error).message)
        assertEquals("error", (events[1] as AgentEvent.TurnFinished).status)

        val successSubtype = parse(
            """{"type":"result","subtype":"success","is_error":true,"result":"API failed"}"""
        )
        assertEquals("API failed", (successSubtype[0] as AgentEvent.Error).message)
        assertEquals("error", (successSubtype[1] as AgentEvent.TurnFinished).status)

        val blank = parse(
            """{"type":"result","subtype":"success","is_error":true}"""
        )
        assertTrue((blank[0] as AgentEvent.Error).message.isNotBlank())
        assertEquals("error", (blank[1] as AgentEvent.TurnFinished).status)
    }

    @Test
    fun `permission denied is visible but non-terminal`() {
        val events = parse(
            """{"type":"system","subtype":"permission_denied","message":"Bash was denied"}"""
        )
        val error = events.single() as AgentEvent.Error
        assertEquals("Bash was denied", error.message)
        assertFalse(error.terminal)
    }

    @Test
    fun `system init identifies the resumable session`() {
        val events = parse(
            """{"type":"system","subtype":"init","session_id":"session-1","model":"claude-test"}"""
        )
        val started = events.single() as AgentEvent.SessionStarted
        assertEquals("session-1", started.remoteSessionId)
        assertEquals("claude-test", started.model)
    }

    @Test
    fun `can_use_tool becomes an approval card with suggestions`() {
        val events = parse(
            """
            {"type":"control_request","request_id":"req-1","request":{
              "subtype":"can_use_tool","tool_name":"Bash","input":{"command":"pytest"},
              "description":"Run the test suite",
              "permission_suggestions":[{"type":"addRules","behavior":"allow",
                "destination":"session","rules":[{"toolName":"Bash","ruleContent":"pytest"}]}]
            }}
            """.trimIndent()
        )
        val approval = (events.single() as AgentEvent.ApprovalRequest).approval
        assertEquals("req-1", approval.id)
        assertEquals("Bash", approval.toolName)
        assertEquals("pytest", approval.command)
        assertEquals("Run the test suite", approval.description)
        assertEquals(1, approval.suggestions.size)
        assertTrue(approval.allowSession)
    }

    @Test
    fun `allow for session is hidden when Claude supplied no session rule`() {
        val noRule = parse(
            """
            {"type":"control_request","request_id":"req-2","request":{
              "subtype":"can_use_tool","tool_name":"Bash","input":{"command":"rm -rf build"}
            }}
            """.trimIndent()
        )
        val approval = (noRule.single() as AgentEvent.ApprovalRequest).approval
        assertFalse(approval.allowSession)
        assertEquals(0, approval.suggestions.size)

        val suppressed = parse(
            """
            {"type":"control_request","request_id":"req-3","request":{
              "subtype":"can_use_tool","tool_name":"Bash","input":{"command":"pytest"},
              "suppress_always_allow_rule":true,
              "permission_suggestions":[{"type":"addRules","behavior":"allow"}]
            }}
            """.trimIndent()
        )
        assertFalse((suppressed.single() as AgentEvent.ApprovalRequest).approval.allowSession)
    }

    @Test
    fun `allow for session is hidden when suggestions contain no concrete rule`() {
        val malformed = parse(
            """
            {"type":"control_request","request_id":"req-4","request":{
              "subtype":"can_use_tool","tool_name":"Bash","input":{"command":"pytest"},
              "permission_suggestions":[{}, {"type":"addRules","behavior":"allow","rules":[{}]}]
            }}
            """.trimIndent()
        )
        val approval = (malformed.single() as AgentEvent.ApprovalRequest).approval
        assertFalse(approval.allowSession)
        assertEquals(0, approval.suggestions.size)
    }

    @Test
    fun `elicitation decline is a valid MCP control response`() {
        val response = JSONObject(ClaudeStreamJsonProtocol.elicitationDecline("elicit-1"))
        assertEquals("control_response", response.getString("type"))
        val payload = response.getJSONObject("response")
        assertEquals("success", payload.getString("subtype"))
        assertEquals("elicit-1", payload.getString("request_id"))
        assertEquals("decline", payload.getJSONObject("response").getString("action"))
    }

    @Test
    fun `control cancel clears a pending approval`() {
        val events = parse(
            """{"type":"control_cancel_request","request_id":"req-1"}"""
        )
        val resolved = events.single() as AgentEvent.ApprovalResolved
        assertEquals("req-1", resolved.approvalId)
        assertNull(resolved.decision)
    }

    @Test
    fun `the parser remembers tool ids by content block index`() {
        val state = ClaudeStreamJsonProtocol.State()
        parse(
            """{"type":"stream_event","event":{"type":"content_block_start","index":4,
                "content_block":{"type":"tool_use","id":"tool-4","name":"Read","input":{}}}}""",
            state,
        )
        val delta = parse(
            """{"type":"stream_event","event":{"type":"content_block_delta","index":4,
                "delta":{"type":"input_json_delta","partial_json":"{}"}}}""",
            state,
        )
        assertEquals("tool-4", (delta.single() as AgentEvent.ToolInputDelta).toolId)
    }

    @Test
    fun `every documented error subtype is a failed turn`() {
        val events = parse(
            """{"type":"result","subtype":"error_during_execution","is_error":false,"errors":["boom"]}"""
        )
        assertEquals("boom", (events[0] as AgentEvent.Error).message)
        assertEquals("error", (events[1] as AgentEvent.TurnFinished).status)
    }

    @Test
    fun `AskUserQuestion becomes a structured question form`() {
        val events = parse(
            """
            {"type":"control_request","request_id":"q-req","request":{
              "subtype":"can_use_tool","tool_name":"AskUserQuestion","tool_use_id":"tool-q",
              "input":{"questions":[
                {"question":"Which database?","header":"Database","multiSelect":false,
                 "options":[
                   {"label":"Postgres","description":"Relational"},
                   {"label":"SQLite","description":"Embedded","preview":"CREATE TABLE ..."}
                 ]}
              ]}
            }}
            """.trimIndent()
        )
        val approval = (events.single() as AgentEvent.ApprovalRequest).approval
        assertEquals(AgentApprovalKind.USER_INPUT, approval.kind)
        assertEquals("AskUserQuestion", approval.toolName)
        assertFalse(approval.allowSession)
        val question = approval.questions.single()
        assertEquals("q0", question.id)
        assertEquals("Which database?", question.question)
        assertEquals("Database", question.header)
        assertTrue(question.isOther)
        assertFalse(question.multiSelect)
        assertEquals(2, question.options.size)
        assertTrue(question.options[1].description!!.contains("CREATE TABLE"))
    }

    @Test
    fun `multi select AskUserQuestion preserves the flag`() {
        val events = parse(
            """
            {"type":"control_request","request_id":"q-req-2","request":{
              "subtype":"can_use_tool","tool_name":"AskUserQuestion","tool_use_id":"tool-q2",
              "input":{"questions":[
                {"question":"Which features?","header":"Features","multiSelect":true,
                 "options":[{"label":"Auth","description":"Login"},{"label":"Search","description":"Find"}]}
              ]}
            }}
            """.trimIndent()
        )
        val question = (events.single() as AgentEvent.ApprovalRequest).approval.questions.single()
        assertTrue(question.multiSelect)
    }

    @Test
    fun `AskUserQuestion with no questions is not offered as an unanswerable card`() {
        val events = parse(
            """
            {"type":"control_request","request_id":"q-empty","request":{
              "subtype":"can_use_tool","tool_name":"AskUserQuestion",
              "input":{"questions":[]}
            }}
            """.trimIndent()
        )
        val notice = events.single() as AgentEvent.Status
        assertEquals(AgentStatusKind.CLAUDE_INTERACTION_UNSUPPORTED, notice.kind)
    }

    @Test
    fun `a requires-user-interaction tool is a notice rather than a bogus approval`() {
        val events = parse(
            """
            {"type":"control_request","request_id":"dialog-tool","request":{
              "subtype":"can_use_tool","tool_name":"SomeDialogTool",
              "requires_user_interaction":true,
              "input":{}
            }}
            """.trimIndent()
        )
        val notice = events.single() as AgentEvent.Status
        assertEquals(AgentStatusKind.CLAUDE_INTERACTION_UNSUPPORTED, notice.kind)
        assertEquals("SomeDialogTool", notice.arg1)
    }

    @Test
    fun `question response carries updatedInput answers and the tool id`() {
        val input = JSONObject().apply {
            put("questions", JSONArray().put(JSONObject().apply {
                put("question", "Which database?")
                put("header", "Database")
                put("multiSelect", true)
                put("options", JSONArray())
            }))
        }
        val updated = JSONObject(input.toString()).apply {
            put("answers", JSONObject().apply {
                put("Which database?", "Postgres,SQLite")
            })
        }
        val response = JSONObject(
            ClaudeStreamJsonProtocol.questionResponse("q-req", updated, "tool-q")
        )
        assertEquals("control_response", response.getString("type"))
        val payload = response.getJSONObject("response").getJSONObject("response")
        assertEquals("allow", payload.getString("behavior"))
        assertEquals("tool-q", payload.getString("toolUseID"))
        assertEquals("user_temporary", payload.getString("decisionClassification"))
        assertEquals(
            "Postgres,SQLite",
            payload.getJSONObject("updatedInput").getJSONObject("answers")
                .getString("Which database?"),
        )
    }

    @Test
    fun `approval responses carry the SDK decision classification and tool id`() {
        val response = JSONObject(
            ClaudeStreamJsonProtocol.approvalResponse(
                "req-9",
                ApprovalDecision.ALLOW_SESSION,
                toolUseId = "tool-9",
            )
        ).getJSONObject("response").getJSONObject("response")
        assertEquals("user_permanent", response.getString("decisionClassification"))
        assertEquals("tool-9", response.getString("toolUseID"))
    }

    @Test
    fun `an undeclared Claude dialog becomes a localized notice, not an error`() {
        val events = parse(
            """
            {"type":"control_request","request_id":"dialog-1","request":{
              "subtype":"request_user_dialog","dialog_kind":"refusal_fallback_prompt",
              "payload":{}
            }}
            """.trimIndent()
        )
        val notice = events.single() as AgentEvent.Status
        assertEquals(AgentStatusKind.CLAUDE_DIALOG_UNSUPPORTED, notice.kind)
        assertEquals("refusal_fallback_prompt", notice.arg1)
    }

    @Test
    fun `a result carries the context it held and the model's window`() {
        val events = parse(
            """
            {"type":"result","subtype":"success","is_error":false,"result":"done",
             "usage":{"input_tokens":100,"cache_creation_input_tokens":50,
                      "cache_read_input_tokens":6000,"output_tokens":25},
             "modelUsage":{"claude-sonnet-4-5":{"contextWindow":200000,"maxOutputTokens":64000}},
             "total_cost_usd":0.01}
            """.trimIndent()
        )
        val finished = events.filterIsInstance<AgentEvent.TurnFinished>().single()
        val usage = finished.usage!!
        assertEquals(100L, usage.inputTokens)
        assertEquals(25L, usage.outputTokens)
        // Anthropic splits the prompt: the context is the uncached part plus
        // both cache buckets, and the window is what the result reported.
        assertEquals(6_150L, usage.contextTokens)
        assertEquals(200_000L, usage.contextWindow)
    }

    @Test
    fun `an empty modelUsage leaves the window null`() {
        val events = parse(
            """
            {"type":"result","subtype":"success","is_error":false,"result":"done",
             "usage":{"input_tokens":10,"output_tokens":5},"modelUsage":{}}
            """.trimIndent()
        )
        val finished = events.filterIsInstance<AgentEvent.TurnFinished>().single()
        assertEquals(10L, finished.usage!!.contextTokens)
        assertNull(finished.usage!!.contextWindow)
    }

    @Test
    fun `conversation reset announces the clear and rotates the session id`() {
        val state = ClaudeStreamJsonProtocol.State()
        parse(
            """{"type":"system","subtype":"init","session_id":"session-a","model":"m"}""",
            state,
        )
        val reset = parse(
            """
            {"type":"conversation_reset","session_id":"session-a",
             "new_conversation_id":"conv-b","trigger":"clear"}
            """.trimIndent(),
            state,
        )
        assertEquals(
            listOf(AgentStatusKind.SLASH_CLEARED),
            reset.filterIsInstance<AgentEvent.Status>().map { it.kind },
        )
        // The old id rides the reset frame; the replacement arrives on the next
        // init, and the adapter must adopt it or later prompts go to a dead session.
        val next = parse(
            """{"type":"system","subtype":"init","session_id":"session-b","model":"m"}""",
            state,
        )
        assertEquals(
            "session-b",
            (next.single() as AgentEvent.SessionStarted).remoteSessionId,
        )
        assertEquals("session-b", state.sessionId)
    }
}
