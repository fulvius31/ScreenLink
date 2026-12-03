package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AgentTimelineTest {

    private fun apply(vararg events: AgentEvent): AgentTimeline {
        var timeline = AgentTimeline()
        events.forEach { timeline = timeline.apply(it) }
        return timeline
    }

    @Test
    fun `assistant deltas coalesce into one streaming message`() {
        val timeline = apply(
            AgentEvent.AssistantDelta(eventId = "a1", at = 1, text = "Hel"),
            AgentEvent.AssistantDelta(eventId = "a2", at = 2, text = "lo"),
        )
        assertEquals(1, timeline.entries.size)
        val message = timeline.entries.single() as AgentTimelineEntry.AssistantMessage
        assertEquals("Hello", message.text)
        assertTrue(message.streaming)
        assertTrue(timeline.isStreaming)
    }

    @Test
    fun `the final assistant message settles the stream and is not duplicated`() {
        val timeline = apply(
            AgentEvent.AssistantDelta(eventId = "a1", at = 1, text = "Hel"),
            AgentEvent.AssistantDelta(eventId = "a2", at = 2, text = "lo"),
            AgentEvent.AssistantMessage(eventId = "a3", at = 3, text = "Hello"),
        )
        assertEquals(1, timeline.entries.size)
        val message = timeline.entries.single() as AgentTimelineEntry.AssistantMessage
        assertEquals("Hello", message.text)
        assertFalse(message.streaming)
        assertFalse(timeline.isStreaming)
    }

    @Test
    fun `reasoning deltas coalesce and settle`() {
        val timeline = apply(
            AgentEvent.ReasoningDelta(eventId = "r1", at = 1, text = "think"),
            AgentEvent.ReasoningDelta(eventId = "r2", at = 2, text = "ing"),
            AgentEvent.ReasoningMessage(eventId = "r3", at = 3, text = "thinking"),
        )
        assertEquals(1, timeline.entries.size)
        val message = timeline.entries.single() as AgentTimelineEntry.ReasoningMessage
        assertEquals("thinking", message.text)
        assertFalse(message.streaming)
    }

    @Test
    fun `a tool call accumulates input and output and finishes once`() {
        val timeline = apply(
            AgentEvent.ToolStarted(eventId = "t1", at = 1, toolId = "call-1", name = "shell"),
            AgentEvent.ToolInputDelta(eventId = "t2", at = 2, toolId = "call-1", text = "{\"cmd\":"),
            AgentEvent.ToolInputDelta(eventId = "t3", at = 3, toolId = "call-1", text = "\"ls\"}"),
            AgentEvent.ToolOutput(eventId = "t4", at = 4, toolId = "call-1", text = "one\n"),
            AgentEvent.ToolOutput(eventId = "t5", at = 5, toolId = "call-1", text = "two\n"),
            AgentEvent.ToolFinished(eventId = "t6", at = 6, toolId = "call-1", status = "completed", exitCode = 0),
        )
        val tool = timeline.entries.single() as AgentTimelineEntry.ToolCall
        assertEquals("{\"cmd\":\"ls\"}", tool.input)
        assertEquals("one\ntwo\n", tool.output)
        assertEquals("completed", tool.status)
        assertEquals(0, tool.exitCode)
    }

    @Test
    fun `a final tool output replaces rather than duplicates streamed output`() {
        val timeline = apply(
            AgentEvent.ToolStarted(eventId = "t1", at = 1, toolId = "call-1", name = "shell"),
            AgentEvent.ToolOutput(eventId = "t2", at = 2, toolId = "call-1", text = "partial"),
            AgentEvent.ToolOutput(eventId = "t3", at = 3, toolId = "call-1", text = "partial done", replace = true),
            AgentEvent.ToolFinished(eventId = "t4", at = 4, toolId = "call-1", status = "completed"),
        )
        val tool = timeline.entries.single() as AgentTimelineEntry.ToolCall
        assertEquals("partial done", tool.output)
    }

    @Test
    fun `approval requests stay pending until an answer or a turn boundary`() {
        val approval = AgentApproval(id = "ap-1", title = "Run tests", command = "pytest")
        var timeline = apply(
            AgentEvent.ApprovalRequest(eventId = "a1", at = 1, approval = approval),
        )
        assertEquals(1, timeline.pendingApprovals.size)

        timeline = timeline.apply(
            AgentEvent.ApprovalResolved(
                eventId = "a2",
                at = 2,
                approvalId = "ap-1",
                decision = ApprovalDecision.ALLOW_ONCE,
            )
        )
        assertTrue(timeline.pendingApprovals.isEmpty())
        val resolved = timeline.entries.single() as AgentTimelineEntry.Approval
        assertTrue(resolved.resolved)
        assertEquals(ApprovalDecision.ALLOW_ONCE, resolved.decision)
    }

    @Test
    fun `a server-cleared approval can be re-armed by a re-emitted request`() {
        var timeline = apply(
            AgentEvent.ApprovalRequest(
                eventId = "a1",
                at = 1,
                approval = AgentApproval(id = "ap-1", title = "Run tests"),
            ),
            AgentEvent.ApprovalResolved(eventId = "a2", at = 2, approvalId = "ap-1"),
            AgentEvent.ApprovalRequest(
                eventId = "a3",
                at = 3,
                approval = AgentApproval(id = "ap-1", title = "Run tests again"),
            ),
        )
        val approval = timeline.entries.single() as AgentTimelineEntry.Approval
        assertFalse(approval.resolved)
        assertNull(approval.decision)
        assertEquals("Run tests again", approval.approval.title)
        assertEquals(1, timeline.pendingApprovals.size)

        timeline = timeline.apply(
            AgentEvent.ApprovalResolved(
                eventId = "a4",
                at = 4,
                approvalId = "ap-1",
                decision = ApprovalDecision.DENY,
                byUser = true,
            )
        ).apply(
            AgentEvent.ApprovalRequest(
                eventId = "a5",
                at = 5,
                approval = AgentApproval(id = "ap-1", title = "Stale duplicate"),
            )
        )
        val answered = timeline.entries.single() as AgentTimelineEntry.Approval
        assertTrue(answered.resolved)
        assertEquals(ApprovalDecision.DENY, answered.decision)
        assertEquals("Run tests again", answered.approval.title)
        assertTrue(answered.resolvedByUser)
    }

    @Test
    fun `a user-answered question is not re-opened by a duplicate`() {
        val timeline = apply(
            AgentEvent.ApprovalRequest(
                eventId = "a1",
                at = 1,
                approval = AgentApproval(
                    id = "input-1",
                    title = "",
                    kind = AgentApprovalKind.USER_INPUT,
                    questions = listOf(AgentQuestion(id = "q1", question = "Which?")),
                ),
            ),
            AgentEvent.ApprovalResolved(
                eventId = "a2",
                at = 2,
                approvalId = "input-1",
                byUser = true,
            ),
            AgentEvent.ApprovalRequest(
                eventId = "a3",
                at = 3,
                approval = AgentApproval(
                    id = "input-1",
                    title = "",
                    kind = AgentApprovalKind.USER_INPUT,
                    questions = listOf(AgentQuestion(id = "q1", question = "Which?")),
                ),
            ),
        )
        val approval = timeline.entries.single() as AgentTimelineEntry.Approval
        assertTrue(approval.resolved)
        assertTrue(approval.resolvedByUser)
        assertTrue(timeline.pendingApprovals.isEmpty())
    }

    @Test
    fun `a later server resolution does not erase the user answer`() {
        val timeline = apply(
            AgentEvent.ApprovalRequest(
                eventId = "a1",
                at = 1,
                approval = AgentApproval(id = "ap-1", title = "Run tests"),
            ),
            AgentEvent.ApprovalResolved(
                eventId = "a2",
                at = 2,
                approvalId = "ap-1",
                decision = ApprovalDecision.ALLOW_ONCE,
                byUser = true,
            ),
            AgentEvent.ApprovalResolved(
                eventId = "a3",
                at = 3,
                approvalId = "ap-1",
            ),
        )
        val approval = timeline.entries.single() as AgentTimelineEntry.Approval
        assertTrue(approval.resolved)
        assertEquals(ApprovalDecision.ALLOW_ONCE, approval.decision)
        assertTrue(approval.resolvedByUser)
    }

    @Test
    fun `a server-cleared approval resolves without inventing a decision`() {
        val timeline = apply(
            AgentEvent.ApprovalRequest(
                eventId = "a1",
                at = 1,
                approval = AgentApproval(id = "ap-1", title = "Run tests"),
            ),
            AgentEvent.ApprovalResolved(eventId = "a2", at = 2, approvalId = "ap-1"),
        )
        val approval = timeline.entries.single() as AgentTimelineEntry.Approval
        assertTrue(approval.resolved)
        assertNull(approval.decision)
        assertTrue(timeline.pendingApprovals.isEmpty())
    }

    @Test
    fun `a turn boundary clears an unanswered approval and streaming flags`() {
        val timeline = apply(
            AgentEvent.AssistantDelta(eventId = "a1", at = 1, text = "working"),
            AgentEvent.ApprovalRequest(
                eventId = "a2",
                at = 2,
                approval = AgentApproval(id = "ap-1", title = "Run tests"),
            ),
            AgentEvent.TurnFinished(eventId = "a3", at = 3, status = "failed"),
        )
        val assistant = timeline.entries.first { it is AgentTimelineEntry.AssistantMessage }
        assertFalse((assistant as AgentTimelineEntry.AssistantMessage).streaming)
        val approval = timeline.entries.first { it is AgentTimelineEntry.Approval } as AgentTimelineEntry.Approval
        assertTrue(approval.resolved)
        assertTrue(timeline.pendingApprovals.isEmpty())
    }

    @Test
    fun `tool and approval ids in different namespaces can coexist`() {
        val timeline = apply(
            AgentEvent.ToolStarted(
                eventId = "tool-event",
                at = 1,
                toolId = "shared-id",
                name = "shell",
            ),
            AgentEvent.ApprovalRequest(
                eventId = "approval-event",
                at = 2,
                approval = AgentApproval(id = "shared-id", title = "Run it"),
            ),
        )
        assertEquals(2, timeline.entries.size)
        assertEquals(1, timeline.pendingApprovals.size)
    }

    @Test
    fun `the entry cap keeps the newest entries`() {
        var timeline = AgentTimeline()
        repeat(AgentTimeline.MAX_ENTRIES + 25) { i ->
            timeline = timeline.apply(
                AgentEvent.Status(eventId = "s$i", at = i.toLong(), text = "status $i")
            )
        }
        assertEquals(AgentTimeline.MAX_ENTRIES, timeline.entries.size)
        assertTrue((timeline.entries.last() as AgentTimelineEntry.Notice).text.endsWith("${AgentTimeline.MAX_ENTRIES + 24}"))
    }

    @Test
    fun `the cap never drops an unanswered approval`() {
        var timeline = AgentTimeline()
        timeline = timeline.apply(
            AgentEvent.ApprovalRequest(
                eventId = "approval",
                at = 0,
                approval = AgentApproval(id = "ap-important", title = "Needs an answer"),
            )
        )
        repeat(AgentTimeline.MAX_ENTRIES + 10) { i ->
            timeline = timeline.apply(
                AgentEvent.Status(eventId = "s$i", at = i + 1L, text = "status $i")
            )
        }
        assertEquals(AgentTimeline.MAX_ENTRIES, timeline.entries.size)
        assertNotNull(timeline.pendingApprovals.firstOrNull { it.id == "ap-important" })
    }

    @Test
    fun `approval and question text are sanitized before rendering`() {
        val timeline = apply(
            AgentEvent.ApprovalRequest(
                eventId = "a1",
                at = 1,
                approval = AgentApproval(
                    id = "ap-1",
                    title = "\u001B[31mRun tests\u001B[0m",
                    toolName = "\u001B[32mBash\u001B[0m",
                    questions = listOf(
                        AgentQuestion(
                            id = "q1",
                            header = "\u001B[31mTarget\u001B[0m",
                            question = "\u001B[1mWhich?\u001B[0m",
                            options = listOf(
                                AgentQuestionOption("\u001B[33mstaging\u001B[0m"),
                            ),
                        )
                    ),
                ),
            ),
            AgentEvent.ToolStarted(
                eventId = "t1",
                at = 2,
                toolId = "tool-1",
                name = "\u001B[35mshell\u001B[0m",
            ),
        )
        val approval = timeline.entries.first { it is AgentTimelineEntry.Approval }
            as AgentTimelineEntry.Approval
        assertEquals("Run tests", approval.approval.title)
        assertEquals("Bash", approval.approval.toolName)
        assertEquals("Target", approval.approval.questions.single().header)
        assertEquals("Which?", approval.approval.questions.single().question)
        assertEquals("staging", approval.approval.questions.single().options.single().label)
        val tool = timeline.entries.first { it is AgentTimelineEntry.ToolCall }
            as AgentTimelineEntry.ToolCall
        assertEquals("shell", tool.name)
    }

    @Test
    fun `a user-cancelled form is recorded as cancelled not answered`() {
        val form = AgentForm(
            id = "frm_1",
            title = "Questions",
            fields = listOf(AgentFormField(key = "q0", type = AgentFormFieldType.STRING)),
        )
        var timeline = apply(
            AgentEvent.ApprovalRequest(
                eventId = "a1",
                at = 1,
                approval = AgentApproval(
                    id = form.id,
                    title = form.title,
                    kind = AgentApprovalKind.FORM,
                    form = form,
                ),
            )
        )
        timeline = timeline.apply(
            AgentEvent.ApprovalResolved(
                eventId = "a2",
                at = 2,
                approvalId = form.id,
                byUser = true,
                cancelled = true,
            )
        )
        val entry = timeline.entries.single() as AgentTimelineEntry.Approval
        assertTrue(entry.resolved)
        assertTrue(entry.resolvedByUser)
        assertTrue(entry.cancelledByUser)
        assertNull(entry.decision)
    }

    @Test
    fun `form display text is sanitized while protocol values survive`() {
        val form = AgentForm(
            id = "frm_1",
            title = "\u001B[31mSign in\u001B[0m",
            message = "\u001B[1mChoose\u001B[0m",
            fields = listOf(
                AgentFormField(
                    key = "mode",
                    type = AgentFormFieldType.STRING,
                    title = "\u001B[31mMode\u001B[0m",
                    description = "\u001B[32mPick one\u001B[0m",
                    options = listOf(
                        AgentFormOption(
                            value = "safe\u001B[0m",
                            label = "\u001B[33mSafe\u001B[0m",
                            description = "\u001B[34mdesc\u001B[0m",
                        )
                    ),
                    custom = true,
                    defaultValue = AgentFormValue.Text("safe\u001B[0m"),
                    placeholder = "\u001B[35mhint\u001B[0m",
                    conditions = listOf(
                        AgentFormCondition(
                            key = "flag",
                            op = AgentFormConditionOp.EQ,
                            value = AgentFormValue.BooleanValue(true),
                        )
                    ),
                ),
                AgentFormField(key = "flag", type = AgentFormFieldType.BOOLEAN),
                AgentFormField(
                    key = "auth",
                    type = AgentFormFieldType.EXTERNAL,
                    title = "\u001B[36mAuth\u001B[0m",
                    url = "https://example.com/login",
                ),
            ),
        )
        val timeline = apply(
            AgentEvent.ApprovalRequest(
                eventId = "a1",
                at = 1,
                approval = AgentApproval(
                    id = form.id,
                    title = form.title,
                    kind = AgentApprovalKind.FORM,
                    form = form,
                ),
            )
        )
        val approval = timeline.entries.single() as AgentTimelineEntry.Approval
        val sanitized = approval.approval.form!!
        assertEquals("Sign in", sanitized.title)
        assertEquals("Choose", sanitized.message)
        val mode = sanitized.fields.first()
        assertEquals("Mode", mode.title)
        assertEquals("Pick one", mode.description)
        assertEquals("Safe", mode.options.single().label)
        assertEquals("desc", mode.options.single().description)
        assertEquals("hint", mode.placeholder)
        // These are protocol values and must not be rewritten.
        assertEquals("safe\u001B[0m", mode.options.single().value)
        assertEquals(AgentFormValue.Text("safe\u001B[0m"), mode.defaultValue)
        assertEquals("flag", mode.conditions.single().key)
        assertEquals(AgentFormValue.BooleanValue(true), mode.conditions.single().value)
        assertEquals("Auth", sanitized.fields.last().title)
        assertEquals("https://example.com/login", sanitized.fields.last().url)
    }

    @Test
    fun `form arrays are capped before rendering`() {
        val options = (0 until AgentTimeline.MAX_FORM_OPTIONS + 10).map { i ->
            AgentFormOption(value = "v$i", label = "Option $i")
        }
        val conditions = (0 until AgentTimeline.MAX_FORM_CONDITIONS + 10).map { i ->
            AgentFormCondition(
                key = "flag",
                op = AgentFormConditionOp.EQ,
                value = AgentFormValue.BooleanValue(true),
            )
        }
        val fields = (0 until AgentTimeline.MAX_FORM_FIELDS + 10).map { i ->
            AgentFormField(
                key = "f$i",
                type = AgentFormFieldType.MULTISELECT,
                options = options,
                conditions = conditions,
            )
        }
        val timeline = apply(
            AgentEvent.ApprovalRequest(
                eventId = "a1",
                at = 1,
                approval = AgentApproval(
                    id = "frm_big",
                    title = "Big",
                    kind = AgentApprovalKind.FORM,
                    form = AgentForm(id = "frm_big", title = "Big", fields = fields),
                ),
            )
        )
        val form = (timeline.entries.single() as AgentTimelineEntry.Approval).approval.form!!
        assertEquals(AgentTimeline.MAX_FORM_FIELDS, form.fields.size)
        assertEquals(AgentTimeline.MAX_FORM_OPTIONS, form.fields.first().options.size)
        assertEquals(AgentTimeline.MAX_FORM_CONDITIONS, form.fields.first().conditions.size)
    }

    @Test
    fun `form text counts toward the total transcript budget`() {
        val form = AgentForm(
            id = "frm_budget",
            title = "",
            message = "x".repeat(AgentSanitizer.MAX_TEXT_CHARS),
            fields = listOf(
                AgentFormField(key = "note", type = AgentFormFieldType.STRING),
            ),
        )
        var timeline = apply(
            AgentEvent.ApprovalRequest(
                eventId = "approval",
                at = 0,
                approval = AgentApproval(
                    id = form.id,
                    title = "",
                    kind = AgentApprovalKind.FORM,
                    form = form,
                ),
            )
        )
        repeat(10) { i ->
            timeline = timeline.apply(
                AgentEvent.AssistantMessage(
                    eventId = "a$i",
                    at = i + 1L,
                    text = "message $i " + "y".repeat(AgentSanitizer.MAX_TEXT_CHARS),
                )
            )
        }
        val pending = timeline.pendingApprovals.firstOrNull { it.id == form.id }
        assertNotNull(pending)
        // A form message is display text and is capped, so one request cannot
        // grow the transcript by a whole MAX_TEXT_CHARS field.
        val message = pending!!.approval.form!!.message!!
        assertTrue(
            message.length <= AgentTimeline.MAX_APPROVAL_DESCRIPTION + 64,
            "form message should be capped: ${message.length}",
        )
        // Eight 120k messages plus the capped form fit the 1M budget; the ninth
        // would exceed it, so the oldest messages are dropped.
        assertEquals(8, timeline.entries.count { it is AgentTimelineEntry.AssistantMessage })
    }

    @Test
    fun `status notices retain their localizable kind and arguments`() {
        val timeline = apply(
            AgentEvent.Status(
                eventId = "s1",
                at = 1,
                text = "OpenCode retry 2: overloaded",
                kind = AgentStatusKind.OPENCODE_RETRY,
                arg1 = "2",
                arg2 = "overloaded",
            )
        )
        val notice = timeline.entries.single() as AgentTimelineEntry.Notice
        assertEquals(AgentStatusKind.OPENCODE_RETRY, notice.kind)
        assertEquals("2", notice.arg1)
        assertEquals("overloaded", notice.arg2)
    }

    @Test
    fun `the total transcript text budget drops the oldest non-approval rows`() {
        var timeline = AgentTimeline()
        repeat(20) { i ->
            timeline = timeline.apply(
                AgentEvent.AssistantMessage(
                    eventId = "a$i",
                    at = i.toLong(),
                    text = "x".repeat(AgentSanitizer.MAX_TEXT_CHARS),
                )
            )
        }
        assertTrue(timeline.entries.size < 20)
        val total = timeline.entries.sumOf { entry ->
            when (entry) {
                is AgentTimelineEntry.AssistantMessage -> entry.text.length
                else -> 0
            }
        }
        assertTrue(total <= AgentTimeline.MAX_TOTAL_TEXT_CHARS)
    }

    @Test
    fun `diff and error text are sanitized before rendering`() {
        val timeline = apply(
            AgentEvent.Diff(
                eventId = "d1",
                at = 1,
                path = "src/App.kt",
                patch = "\u001B[32m+hello\u001B[0m",
            ),
            AgentEvent.Error(eventId = "e1", at = 2, message = "\u001B[31mfailed\u001B[0m"),
        )
        val diff = timeline.entries[0] as AgentTimelineEntry.Diff
        assertEquals("+hello", diff.patch)
        val error = timeline.entries[1] as AgentTimelineEntry.Error
        assertEquals("failed", error.message)
    }

    @Test
    fun `a final assistant message settles the streamed block even after a tool call`() {
        val timeline = apply(
            AgentEvent.AssistantDelta(eventId = "a1", at = 1, text = "I will run"),
            AgentEvent.ToolStarted(eventId = "t1", at = 2, toolId = "tool-1", name = "Bash"),
            AgentEvent.AssistantMessage(eventId = "a2", at = 3, text = "I will run the tests."),
        )
        val assistant = timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>()
        assertEquals(1, assistant.size)
        assertEquals("I will run the tests.", assistant.single().text)
        assertFalse(assistant.single().streaming)
        assertEquals(2, timeline.entries.size)
    }

    @Test
    fun `a result duplicate is skipped after a tool result`() {
        val timeline = apply(
            AgentEvent.AssistantDelta(eventId = "a1", at = 1, text = "done"),
            AgentEvent.AssistantMessage(eventId = "a2", at = 2, text = "done"),
            AgentEvent.ToolStarted(eventId = "t1", at = 3, toolId = "tool-1", name = "Bash"),
            AgentEvent.ToolFinished(eventId = "t2", at = 4, toolId = "tool-1", status = "completed"),
            AgentEvent.AssistantMessage(eventId = "a3", at = 5, text = "done"),
        )
        val assistant = timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>()
        assertEquals(1, assistant.size)
        assertEquals("done", assistant.single().text)
    }

    @Test
    fun `two text blocks settle the matching streamed blocks in order`() {
        val timeline = apply(
            AgentEvent.AssistantDelta(eventId = "a1", at = 1, text = "First"),
            AgentEvent.ToolStarted(eventId = "t1", at = 2, toolId = "tool-1", name = "Bash"),
            AgentEvent.AssistantDelta(eventId = "a2", at = 3, text = "Second"),
            AgentEvent.AssistantMessage(eventId = "a3", at = 4, text = "First"),
            AgentEvent.AssistantMessage(eventId = "a4", at = 5, text = "Second"),
        )
        val texts = timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>()
            .map { it.text }
        assertEquals(listOf("First", "Second"), texts)
        assertFalse(timeline.isStreaming)
    }

    @Test
    fun `a final reasoning message settles a streamed reasoning block after a tool call`() {
        val timeline = apply(
            AgentEvent.ReasoningDelta(eventId = "r1", at = 1, text = "Check"),
            AgentEvent.ToolStarted(eventId = "t1", at = 2, toolId = "tool-1", name = "Read"),
            AgentEvent.ReasoningMessage(eventId = "r2", at = 3, text = "Check the files."),
        )
        val reasoning = timeline.entries.filterIsInstance<AgentTimelineEntry.ReasoningMessage>()
        assertEquals(1, reasoning.size)
        assertEquals("Check the files.", reasoning.single().text)
        assertFalse(reasoning.single().streaming)
    }

    @Test
    fun `a finished turn records how long the model spent generating`() {
        val timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 1_000, text = "Explain this"),
            // Prompt handling and the tool call are not the model writing, so the
            // window starts at the first generated row, not at the prompt.
            AgentEvent.ToolStarted(eventId = "t1", at = 1_500, toolId = "tool-1", name = "Read"),
            AgentEvent.ReasoningDelta(eventId = "r1", at = 2_000, text = "Looking"),
            AgentEvent.AssistantDelta(eventId = "a1", at = 3_000, text = "Here is"),
            AgentEvent.TurnFinished(
                eventId = "f1",
                at = 7_000,
                status = "completed",
                usage = AgentUsage(inputTokens = 120, outputTokens = 100),
            ),
        )
        val boundary = timeline.entries.last() as AgentTimelineEntry.TurnBoundary
        assertEquals(5_000L, boundary.generationMs)
        // Facts the UI divides: 100 reported output tokens over 5 s.
        assertEquals(20L, AgentThroughput.exact(boundary.usage?.outputTokens, boundary.generationMs))
    }

    @Test
    fun `a turn that generated no text has no generation window`() {
        val timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 1_000, text = "Do it"),
            AgentEvent.ToolStarted(eventId = "t1", at = 1_500, toolId = "tool-1", name = "Bash"),
            AgentEvent.TurnFinished(eventId = "f1", at = 9_000, status = "failed"),
        )
        val boundary = timeline.entries.last() as AgentTimelineEntry.TurnBoundary
        assertNull(boundary.generationMs, "a turn with no generated text has no rate to report")
        assertNull(AgentThroughput.exact(100, boundary.generationMs))
    }

    @Test
    fun `the streaming window counts only the current turn`() {
        var timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 1_000, text = "first"),
            AgentEvent.AssistantDelta(eventId = "a1", at = 2_000, text = "abcd"),
            AgentEvent.AssistantDelta(eventId = "a2", at = 2_500, text = "efgh"),
            AgentEvent.TurnFinished(eventId = "f1", at = 3_000, status = "completed"),
        )
        assertNull(timeline.turnContentStartedAt, "a finished turn is not generating")
        assertEquals(0, timeline.streamingChars)

        timeline = timeline.apply(AgentEvent.AssistantDelta(eventId = "a3", at = 6_000, text = "wxyz"))
        assertEquals(6_000L, timeline.turnContentStartedAt)
        assertEquals(4, timeline.streamingChars)
    }

    @Test
    fun `duplicate turn boundaries are merged and a failure is not downgraded`() {
        var timeline = apply(
            AgentEvent.TurnFinished(eventId = "t1", at = 1, status = "succeeded"),
            AgentEvent.TurnFinished(eventId = "t2", at = 2, status = "idle"),
        )
        assertEquals(1, timeline.entries.count { it is AgentTimelineEntry.TurnBoundary })
        assertEquals("idle", (timeline.entries.last() as AgentTimelineEntry.TurnBoundary).status)

        timeline = apply(
            AgentEvent.TurnFinished(eventId = "t3", at = 3, status = "failed"),
            AgentEvent.TurnFinished(eventId = "t4", at = 4, status = "idle"),
        )
        assertEquals(1, timeline.entries.count { it is AgentTimelineEntry.TurnBoundary })
        assertEquals("failed", (timeline.entries.last() as AgentTimelineEntry.TurnBoundary).status)
    }

    @Test
    fun `a status notice between deltas does not split one answer`() {
        val timeline = apply(
            AgentEvent.AssistantDelta(eventId = "a1", at = 1, text = "Hel"),
            AgentEvent.Status(eventId = "s1", at = 2, text = "retrying"),
            AgentEvent.AssistantDelta(eventId = "a2", at = 3, text = "lo"),
            AgentEvent.AssistantMessage(eventId = "a3", at = 4, text = "Hello"),
        )
        val assistant = timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>()
        assertEquals(1, assistant.size)
        assertEquals("Hello", assistant.single().text)
        assertFalse(assistant.single().streaming)
        assertEquals(2, timeline.entries.size)
    }

    @Test
    fun `a model catalogue becomes a picker whose id stays usable`() {
        val timeline = apply(
            AgentEvent.ModelChoices(
                eventId = "m1",
                at = 1,
                models = listOf(
                    AgentModelChoice(id = "homelab/qwen3.8-flash", label = "Qwen\u001b[31m3.8"),
                    AgentModelChoice(id = "sonnet"),
                ),
                current = "sonnet",
            ),
        )
        val picker = timeline.entries.single() as AgentTimelineEntry.ModelChoices
        // A tap sends this id straight to the harness, so sanitizing it would
        // break the command; only the human-readable fields are cleaned.
        assertEquals(listOf("homelab/qwen3.8-flash", "sonnet"), picker.models.map { it.id })
        assertEquals("Qwen3.8", picker.models[0].label)
        assertNull(picker.models[1].label)
        assertEquals("sonnet", picker.current)
    }

    @Test
    fun `a model catalogue is bounded and cannot starve the transcript`() {
        val timeline = apply(
            AgentEvent.ModelChoices(
                eventId = "m1",
                at = 1,
                models = (1..500).map { AgentModelChoice(id = "m$it", label = "Model $it") },
            ),
        )
        val picker = timeline.entries.single() as AgentTimelineEntry.ModelChoices
        assertEquals(AgentTimeline.MAX_MODEL_CHOICES, picker.models.size)
        assertEquals("m1", picker.models.first().id)
    }

    @Test
    fun `a turn boundary status is sanitized before it is rendered`() {
        val timeline = apply(
            AgentEvent.TurnFinished(
                eventId = "t1",
                at = 1,
                status = "done\u001b[31m",
            ),
        )
        val boundary = timeline.entries.single() as AgentTimelineEntry.TurnBoundary
        assertEquals("done", boundary.status)
    }

    @Test
    fun `approval display text is capped so one request cannot flood the transcript`() {
        val timeline = apply(
            AgentEvent.ApprovalRequest(
                eventId = "a1",
                at = 1,
                approval = AgentApproval(
                    id = "a1",
                    title = "t".repeat(AgentSanitizer.MAX_TEXT_CHARS),
                    kind = AgentApprovalKind.PERMISSION,
                    suggestions = List(8) { "s".repeat(AgentSanitizer.MAX_TEXT_CHARS) },
                    questions = listOf(
                        AgentQuestion(
                            id = "q1",
                            header = "h".repeat(AgentSanitizer.MAX_TEXT_CHARS),
                            question = "q".repeat(AgentSanitizer.MAX_TEXT_CHARS),
                            options = listOf(
                                AgentQuestionOption(
                                    label = "o".repeat(AgentSanitizer.MAX_TEXT_CHARS),
                                    description = "d".repeat(AgentSanitizer.MAX_TEXT_CHARS),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val approval = (timeline.entries.single() as AgentTimelineEntry.Approval).approval
        assertTrue(approval.title.length <= AgentTimeline.MAX_APPROVAL_TITLE + 64)
        assertTrue(approval.suggestions.all { it.length <= AgentTimeline.MAX_SUGGESTION + 64 })
        val question = approval.questions.single()
        assertTrue(question.header.length <= AgentTimeline.MAX_QUESTION_TEXT + 64)
        assertTrue(question.question.length <= AgentTimeline.MAX_QUESTION_TEXT + 64)
        assertTrue(question.options.single().label.length <= AgentTimeline.MAX_OPTION_LABEL + 64)
        assertTrue(
            question.options.single().description!!.length <=
                AgentTimeline.MAX_OPTION_DESCRIPTION + 64,
        )
    }

    @Test
    fun `a model picker between deltas does not split one answer`() {
        val timeline = apply(
            AgentEvent.AssistantDelta(eventId = "a1", at = 1, text = "Hel"),
            AgentEvent.ModelChoices(eventId = "m1", at = 2, models = listOf(AgentModelChoice(id = "m"))),
            AgentEvent.AssistantDelta(eventId = "a2", at = 3, text = "lo"),
        )
        val assistant = timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>()
        assertEquals(1, assistant.size)
        assertEquals("Hello", assistant.single().text)
    }
}
