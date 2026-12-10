package com.sangiorgisrl.screenlink.agent

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OpenCodeProtocolTest {

    private fun parseV1(json: String): List<AgentEvent> =
        OpenCodeProtocol.parseEvent(OpenCodeApiVersion.V1, JSONObject(json))

    private fun parseV2(json: String): List<AgentEvent> =
        OpenCodeProtocol.parseEvent(OpenCodeApiVersion.V2, JSONObject(json))

    @Test
    fun `v1 and v2 paths stay distinct`() {
        assertEquals("/session", OpenCodeProtocol.createSessionPath(OpenCodeApiVersion.V1))
        assertEquals("/api/session", OpenCodeProtocol.createSessionPath(OpenCodeApiVersion.V2))
        assertEquals(
            "/session/ses-1/prompt_async",
            OpenCodeProtocol.promptPath(OpenCodeApiVersion.V1, "ses-1"),
        )
        assertEquals(
            "/api/session/ses-1/prompt",
            OpenCodeProtocol.promptPath(OpenCodeApiVersion.V2, "ses-1"),
        )
        assertEquals("/event", OpenCodeProtocol.eventPath(OpenCodeApiVersion.V1))
        assertEquals("/api/event", OpenCodeProtocol.eventPath(OpenCodeApiVersion.V2))
        assertEquals(
            "/session/ses-1/abort",
            OpenCodeProtocol.interruptPath(OpenCodeApiVersion.V1, "ses-1"),
        )
        assertEquals(
            "/api/session/ses-1/interrupt",
            OpenCodeProtocol.interruptPath(OpenCodeApiVersion.V2, "ses-1"),
        )
    }

    @Test
    fun `v2 session creation carries location plan mode permissions and model`() {
        val plan = JSONObject(
            OpenCodeProtocol.createSessionBody(
                OpenCodeApiVersion.V2,
                title = "Plan",
                workspace = "/srv/app",
                permissionMode = AgentPermissionMode.PLAN,
                model = "openai/gpt-test",
            )
        )
        assertEquals("/srv/app", plan.getJSONObject("location").getString("directory"))
        assertEquals("plan", plan.getString("agent"))
        assertEquals("openai", plan.getJSONObject("model").getString("providerID"))
        assertEquals("gpt-test", plan.getJSONObject("model").getString("id"))

        val edits = JSONObject(
            OpenCodeProtocol.createSessionBody(
                OpenCodeApiVersion.V2,
                title = "Edits",
                workspace = "/srv/app",
                permissionMode = AgentPermissionMode.ACCEPT_EDITS,
                model = null,
            )
        )
        val rule = edits.getJSONArray("permissions").getJSONObject(0)
        assertEquals("edit", rule.getString("action"))
        assertEquals("*", rule.getString("resource"))
        assertEquals("allow", rule.getString("effect"))
    }

    @Test
    fun `v1 creation stays within the older schema`() {
        val body = JSONObject(
            OpenCodeProtocol.createSessionBody(
                OpenCodeApiVersion.V1,
                title = "Legacy",
                workspace = "/srv/app",
                permissionMode = AgentPermissionMode.PLAN,
                model = "openai/gpt-test",
            )
        )
        assertEquals("Legacy", body.getString("title"))
        assertFalse(body.has("location"))
        assertFalse(body.has("agent"))
        assertFalse(body.has("model"))
    }

    @Test
    fun `prompts use the right body shape and v1 model shape`() {
        val v1 = JSONObject(OpenCodeProtocol.promptBody(OpenCodeApiVersion.V1, "hello", "openai/gpt-test"))
        assertEquals("hello", v1.getJSONArray("parts").getJSONObject(0).getString("text"))
        assertEquals("openai", v1.getJSONObject("model").getString("providerID"))
        assertEquals("gpt-test", v1.getJSONObject("model").getString("modelID"))

        val v2 = JSONObject(OpenCodeProtocol.promptBody(OpenCodeApiVersion.V2, "hello", "openai/gpt-test"))
        assertEquals("hello", v2.getString("text"))
        assertFalse(v2.has("parts"))
        assertFalse(v2.has("model"))
    }

    @Test
    fun `permission replies use response on v1 and decision on v2`() {
        val v1 = JSONObject(
            OpenCodeProtocol.permissionReplyBody(OpenCodeApiVersion.V1, ApprovalDecision.ALLOW_SESSION)
        )
        assertEquals("always", v1.getString("response"))
        val v2 = JSONObject(
            OpenCodeProtocol.permissionReplyBody(OpenCodeApiVersion.V2, ApprovalDecision.DENY)
        )
        assertEquals("reject", v2.getString("decision"))
        assertEquals(
            "/session/ses-1/permissions/per-1",
            OpenCodeProtocol.permissionReplyPath(OpenCodeApiVersion.V1, "ses-1", "per-1"),
        )
        assertEquals(
            "/api/session/ses-1/permission/per-1/reply",
            OpenCodeProtocol.permissionReplyPath(OpenCodeApiVersion.V2, "ses-1", "per-1"),
        )
    }

    @Test
    fun `model refs require provider slash model`() {
        val ref = OpenCodeProtocol.modelRef("openai/gpt-test")
        assertEquals("openai", ref?.getString("providerID"))
        assertEquals("gpt-test", ref?.getString("id"))
        assertNull(OpenCodeProtocol.modelRef("gpt-test"))
        assertNull(OpenCodeProtocol.modelRef("openai/"))
        assertNull(OpenCodeProtocol.v1ModelRef(null))
    }

    @Test
    fun `v2 create response is wrapped and v1 is direct`() {
        assertEquals(
            "ses-1",
            OpenCodeProtocol.sessionIdFromCreateResponse(
                OpenCodeApiVersion.V2,
                JSONObject().apply {
                    put("data", JSONObject().apply { put("id", "ses-1") })
                },
            ),
        )
        assertEquals(
            "ses-2",
            OpenCodeProtocol.sessionIdFromCreateResponse(
                OpenCodeApiVersion.V1,
                JSONObject().apply { put("id", "ses-2") },
            ),
        )
    }

    @Test
    fun `v2 streaming text and tool events are normalized`() {
        val text = parseV2(
            """{"type":"session.text.delta","data":{"sessionID":"ses-1","delta":"hello"}}"""
        )
        assertEquals("hello", (text.single() as AgentEvent.AssistantDelta).text)

        val ended = parseV2(
            """{"type":"session.text.ended","data":{"sessionID":"ses-1","text":"hello world"}}"""
        )
        assertEquals("hello world", (ended.single() as AgentEvent.AssistantMessage).text)

        val reasoning = parseV2(
            """{"type":"session.reasoning.delta","data":{"sessionID":"ses-1","delta":"why"}}"""
        )
        assertEquals("why", (reasoning.single() as AgentEvent.ReasoningDelta).text)
    }

    @Test
    fun `v2 tool input ended replaces the accumulated JSON`() {
        val events = parseV2(
            """{"type":"session.tool.input.ended","data":{"sessionID":"ses-1","id":"call-1","text":"{\"command\":\"pytest\"}"}}"""
        )
        val started = events.single() as AgentEvent.ToolStarted
        assertEquals("call-1", started.toolId)
        assertEquals("{\"command\":\"pytest\"}", started.input)
    }

    @Test
    fun `v2 status retry uses the structured error and tool called preserves the known name`() {
        val retry = parseV2(
            """{"type":"session.retry.scheduled","data":{"sessionID":"ses-1","attempt":2,"error":{"type":"rate_limit","message":"overloaded"}}}"""
        )
        val status = retry.single() as AgentEvent.Status
        assertEquals(AgentStatusKind.OPENCODE_RETRY, status.kind)
        assertEquals("2", status.arg1)
        assertEquals("overloaded", status.arg2)
        assertEquals("OpenCode retry 2: overloaded", status.text)

        val called = parseV2(
            """{"type":"session.tool.called","data":{"sessionID":"ses-1","id":"call-1","input":{"command":"pytest"},"executed":true}}"""
        )
        val started = called.single() as AgentEvent.ToolStarted
        assertEquals("", started.name)
        assertEquals("{\"command\":\"pytest\"}", started.input)
    }

    @Test
    fun `v2 session status events terminate or report the turn`() {
        val idle = parseV2(
            """{"type":"session.status","data":{"sessionID":"ses-1","status":{"type":"idle"}}}"""
        )
        assertEquals("idle", (idle.single() as AgentEvent.TurnFinished).status)

        val busy = parseV2(
            """{"type":"session.status","data":{"sessionID":"ses-1","status":{"type":"busy"}}}"""
        )
        assertEquals(AgentStatusKind.OPENCODE_RUNNING, (busy.single() as AgentEvent.Status).kind)

        val retry = parseV2(
            """{"type":"session.status","data":{"sessionID":"ses-1","status":{"type":"retry","attempt":3,"message":"rate limited"}}}"""
        )
        val status = retry.single() as AgentEvent.Status
        assertEquals(AgentStatusKind.OPENCODE_RETRY, status.kind)
        assertEquals("3", status.arg1)
        assertEquals("rate limited", status.arg2)
    }

    @Test
    fun `v2 tool success and failure are terminal and replace output`() {
        val success = parseV2(
            """{"type":"session.tool.success","data":{"sessionID":"ses-1","id":"call-1","content":[{"type":"text","text":"ok"}]}}"""
        )
        val output = success.first { it is AgentEvent.ToolOutput } as AgentEvent.ToolOutput
        assertEquals("ok", output.text)
        assertTrue(output.replace)
        assertEquals("completed", (success.last() as AgentEvent.ToolFinished).status)

        val failed = parseV2(
            """{"type":"session.tool.failed","data":{"sessionID":"ses-1","id":"call-2","error":{"message":"boom"}}}"""
        )
        assertEquals("boom", (failed.first() as AgentEvent.ToolOutput).text)
        assertEquals("failed", (failed.last() as AgentEvent.ToolFinished).status)
    }

    @Test
    fun `v2 execution boundaries and permissions are normalized`() {
        val started = parseV2(
            """{"type":"session.execution.started","data":{"sessionID":"ses-1"}}"""
        )
        assertTrue(started.single() is AgentEvent.Status)

        val succeeded = parseV2(
            """{"type":"session.execution.succeeded","data":{"sessionID":"ses-1"}}"""
        )
        assertEquals("succeeded", (succeeded.single() as AgentEvent.TurnFinished).status)

        val asked = parseV2(
            """{"type":"permission.asked","data":{"id":"per-1","sessionID":"ses-1","action":"bash","resources":["pytest"],"message":"Run tests"}}"""
        )
        val approval = (asked.single() as AgentEvent.ApprovalRequest).approval
        assertEquals("per-1", approval.id)
        assertEquals("bash", approval.toolName)
        assertEquals("Run tests", approval.description)
        assertEquals(listOf("pytest"), approval.suggestions)
        assertFalse(approval.allowSession)

        val replied = parseV2(
            """{"type":"permission.replied","data":{"sessionID":"ses-1","requestID":"per-1","reply":"always"}}"""
        )
        val resolved = replied.single() as AgentEvent.ApprovalResolved
        assertEquals("per-1", resolved.approvalId)
        assertEquals(ApprovalDecision.ALLOW_SESSION, resolved.decision)
    }

    @Test
    fun `v1 tool parts and permissions are normalized`() {
        val tool = parseV1(
            """
            {"type":"message.part.updated","properties":{"part":{
              "type":"tool","callID":"call-1","tool":"bash","state":{
                "status":"completed","input":{"command":"pytest"},"output":"ok"
              }
            }}}
            """.trimIndent()
        )
        val output = tool.first { it is AgentEvent.ToolOutput } as AgentEvent.ToolOutput
        assertEquals("ok", output.text)
        assertTrue(output.replace)
        assertEquals("completed", (tool.last() as AgentEvent.ToolFinished).status)

        val asked = parseV1(
            """
            {"type":"permission.asked","properties":{
              "id":"per-1","sessionID":"ses-1","permission":"bash","patterns":["pytest"],
              "tool":{"messageID":"msg-1","callID":"call-1"}
            }}
            """.trimIndent()
        )
        val approval = (asked.single() as AgentEvent.ApprovalRequest).approval
        assertEquals("per-1", approval.id)
        assertEquals("bash", approval.toolName)
        assertEquals(listOf("pytest"), approval.suggestions)
        assertFalse(approval.allowSession)

        val replied = parseV1(
            """{"type":"permission.replied","properties":{"requestID":"per-1","reply":"always"}}"""
        )
        assertEquals(ApprovalDecision.ALLOW_SESSION, (replied.single() as AgentEvent.ApprovalResolved).decision)
    }

    @Test
    fun `v2 step and compaction failures are non-terminal`() {
        val step = parseV2(
            """{"type":"session.step.failed","data":{"sessionID":"ses-1","error":{"message":"retry me"}}}"""
        )
        assertFalse((step.single() as AgentEvent.Error).terminal)
        val compaction = parseV2(
            """{"type":"session.compaction.failed","data":{"sessionID":"ses-1","error":{"message":"compact failed"}}}"""
        )
        assertFalse((compaction.single() as AgentEvent.Error).terminal)
    }

    @Test
    fun `v1 idle and error events terminate a turn`() {
        val idle = parseV1(
            """{"type":"session.status","properties":{"status":{"type":"idle"}}}"""
        )
        assertEquals("idle", (idle.single() as AgentEvent.TurnFinished).status)
        val error = parseV1(
            """{"type":"session.error","properties":{"error":{"message":"boom"}}}"""
        )
        assertEquals("boom", (error.single() as AgentEvent.Error).message)
    }

    @Test
    fun `OpenCode only offers a session grant when the request is saveable`() {
        val v2 = parseV2(
            """{"type":"permission.asked","data":{"id":"per-2","sessionID":"ses-1","action":"bash","resources":["pytest"],"save":["pytest"]}}"""
        )
        val v2Approval = (v2.single() as AgentEvent.ApprovalRequest).approval
        assertTrue(v2Approval.allowSession)
        assertEquals(listOf("pytest"), v2Approval.suggestions)

        val v1 = parseV1(
            """{"type":"permission.asked","properties":{"id":"per-3","sessionID":"ses-1","permission":"bash","patterns":["pytest"],"always":["pytest"]}}"""
        )
        val v1Approval = (v1.single() as AgentEvent.ApprovalRequest).approval
        assertTrue(v1Approval.allowSession)
        assertEquals(listOf("pytest"), v1Approval.suggestions)
    }

    @Test
    fun `v2 form paths and typed reply body`() {
        assertEquals(
            "/api/session/ses-1/form",
            OpenCodeProtocol.formListPath(OpenCodeApiVersion.V2, "ses-1"),
        )
        assertNull(OpenCodeProtocol.formListPath(OpenCodeApiVersion.V1, "ses-1"))
        assertEquals(
            "/api/session/ses-1/form/frm_1/reply",
            OpenCodeProtocol.formReplyPath(OpenCodeApiVersion.V2, "ses-1", "frm_1"),
        )
        assertNull(OpenCodeProtocol.formReplyPath(OpenCodeApiVersion.V1, "ses-1", "frm_1"))
        assertEquals(
            "/api/session/ses-1/form/frm_1",
            OpenCodeProtocol.formCancelPath(OpenCodeApiVersion.V2, "ses-1", "frm_1"),
        )
        assertEquals(
            "/api/session/ses-1/form/frm_1?message=Cancelled%20in%20ScreenLink",
            OpenCodeProtocol.formCancelPath(
                OpenCodeApiVersion.V2,
                "ses-1",
                "frm_1",
                "Cancelled in ScreenLink",
            ),
        )
        assertNull(
            OpenCodeProtocol.formCancelPath(OpenCodeApiVersion.V1, "ses-1", "frm_1")
        )

        val answer = JSONObject(
            OpenCodeProtocol.formReplyBody(
                mapOf(
                    "q0" to AgentFormValue.Text("answer"),
                    "q1" to AgentFormValue.Selections(listOf("a", "b")),
                    "q2" to AgentFormValue.NumberValue(2.0),
                    "q3" to AgentFormValue.BooleanValue(true),
                )
            )
        ).getJSONObject("answer")
        assertEquals("answer", answer.getString("q0"))
        assertEquals(2, answer.getJSONArray("q1").length())
        assertEquals(2.0, answer.getDouble("q2"))
        assertTrue(answer.getBoolean("q3"))
    }

    @Test
    fun `permission list paths are version specific`() {
        assertEquals(
            "/permission",
            OpenCodeProtocol.permissionListPath(OpenCodeApiVersion.V1, "ses-1"),
        )
        assertEquals(
            "/api/session/ses-1/permission",
            OpenCodeProtocol.permissionListPath(OpenCodeApiVersion.V2, "ses-1"),
        )
    }

    @Test
    fun `v2 form created becomes a form approval`() {
        val events = parseV2(
            """
            {"type":"form.created","data":{"form":{
              "id":"frm_1","sessionID":"ses-1","title":"Questions",
              "metadata":{"kind":"question","message":"Pick one"},
              "fields":[
                {"key":"q0","type":"string","title":"Target","description":"Which?",
                 "required":true,"options":[{"value":"a","label":"A","description":"first"}],
                 "custom":true,"default":"a","minLength":1,"maxLength":10,"placeholder":"a"},
                {"key":"q1","type":"multiselect","options":[{"value":"x","label":"X"}],
                 "custom":true,"default":["x","y"]},
                {"key":"q2","type":"integer","minimum":1,"maximum":10,"default":2},
                {"key":"q3","type":"boolean","default":true},
                {"key":"q4","type":"external","url":"https://example.com/auth","title":"Auth"},
                {"key":"q5","type":"string","when":[{"key":"q3","op":"eq","value":true}]}
              ]
            }}}
            """.trimIndent()
        )
        val approval = (events.single() as AgentEvent.ApprovalRequest).approval
        assertEquals("frm_1", approval.id)
        assertEquals("Questions", approval.title)
        assertEquals("Pick one", approval.description)
        assertEquals(AgentApprovalKind.FORM, approval.kind)
        assertFalse(approval.allowSession)
        val form = approval.form!!
        assertEquals("frm_1", form.id)
        assertEquals("Pick one", form.message)
        assertEquals(6, form.fields.size)
        val string = form.fields[0]
        assertEquals(AgentFormFieldType.STRING, string.type)
        assertEquals(listOf(AgentFormOption("a", "A", "first")), string.options)
        assertTrue(string.custom)
        assertEquals(AgentFormValue.Text("a"), string.defaultValue)
        val multi = form.fields[1]
        assertEquals(AgentFormFieldType.MULTISELECT, multi.type)
        assertEquals(AgentFormValue.Selections(listOf("x", "y")), multi.defaultValue)
        assertEquals(AgentFormValue.NumberValue(2.0), form.fields[2].defaultValue)
        assertEquals(AgentFormValue.BooleanValue(true), form.fields[3].defaultValue)
        assertEquals("https://example.com/auth", form.fields[4].url)
        assertEquals(
            listOf(
                AgentFormCondition(
                    key = "q3",
                    op = AgentFormConditionOp.EQ,
                    value = AgentFormValue.BooleanValue(true),
                )
            ),
            form.fields[5].conditions,
        )
    }

    @Test
    fun `form replied and cancelled resolve without inventing a decision`() {
        val replied = parseV2(
            """{"type":"form.replied","data":{"id":"frm_1","sessionID":"ses-1","answer":{"q0":"a"}}}"""
        ).single() as AgentEvent.ApprovalResolved
        assertEquals("frm_1", replied.approvalId)
        assertNull(replied.decision)
        assertFalse(replied.byUser)

        val cancelled = parseV2(
            """{"type":"form.cancelled","data":{"id":"frm_2","sessionID":"ses-1"}}"""
        ).single() as AgentEvent.ApprovalResolved
        assertEquals("frm_2", cancelled.approvalId)
        assertNull(cancelled.decision)
    }

    @Test
    fun `an unsupported form is reported for cancellation instead of rendered`() {
        val events = parseV2(
            """{"type":"form.created","data":{"form":{"id":"frm_bad","sessionID":"ses-1","title":"Bad","fields":[{"key":"x","type":"mystery"}]}}}"""
        )
        val status = events.single() as AgentEvent.Status
        assertEquals(AgentStatusKind.OPENCODE_FORM_UNSUPPORTED, status.kind)
        assertEquals("frm_bad", status.arg1)
        assertTrue(status.arg2!!.contains("unknown field type"))
    }

    private fun unsupportedForm(json: String): OpenCodeProtocol.FormParse.Unsupported {
        val parsed = OpenCodeProtocol.parseForm(JSONObject(json))
        return parsed as OpenCodeProtocol.FormParse.Unsupported
    }

    @Test
    fun `parseForm rejects forms that cannot be answered safely`() {
        assertTrue(
            unsupportedForm(
                """{"id":"frm_1","title":"T","fields":[]}"""
            ).detail.contains("no fields")
        )
        assertTrue(
            unsupportedForm(
                """{"id":"frm_1","title":"T","fields":[{"key":"a","type":"mystery"}]}"""
            ).detail.contains("unknown field type")
        )
        assertTrue(
            unsupportedForm(
                """{"id":"frm_1","title":"T","fields":[{"key":"a","type":"external","url":"file:///etc/passwd"}]}"""
            ).detail.contains("safe http(s)")
        )
        assertTrue(
            unsupportedForm(
                """{"id":"frm_1","title":"T","fields":[{"key":"a","type":"string"},{"key":"a","type":"boolean"}]}"""
            ).detail.contains("duplicate")
        )
        assertTrue(
            unsupportedForm(
                """{"id":"frm_1","title":"T","fields":[{"key":"a","type":"string","when":[{"key":"b","op":"eq","value":"x"}]},{"key":"b","type":"string"}]}"""
            ).detail.contains("later field")
        )
        assertTrue(
            unsupportedForm(
                """{"id":"frm_1","title":"T","fields":[{"key":"a","type":"boolean"},{"key":"b","type":"string","when":[{"key":"a","op":"eq","value":"x"}]}]}"""
            ).detail.contains("wrong value type")
        )
        assertTrue(
            unsupportedForm(
                """{"id":"frm_1","title":"T","fields":[{"key":"a","type":"string","when":[{"key":"a","op":"eq","value":"x"}]}]}"""
            ).detail.contains("unknown or later")
        )
        assertTrue(
            unsupportedForm(
                """{"id":"frm_1","title":"T","fields":[{"key":"a","type":"string","options":[],"custom":false}]}"""
            ).detail.contains("no options")
        )
        assertTrue(
            unsupportedForm(
                """{"id":"frm_1","title":"T","fields":[{"key":"a","type":"multiselect","options":[],"custom":false}]}"""
            ).detail.contains("no options")
        )
        assertTrue(
            unsupportedForm(
                """{"id":"frm_1","title":"T","fields":[{"key":"a","type":"string","hidden":true,"options":[{"value":"x","label":"X"}],"default":"y"}]}"""
            ).detail.contains("invalid default")
        )
    }

    @Test
    fun `parseForm caps fields options and conditions`() {
        val options = org.json.JSONArray()
        repeat(40) { i ->
            options.put(JSONObject().apply {
                put("value", "v$i")
                put("label", "L$i")
            })
        }
        val conditions = org.json.JSONArray()
        repeat(20) { i ->
            conditions.put(JSONObject().apply {
                put("key", "flag")
                put("op", "eq")
                put("value", true)
            })
        }
        val fields = org.json.JSONArray()
        repeat(40) { i ->
            fields.put(JSONObject().apply {
                put("key", "f$i")
                put("type", "multiselect")
                put("options", options)
                put("when", conditions)
            })
        }
        val parsed = OpenCodeProtocol.parseForm(
            JSONObject().apply {
                put("id", "frm_big")
                put("title", "Big")
                put("fields", fields)
            }
        )
        assertTrue(parsed is OpenCodeProtocol.FormParse.Unsupported)
    }

    @Test
    fun `event session ids include the nested form owner`() {
        assertEquals(
            "ses-1",
            OpenCodeProtocol.eventSessionId(
                JSONObject("""{"type":"form.created","data":{"form":{"sessionID":"ses-1"}}}""")
            ),
        )
        assertEquals(
            "ses-2",
            OpenCodeProtocol.eventSessionId(
                JSONObject("""{"type":"permission.asked","data":{"sessionID":"ses-2"}}""")
            ),
        )
        assertEquals(
            "ses-3",
            OpenCodeProtocol.eventSessionId(
                JSONObject("""{"type":"session.idle","properties":{"sessionID":"ses-3"}}""")
            ),
        )
        assertNull(
            OpenCodeProtocol.eventSessionId(
                JSONObject("""{"type":"server.connected"}""")
            )
        )
    }

    @Test
    fun `permission hydration understands both request shapes`() {
        val v2 = OpenCodeProtocol.permissionRequestFromJson(
            JSONObject(
                """{"id":"per-9","sessionID":"ses-1","action":"bash","resources":["pytest"],"save":["pytest"],"metadata":{"command":"pytest -q"},"message":"Run the suite"}"""
            )
        )
        assertNotNull(v2)
        assertEquals("bash", v2!!.toolName)
        assertEquals("pytest -q", v2.command)
        assertEquals("Run the suite", v2.description)
        assertEquals(listOf("pytest"), v2.suggestions)
        assertTrue(v2.allowSession)

        val v1 = OpenCodeProtocol.permissionRequestFromJson(
            JSONObject(
                """{"id":"per-10","sessionID":"ses-1","permission":"edit","patterns":["src/*"],"always":["src/*"]}"""
            )
        )
        assertNotNull(v1)
        assertEquals("edit", v1!!.toolName)
        assertEquals(listOf("src/*"), v1.suggestions)
        assertTrue(v1.allowSession)
    }

    @Test
    fun `session model is read from both API versions`() {
        val v1 = JSONObject(
            """{"id":"ses-1","model":{"providerID":"anthropic","id":"claude-test"}}"""
        )
        assertEquals(
            "anthropic/claude-test",
            OpenCodeProtocol.sessionModelFromResponse(OpenCodeApiVersion.V1, v1),
        )
        val v2 = JSONObject(
            """{"data":{"id":"ses-1","model":{"providerID":"anthropic","id":"claude-test"}}}"""
        )
        assertEquals(
            "anthropic/claude-test",
            OpenCodeProtocol.sessionModelFromResponse(OpenCodeApiVersion.V2, v2),
        )
        assertNull(OpenCodeProtocol.sessionModelFromResponse(OpenCodeApiVersion.V2, JSONObject()))
    }

    @Test
    fun `an empty catalogue is re-read because the server starts cold`() {
        // Measured against opencode v2.4.2: the first ~2s of answers on the
        // catalogue route are HTTP 200 with `data: []`.
        var calls = 0
        val pauses = mutableListOf<Long>()
        val models = runBlocking {
            OpenCodeProtocol.modelsWithRetry(pause = { pauses += it }) {
                calls++
                JSONObject(
                    if (calls == 1) """{"data":[],"location":{"directory":"/x"}}"""
                    else """{"data":[{"id":"m","modelID":"m","providerID":"p","name":"M"}]}"""
                )
            }
        }
        assertEquals(listOf("p/m"), models.map { it.ref })
        assertEquals(1, calls - 1)
        assertTrue(pauses.single() > 0)
    }

    @Test
    fun `the catalogue retry is bounded`() {
        var calls = 0
        val models = runBlocking {
            OpenCodeProtocol.modelsWithRetry(pause = { }) {
                calls++
                JSONObject("""{"data":[]}""")
            }
        }
        assertTrue(models.isEmpty())
        assertEquals(3, calls)
    }

    @Test
    fun `a failing retry does not erase an answer or throw`() {
        var calls = 0
        val models = runBlocking {
            OpenCodeProtocol.modelsWithRetry(pause = { }) {
                calls++
                if (calls == 1) {
                    JSONObject("""{"data":[{"id":"m","modelID":"m","providerID":"p"}]}""")
                } else {
                    throw AgentException("HTTP 500")
                }
            }
        }
        assertEquals(listOf("p/m"), models.map { it.ref })
        assertEquals(1, calls)
    }

    @Test
    fun `the first catalogue read still reports a transport failure`() {
        val failure = runCatching {
            runBlocking {
                OpenCodeProtocol.modelsWithRetry(pause = { }) {
                    throw AgentException("OpenCode HTTP 500")
                }
            }
        }.exceptionOrNull()
        assertTrue(failure is AgentException)
    }

    @Test
    fun `the v2 catalogue carries each model's context window`() {
        val body = JSONObject(
            """
            {"data":[
              {"id":"m1","providerID":"p","name":"One","limit":{"context":1048576,"output":65536}},
              {"id":"m2","providerID":"p","limit":{"context":0}},
              {"id":"m3","providerID":"p"}
            ]}
            """.trimIndent()
        )
        val models = OpenCodeProtocol.modelsFromResponse(body)
        assertEquals(1_048_576L, models[0].contextWindow)
        // A non-positive or missing window stays null: the percentage is only
        // ever shown against a window the server itself reported.
        assertNull(models[1].contextWindow)
        assertNull(models[2].contextWindow)
    }

    @Test
    fun `a v1 entry is read defensively for a window it may carry`() {
        val body = JSONObject(
            """
            {"providers":[{"id":"anthropic","models":{"claude":{"name":"Claude","contextWindow":200000}}}] }
            """.trimIndent()
        )
        val models = OpenCodeProtocol.modelsFromResponse(body)
        assertEquals("anthropic/claude", models.single().ref)
        assertEquals(200_000L, models.single().contextWindow)
    }

    @Test
    fun `turn usage accumulates steps and keeps the last step as the context`() {
        val tracker = OpenCodeTurnUsage()
        tracker.onEvent("session.execution.started", JSONObject("""{"sessionID":"s"}"""))
        tracker.onEvent(
            "session.step.started",
            JSONObject("""{"model":{"id":"deepseek-v4.1-flash","providerID":"homelab"}}"""),
        )
        tracker.onEvent(
            "session.step.ended",
            JSONObject(
                """{"tokens":{"input":6712,"output":2,"cache":{"read":100,"write":50}},"cost":0.01}"""
            ),
        )
        tracker.onEvent(
            "session.step.ended",
            JSONObject(
                """{"tokens":{"input":7000,"output":3,"cache":{"read":200,"write":0}},"cost":0.02}"""
            ),
        )
        val usage = tracker.toUsage(258_000)
        assertNotNull(usage)
        assertEquals(13_712L, usage!!.inputTokens)
        assertEquals(5L, usage.outputTokens)
        assertEquals(0.03, usage.costUsd!!, 1e-9)
        // The context is the last step's prompt: input plus both cache buckets.
        assertEquals(7_200L, usage.contextTokens)
        assertEquals(258_000L, usage.contextWindow)
        assertEquals("homelab/deepseek-v4.1-flash", tracker.modelRef)
    }

    @Test
    fun `the reasoning count is accumulated apart, and only when the server sends it`() {
        // OpenCode reports the model's thinking as a token count separate from
        // `output`. The turn's rate divides every generated token by the writing
        // window, which spans the reasoning rows too, so the split must survive
        // to [AgentUsage.generationTokens] or thinking turns read as too slow.
        val tracker = OpenCodeTurnUsage()
        tracker.onEvent(
            "session.step.ended",
            JSONObject("""{"tokens":{"input":10,"output":242,"reasoning":868,"cache":{"read":0,"write":0}}}"""),
        )
        tracker.onEvent(
            "session.step.ended",
            JSONObject("""{"tokens":{"input":20,"output":58,"reasoning":132,"cache":{"read":0,"write":0}}}"""),
        )
        val usage = tracker.toUsage(258_000)
        assertNotNull(usage)
        assertEquals(300L, usage!!.outputTokens)
        assertEquals(1_000L, usage.reasoningTokens)
        assertEquals(1_300L, usage.generationTokens)

        // A server that never sends the field leaves the split unknown - null,
        // not zero - and the numerator falls back to the output count alone.
        val silent = OpenCodeTurnUsage()
        silent.onEvent("session.step.ended", JSONObject("""{"tokens":{"input":5,"output":9}}"""))
        val plain = silent.toUsage(null)
        assertNull(plain!!.reasoningTokens)
        assertEquals(9L, plain.generationTokens)
    }

    @Test
    fun `a turn with no reported tokens yields no usage rather than zeros`() {
        val tracker = OpenCodeTurnUsage()
        tracker.onEvent("session.execution.started", JSONObject("{}"))
        assertNull(tracker.toUsage(258_000))
    }

    @Test
    fun `a new execution resets the previous turn's accounting`() {
        val tracker = OpenCodeTurnUsage()
        tracker.onEvent("session.step.ended", JSONObject("""{"tokens":{"input":5,"output":1}}"""))
        tracker.onEvent("session.execution.started", JSONObject("{}"))
        assertNull(tracker.toUsage(null))
    }
}
