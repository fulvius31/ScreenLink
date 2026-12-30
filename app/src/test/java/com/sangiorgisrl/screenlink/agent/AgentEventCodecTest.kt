package com.sangiorgisrl.screenlink.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AgentEventCodecTest {

    private fun roundTrip(event: AgentEvent): AgentEvent {
        val json = AgentEventCodec.toJson(event)
        return AgentEventCodec.fromJson(json) ?: error("codec returned null for $json")
    }

    @Test
    fun `a background-job snapshot round-trips with its unknown kind`() {
        val event = AgentEvent.BackgroundJobs(
            eventId = "jobs-1",
            at = 30,
            jobs = listOf(
                AgentBackgroundJob(
                    id = "job-1",
                    kind = "shell",
                    status = "running",
                    title = "Build",
                    detail = "./gradlew build",
                    startedAt = 1700000000000L,
                ),
                AgentBackgroundJob(
                    id = "job-2",
                    kind = "subagent",
                    status = "completed",
                    childSessionId = "ses-child",
                    completedAt = 2L,
                ),
                // A kind from a newer server has to survive persistence too: the
                // transcript is re-read on restart, and a dropped job would hide
                // work that is still running.
                AgentBackgroundJob(id = "job-3", kind = "music", status = "paused"),
            ),
        )
        assertEquals(event, roundTrip(event))
    }

    @Test
    fun `a command subagent snapshot keeps its append flag`() {
        val event = AgentEvent.BackgroundJobs(
            eventId = "jobs-subagents",
            at = 30,
            jobs = listOf(
                AgentBackgroundJob(
                    id = "ses-child",
                    kind = "subagent",
                    status = "completed",
                    childSessionId = "ses-child",
                    cancellable = false,
                ),
            ),
            replace = false,
        )
        assertEquals(event, roundTrip(event))
    }

    @Test
    fun `a session-derived subagent row keeps its non-cancellable flag`() {
        // /subagents rows are built from the session list, so their id is a
        // child session id with no job to cancel; losing that flag on a
        // restart would put a Cancel button on a row that cannot cancel.
        val event = AgentEvent.BackgroundJobs(
            eventId = "jobs-subagents",
            at = 30,
            jobs = listOf(
                AgentBackgroundJob(
                    id = "ses-child",
                    kind = "subagent",
                    status = "running",
                    title = "Review fix bullet 1",
                    childSessionId = "ses-child",
                    cancellable = false,
                ),
            ),
        )
        assertEquals(event, roundTrip(event))
    }

    @Test
    fun `user and assistant text round-trip`() {
        val user = AgentEvent.UserMessage(eventId = "u1", at = 10, text = "hello")
        assertEquals(user, roundTrip(user))
        val assistant = AgentEvent.AssistantMessage(eventId = "a1", at = 11, text = "done")
        assertEquals(assistant, roundTrip(assistant))
        val reasoning = AgentEvent.ReasoningMessage(eventId = "r1", at = 12, text = "why")
        assertEquals(reasoning, roundTrip(reasoning))
    }

    @Test
    fun `a reconnect history snapshot keeps its streaming flag across a restart`() {
        val streaming = AgentEvent.AssistantMessage(
            eventId = "msg_history",
            at = 13,
            text = "half an answer",
            streaming = true,
            history = true,
        )
        val decoded = roundTrip(streaming) as AgentEvent.AssistantMessage
        assertTrue(decoded.streaming)
        assertTrue(decoded.history)
        assertEquals("half an answer", decoded.text)
        val settled = AgentEvent.AssistantMessage(eventId = "msg_done", at = 14, text = "done")
        assertFalse((roundTrip(settled) as AgentEvent.AssistantMessage).streaming)
    }

    @Test
    fun `tool events preserve the final-output flag`() {
        val event = AgentEvent.ToolOutput(
            eventId = "o1",
            at = 20,
            toolId = "call-1",
            text = "full output",
            replace = true,
        )
        val decoded = roundTrip(event) as AgentEvent.ToolOutput
        assertEquals("full output", decoded.text)
        assertTrue(decoded.replace)
        val streaming = AgentEvent.ToolOutput(eventId = "o2", at = 21, toolId = "call-1", text = "chunk")
        assertFalse((roundTrip(streaming) as AgentEvent.ToolOutput).replace)
    }

    @Test
    fun `approval requests keep all display fields`() {
        val event = AgentEvent.ApprovalRequest(
            eventId = "ap-event",
            at = 30,
            approval = AgentApproval(
                id = "ap-1",
                title = "Run tests",
                description = "The suite is slow",
                toolName = "Bash",
                command = "pytest -q",
                input = "{\"timeout\":30}",
                suggestions = listOf("{\"type\":\"addRules\"}"),
                kind = AgentApprovalKind.USER_INPUT,
                questions = listOf(
                    AgentQuestion(
                        id = "q1",
                        header = "Target",
                        question = "Which environment?",
                        options = listOf(
                            AgentQuestionOption("staging", "The staging server"),
                        ),
                        isOther = true,
                        multiSelect = true,
                    )
                ),
                allowSession = false,
            ),
        )
        val decoded = roundTrip(event) as AgentEvent.ApprovalRequest
        assertEquals(event.approval, decoded.approval)
    }

    @Test
    fun `an answered approval keeps its decision`() {
        val event = AgentEvent.ApprovalResolved(
            eventId = "resolved",
            at = 40,
            approvalId = "ap-1",
            decision = ApprovalDecision.ALLOW_SESSION,
            byUser = true,
        )
        val decoded = roundTrip(event) as AgentEvent.ApprovalResolved
        assertEquals("ap-1", decoded.approvalId)
        assertEquals(ApprovalDecision.ALLOW_SESSION, decoded.decision)
        assertTrue(decoded.byUser)
    }

    @Test
    fun `non-finite usage cost does not break persistence`() {
        val event = AgentEvent.TurnFinished(
            eventId = "t1",
            at = 50,
            status = "completed",
            usage = AgentUsage(costUsd = Double.POSITIVE_INFINITY),
        )
        val decoded = roundTrip(event) as AgentEvent.TurnFinished
        assertNull(decoded.usage!!.costUsd)
    }

    @Test
    fun `a split reasoning count survives persistence so replays keep the rate`() {
        // The exact rate is recomputed from the persisted boundary on every
        // replay, so the reasoning half of the numerator has to round-trip: a
        // restart that dropped it would silently slow every thinking turn down.
        val event = AgentEvent.TurnFinished(
            eventId = "t2",
            at = 60,
            status = "completed",
            usage = AgentUsage(
                inputTokens = 500,
                outputTokens = 200,
                reasoningTokens = 800,
                contextTokens = 700,
                contextWindow = 258_000,
            ),
        )
        val decoded = roundTrip(event) as AgentEvent.TurnFinished
        assertEquals(event.usage, decoded.usage)
        assertEquals(1_000L, decoded.usage!!.generationTokens)
        // A boundary without the split keeps reporting null, not zero.
        val plain = AgentEvent.TurnFinished(
            eventId = "t3",
            at = 70,
            status = "completed",
            usage = AgentUsage(outputTokens = 42),
        )
        val plainDecoded = roundTrip(plain) as AgentEvent.TurnFinished
        assertNull(plainDecoded.usage!!.reasoningTokens)
    }

    @Test
    fun `a user-cancelled form resolution keeps its cancelled flag`() {
        val event = AgentEvent.ApprovalResolved(
            eventId = "cancelled",
            at = 42,
            approvalId = "frm_1",
            byUser = true,
            cancelled = true,
        )
        val decoded = roundTrip(event) as AgentEvent.ApprovalResolved
        assertEquals(event, decoded)
        assertTrue(decoded.cancelled)
    }

    @Test
    fun `a cleared approval has no invented decision`() {
        val event = AgentEvent.ApprovalResolved(
            eventId = "cleared",
            at = 41,
            approvalId = "ap-1",
        )
        val decoded = roundTrip(event) as AgentEvent.ApprovalResolved
        assertNull(decoded.decision)
    }

    @Test
    fun `a side answer round-trips with its question`() {
        // A /btw answer is in the transcript but was never part of the conversation,
        // so both halves have to survive the log: an answer without its question is
        // unreadable.
        val event = AgentEvent.Aside(
            eventId = "aside-1",
            at = 41,
            question = "what changed?",
            text = "only the mock server",
        )
        assertEquals(event, roundTrip(event))
    }

    @Test
    fun `status codes and arguments round-trip for localization`() {
        val event = AgentEvent.Status(
            eventId = "status-1",
            at = 42,
            text = "OpenCode retry 2: overloaded",
            kind = AgentStatusKind.OPENCODE_RETRY,
            arg1 = "2",
            arg2 = "overloaded",
        )
        assertEquals(event, roundTrip(event))
    }

    @Test
    fun `diffs errors turns and session identity round-trip`() {
        val diff = AgentEvent.Diff(eventId = "d1", at = 50, path = "src/App.kt", patch = "+line")
        assertEquals(diff, roundTrip(diff))

        val error = AgentEvent.Error(eventId = "e1", at = 51, message = "boom")
        assertEquals(error, roundTrip(error))

        val nonTerminal = AgentEvent.Error(
            eventId = "e2",
            at = 51,
            message = "tool denied",
            terminal = false,
        )
        assertEquals(nonTerminal, roundTrip(nonTerminal))

        val turn = AgentEvent.TurnFinished(
            eventId = "t1",
            at = 52,
            status = "completed",
            usage = AgentUsage(inputTokens = 10, outputTokens = 4, costUsd = 0.02),
        )
        assertEquals(turn, roundTrip(turn))

        val started = AgentEvent.SessionStarted(
            eventId = "s1",
            at = 53,
            remoteSessionId = "remote-1",
            model = "test-model",
        )
        assertEquals(started, roundTrip(started))
    }

    @Test
    fun `tool lifecycle round-trips`() {
        val started = AgentEvent.ToolStarted(
            eventId = "t1",
            at = 60,
            toolId = "call-1",
            name = "Bash",
            input = "{\"command\":\"pytest\"}",
        )
        assertEquals(started, roundTrip(started))
        val finished = AgentEvent.ToolFinished(
            eventId = "t2",
            at = 61,
            toolId = "call-1",
            status = "completed",
            exitCode = 0,
        )
        assertEquals(finished, roundTrip(finished))
    }

    @Test
    fun `OpenCode form approvals round-trip every field type`() {
        val form = AgentForm(
            id = "frm_1",
            title = "Sign in",
            message = "Choose how to continue",
            fields = listOf(
                AgentFormField(
                    key = "enabled",
                    type = AgentFormFieldType.BOOLEAN,
                    title = "Enabled",
                    defaultValue = AgentFormValue.BooleanValue(true),
                ),
                AgentFormField(
                    key = "name",
                    type = AgentFormFieldType.STRING,
                    title = "Name",
                    description = "Your display name",
                    required = true,
                    options = listOf(
                        AgentFormOption("alice", "Alice", "The first user"),
                    ),
                    custom = true,
                    defaultValue = AgentFormValue.Text("alice"),
                    minLength = 2,
                    maxLength = 40,
                    format = "email",
                    placeholder = "you@example.com",
                    pattern = "^[a-z]+$",
                    conditions = listOf(
                        AgentFormCondition(
                            key = "enabled",
                            op = AgentFormConditionOp.EQ,
                            value = AgentFormValue.BooleanValue(true),
                        )
                    ),
                ),
                AgentFormField(
                    key = "count",
                    type = AgentFormFieldType.INTEGER,
                    title = "Count",
                    minimum = 1.0,
                    maximum = 10.0,
                    defaultValue = AgentFormValue.NumberValue(3.0),
                ),
                AgentFormField(
                    key = "ratio",
                    type = AgentFormFieldType.NUMBER,
                    minimum = 0.0,
                    maximum = 1.0,
                    defaultValue = AgentFormValue.NumberValue(0.5),
                ),
                AgentFormField(
                    key = "tags",
                    type = AgentFormFieldType.MULTISELECT,
                    title = "Tags",
                    options = listOf(
                        AgentFormOption("a", "Alpha"),
                        AgentFormOption("b", "Beta"),
                    ),
                    custom = true,
                    minItems = 1,
                    maxItems = 3,
                    defaultValue = AgentFormValue.Selections(listOf("a", "custom")),
                ),
                AgentFormField(
                    key = "auth",
                    type = AgentFormFieldType.EXTERNAL,
                    title = "Sign in",
                    description = "Open the link",
                    url = "https://example.com/login",
                ),
                AgentFormField(
                    key = "hidden",
                    type = AgentFormFieldType.STRING,
                    title = "Hidden default",
                    hidden = true,
                    required = true,
                    defaultValue = AgentFormValue.Text("default"),
                ),
            ),
        )
        val approval = AgentApproval(
            id = form.id,
            title = form.title,
            description = form.message,
            kind = AgentApprovalKind.FORM,
            form = form,
            allowSession = false,
        )
        val event = AgentEvent.ApprovalRequest(
            eventId = "ap-event",
            at = 30,
            approval = approval,
        )
        val decoded = roundTrip(event) as AgentEvent.ApprovalRequest
        assertEquals(approval, decoded.approval)
    }

    @Test
    fun `form decoding caps hostile fields options and conditions`() {
        val fields = JSONArray()
        repeat(40) { i ->
            fields.put(
                JSONObject().apply {
                    put("key", "f$i")
                    put("type", "string")
                    put(
                        "options",
                        JSONArray().apply {
                            repeat(40) { j ->
                                put(
                                    JSONObject().apply {
                                        put("value", "v$j")
                                        put("label", "Label $j")
                                    }
                                )
                            }
                        },
                    )
                    put(
                        "when",
                        JSONArray().apply {
                            repeat(20) { j ->
                                put(
                                    JSONObject().apply {
                                        put("key", "f0")
                                        put("op", "eq")
                                        put("value", "v$j")
                                    }
                                )
                            }
                        },
                    )
                }
            )
        }
        val line = JSONObject().apply {
            put("kind", "approval_request")
            put("id", "e1")
            put("at", 1)
            put(
                "approval",
                JSONObject().apply {
                    put("id", "frm_hostile")
                    put("title", "Hostile")
                    put("approvalKind", "FORM")
                    put(
                        "form",
                        JSONObject().apply {
                            put("id", "frm_hostile")
                            put("title", "Hostile")
                            put("fields", fields)
                        }
                    )
                }
            )
        }.toString()
        val decoded = AgentEventCodec.fromJson(line) as AgentEvent.ApprovalRequest
        val form = decoded.approval.form!!
        assertEquals(32, form.fields.size)
        assertEquals(32, form.fields.first().options.size)
        assertEquals(16, form.fields.first().conditions.size)
    }

    @Test
    fun `a legacy raw form value still decodes`() {
        val line = JSONObject().apply {
            put("kind", "approval_request")
            put("id", "e1")
            put("at", 1)
            put(
                "approval",
                JSONObject().apply {
                    put("id", "frm_legacy")
                    put("title", "Legacy")
                    put("approvalKind", "FORM")
                    put(
                        "form",
                        JSONObject().apply {
                            put("id", "frm_legacy")
                            put("title", "Legacy")
                            put(
                                "fields",
                                JSONArray().put(
                                    JSONObject().apply {
                                        put("key", "text")
                                        put("type", "string")
                                        put("default", "hello")
                                    }
                                )
                            )
                        }
                    )
                }
            )
        }.toString()
        val decoded = AgentEventCodec.fromJson(line) as AgentEvent.ApprovalRequest
        assertEquals(
            AgentFormValue.Text("hello"),
            decoded.approval.form!!.fields.single().defaultValue,
        )
    }

    @Test
    fun `non-finite form constraints persist as wire strings`() {
        val form = AgentForm(
            id = "frm_inf",
            title = "Infinity",
            fields = listOf(
                AgentFormField(
                    key = "value",
                    type = AgentFormFieldType.NUMBER,
                    minimum = Double.NEGATIVE_INFINITY,
                    maximum = Double.POSITIVE_INFINITY,
                )
            ),
        )
        val decoded = roundTrip(
            AgentEvent.ApprovalRequest(
                eventId = "ap-inf",
                at = 31,
                approval = AgentApproval(
                    id = form.id,
                    title = form.title,
                    kind = AgentApprovalKind.FORM,
                    form = form,
                ),
            )
        ) as AgentEvent.ApprovalRequest
        val field = decoded.approval.form!!.fields.single()
        assertEquals(Double.NEGATIVE_INFINITY, field.minimum)
        assertEquals(Double.POSITIVE_INFINITY, field.maximum)
    }

    @Test
    fun `session metadata round-trips`() {
        val session = AgentSession(
            id = "session-1",
            connectionId = 7,
            connectionName = "build box",
            harness = AgentHarness.CLAUDE,
            workspace = "/srv/app",
            model = "claude-test",
            permissionMode = AgentPermissionMode.PLAN,
            thinkingEffort = AgentThinkingEffort.HIGH,
            remoteSessionId = "remote-1",
            title = "Claude Code",
            status = AgentSessionStatus.WAITING_APPROVAL,
            createdAt = 100,
            updatedAt = 200,
            lastError = "needs approval",
            version = "2.1.0",
            profile = "fast",
        )
        val json = AgentSessionCodec.toJson(session)
        assertEquals(session, AgentSessionCodec.fromJson(json))
    }

    @Test
    fun `a history user message round-trips with its flag`() {
        val prompt = AgentEvent.UserMessage(eventId = "msg_u", at = 10, text = "first prompt", history = true)
        val decoded = roundTrip(prompt) as AgentEvent.UserMessage
        assertTrue(decoded.history)
        assertEquals(prompt, decoded)
    }

    @Test
    fun `full-history rows round-trip with their flag on all message kinds`() {
        val user = AgentEvent.UserMessage(
            eventId = "u1", at = 1, text = "prompt", history = true, fullHistory = true,
        )
        val assistant = AgentEvent.AssistantMessage(
            eventId = "a1", at = 2, text = "reply", history = true, fullHistory = true,
        )
        val reasoning = AgentEvent.ReasoningMessage(
            eventId = "r1", at = 3, text = "thought", history = true, fullHistory = true,
        )
        assertEquals(user, roundTrip(user))
        assertEquals(assistant, roundTrip(assistant))
        assertEquals(reasoning, roundTrip(reasoning))

        // Legacy snapshots (history without fullHistory) still serialize the old shape.
        val snapshot = assistant.copy(fullHistory = false)
        val json = AgentEventCodec.toJson(snapshot)
        assertFalse(JSONObject(json).has("fullHistory"))
        assertEquals(snapshot, AgentEventCodec.fromJson(json))
    }

    @Test
    fun `a child session round-trips with its parent, and a top-level one omits it`() {
        val child = AgentSession(
            id = "child-1",
            connectionId = 7,
            connectionName = "build box",
            harness = AgentHarness.OPENCODE,
            workspace = "/srv/app",
            model = null,
            permissionMode = AgentPermissionMode.ASK,
            remoteSessionId = "ses_child",
            title = "Map repo",
            status = AgentSessionStatus.IDLE,
            createdAt = 100,
            updatedAt = 200,
            parentSessionId = "parent-1",
        )
        assertEquals(child, AgentSessionCodec.fromJson(AgentSessionCodec.toJson(child)))
        assertTrue(AgentSessionCodec.fromJson(AgentSessionCodec.toJson(child))!!.isSubagent)

        val top = child.copy(id = "top-1", remoteSessionId = null, parentSessionId = null)
        assertFalse(AgentSessionCodec.toJson(top).has("parentSessionId"))
        assertEquals(top, AgentSessionCodec.fromJson(AgentSessionCodec.toJson(top)))

        val readonly = child.copy(readOnly = true)
        assertEquals(readonly, AgentSessionCodec.fromJson(AgentSessionCodec.toJson(readonly)))
        assertFalse(AgentSessionCodec.toJson(top).has("readOnly"))

        val attached = top.copy(externalServerPort = 4096, externalServerOwnerId = "owner-1")
        assertEquals(attached, AgentSessionCodec.fromJson(AgentSessionCodec.toJson(attached)))
        assertFalse(AgentSessionCodec.toJson(top).has("externalServerPort"))
    }

    @Test
    fun `the default effort level is not written to storage`() {
        // DEFAULT means "no choice was made", so the key stays absent and an
        // older reader (or a hand-edited file) never sees a level it must guess.
        val json = AgentSessionCodec.toJson(
            AgentSession(
                id = "session-1",
                connectionId = 7,
                connectionName = "build box",
                harness = AgentHarness.OPENCODE,
                workspace = "/srv/app",
                model = null,
                permissionMode = AgentPermissionMode.ASK,
                remoteSessionId = null,
                title = "OpenCode",
                status = AgentSessionStatus.IDLE,
                createdAt = 100,
                updatedAt = 200,
            )
        )
        assertFalse(json.has("thinkingEffort"))
        assertEquals(
            AgentThinkingEffort.DEFAULT,
            AgentSessionCodec.fromJson(json)?.thinkingEffort,
        )
    }

    @Test
    fun `a model picker round-trips so a tapped id survives a restart`() {
        val event = AgentEvent.ModelChoices(
            eventId = "m1",
            at = 30,
            models = listOf(
                AgentModelChoice(id = "homelab/qwen3.8-flash", label = "Qwen3.8 Flash"),
                AgentModelChoice(id = "sonnet", label = "Sonnet", description = "Balanced"),
            ),
            current = "sonnet",
        )
        val decoded = roundTrip(event) as AgentEvent.ModelChoices
        // The id is what the composer sends back to the harness, so it must be
        // byte-identical after a persistence round-trip.
        assertEquals(listOf("homelab/qwen3.8-flash", "sonnet"), decoded.models.map { it.id })
        assertEquals("Balanced", decoded.models[1].description)
        assertEquals("sonnet", decoded.current)
    }

    @Test
    fun `a model picker without a usable array decodes as an empty catalogue`() {
        val decoded = AgentEventCodec.fromJson(
            """{"kind":"model_choices","id":"m1","at":1,"current":"x"}"""
        ) as AgentEvent.ModelChoices
        assertTrue(decoded.models.isEmpty())
        assertEquals("x", decoded.current)

        // Entries without an id cannot be tapped into a command, so they are dropped.
        val partial = AgentEventCodec.fromJson(
            """{"kind":"model_choices","id":"m2","at":1,"models":[{"label":"no id"},{"id":"ok"}]}"""
        ) as AgentEvent.ModelChoices
        assertEquals(listOf("ok"), partial.models.map { it.id })
    }

    @Test
    fun `malformed or unknown lines are ignored`() {
        assertNull(AgentEventCodec.fromJson("not json"))
        assertNull(AgentEventCodec.fromJson("""{"kind":"future_event"}"""))
    }

    @Test
    fun `context usage round-trips`() {
        val turn = AgentEvent.TurnFinished(
            eventId = "t1",
            at = 52,
            status = "completed",
            usage = AgentUsage(
                inputTokens = 10,
                outputTokens = 4,
                contextTokens = 6_271,
                contextWindow = 258_400,
            ),
        )
        assertEquals(turn, roundTrip(turn))
    }
}
