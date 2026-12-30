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
    fun `a history prompt read twice is not appended twice`() {
        // Opening a child session reads its whole history; the second read
        // (after the stream handshake) must repair, not duplicate, the rows.
        val prompt = AgentEvent.UserMessage(eventId = "msg_u", at = 10, text = "first prompt", history = true)
        val timeline = apply(
            prompt,
            AgentEvent.AssistantMessage(
                eventId = "msg_a", at = 20, text = "first answer", history = true,
            ),
            prompt.copy(at = 30),
        )
        assertEquals(2, timeline.entries.size)
        assertEquals("first prompt", (timeline.entries[0] as AgentTimelineEntry.UserMessage).text)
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
    fun `a reconnect history snapshot settles the partial answer`() {
        // The stream dropped mid-answer; the reconnect reader supplies the full
        // text the server still has. It must replace the partial, not append a
        // second card.
        val timeline = apply(
            AgentEvent.AssistantDelta(eventId = "a1", at = 1, text = "The tests"),
            AgentEvent.AssistantDelta(eventId = "a2", at = 2, text = " pass."),
            AgentEvent.AssistantMessage(
                eventId = "msg_history",
                at = 3,
                text = "The tests pass.",
                streaming = false,
            ),
        )
        val assistant = timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>()
        assertEquals(1, assistant.size)
        assertEquals("The tests pass.", assistant.single().text)
        assertFalse(assistant.single().streaming)
        assertFalse(timeline.isStreaming)
    }

    @Test
    fun `a reconnect snapshot that is still streaming stays streaming`() {
        val timeline = apply(
            AgentEvent.AssistantDelta(eventId = "a1", at = 1, text = "Still"),
            AgentEvent.AssistantMessage(
                eventId = "msg_history",
                at = 2,
                text = "Still working",
                streaming = true,
            ),
        )
        val assistant = timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>()
        assertEquals(1, assistant.size)
        assertEquals("Still working", assistant.single().text)
        assertTrue(assistant.single().streaming)
        assertTrue(timeline.isStreaming)
    }

    @Test
    fun `a streaming snapshot reopens a settled row with the same text`() {
        val timeline = apply(
            AgentEvent.AssistantMessage(eventId = "a1", at = 1, text = "half"),
            AgentEvent.AssistantMessage(
                eventId = "msg_history",
                at = 2,
                text = "half",
                streaming = true,
            ),
        )
        val assistant = timeline.entries.single() as AgentTimelineEntry.AssistantMessage
        assertTrue(assistant.streaming)
    }

    @Test
    fun `a repeated settled history snapshot is not appended twice`() {
        val timeline = apply(
            AgentEvent.AssistantMessage(
                eventId = "msg_history",
                at = 3,
                text = "The tests pass.",
                streaming = false,
            ),
            AgentEvent.AssistantMessage(
                eventId = "msg_history",
                at = 3,
                text = "The tests pass.",
                streaming = false,
            ),
        )
        assertEquals(1, timeline.entries.size)
    }

    @Test
    fun `a longer history snapshot extends a settled local row`() {
        val timeline = apply(
            AgentEvent.AssistantMessage(eventId = "a1", at = 1, text = "The tests"),
            AgentEvent.AssistantMessage(
                eventId = "msg_history",
                at = 2,
                text = "The tests pass.",
                streaming = false,
            ),
        )
        val assistant = timeline.entries.single() as AgentTimelineEntry.AssistantMessage
        assertEquals("The tests pass.", assistant.text)
        assertFalse(assistant.streaming)
    }

    @Test
    fun `a snapshot stamped behind the phone still repairs the partial answer`() {
        // History ordering compares identity and text, never timestamps: the
        // recovered snapshot is stamped when this device read it, but a legacy
        // log or a synthetic event can still carry an `at` behind the local rows.
        // A genuine current answer therefore repairs the partial row regardless.
        val timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 10_000, text = "prompt"),
            AgentEvent.AssistantDelta(eventId = "d1", at = 10_100, text = "The test"),
            AgentEvent.AssistantMessage(
                eventId = "msg_1",
                // Behind anything the phone recorded: timestamps must not drive it.
                at = 4_000,
                text = "The tests pass.",
                streaming = false,
                history = true,
            ),
        )
        val assistant = timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>()
        assertEquals(1, assistant.size)
        assertEquals("The tests pass.", assistant.single().text)
        assertFalse(assistant.single().streaming)
    }

    @Test
    fun `a snapshot of a row this device already has is repaired in place`() {
        // Same server id, wherever in the transcript that row sits: the row is updated
        // where it stands rather than appended at the end, so a completed older turn
        // cannot be resurrected below a prompt the server never saw.
        val timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 10, text = "first"),
            AgentEvent.AssistantMessage(eventId = "a1", at = 20, text = "short", streaming = true),
            AgentEvent.UserMessage(eventId = "u2", at = 30, text = "second"),
            AgentEvent.AssistantDelta(eventId = "d2", at = 31, text = "second answer"),
            AgentEvent.AssistantMessage(
                eventId = "a1",
                at = 20,
                text = "the full first answer",
                streaming = false,
                history = true,
            ),
        )
        val assistant = timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>()
        assertEquals(2, assistant.size)
        assertEquals("the full first answer", assistant.first().text)
        assertFalse(assistant.first().streaming)
        assertEquals("second answer", assistant.last().text)
        // The row order still says what happened in which order.
        assertEquals(
            listOf("u1", "a1", "u2", "d2"),
            timeline.entries.map { it.id },
        )
    }

    @Test
    fun `a history answer older than the newest local prompt is ignored`() {
        // The second prompt was sent while the connection was down, so the server
        // never saw it. Its latest answer belongs to the first turn; appending it
        // after the failed prompt would misorder the conversation.
        val timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 10, text = "first"),
            AgentEvent.AssistantMessage(
                eventId = "a1",
                at = 20,
                text = "first answer",
                history = true,
            ),
            AgentEvent.UserMessage(eventId = "u2", at = 30, text = "second"),
            AgentEvent.AssistantMessage(
                // Same server message id re-read after a failed prompt.
                eventId = "a1",
                at = 20,
                text = "first answer",
                history = true,
            ),
        )
        assertEquals(3, timeline.entries.size)
        assertEquals(2, timeline.entries.filterIsInstance<AgentTimelineEntry.UserMessage>().size)
        assertEquals(1, timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>().size)
    }

    @Test
    fun `a history answer after the newest prompt is appended`() {
        val timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 10, text = "prompt"),
            AgentEvent.AssistantMessage(
                eventId = "a1",
                at = 20,
                text = "answer",
                history = true,
            ),
        )
        assertEquals(2, timeline.entries.size)
        assertEquals(
            "answer",
            timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>().single().text,
        )
    }

    @Test
    fun `a terminal transport error settles the partial answer`() {
        val timeline = apply(
            AgentEvent.AssistantDelta(eventId = "a1", at = 1, text = "The tests"),
            AgentEvent.Error(eventId = "e1", at = 2, message = "event stream closed", terminal = true),
        )
        val assistant = timeline.entries
            .filterIsInstance<AgentTimelineEntry.AssistantMessage>()
            .single()
        assertFalse(assistant.streaming)
        assertFalse(timeline.isStreaming)
        assertEquals(1, timeline.entries.filterIsInstance<AgentTimelineEntry.Error>().size)
    }

    @Test
    fun `a non-terminal harness error leaves the stream running`() {
        val timeline = apply(
            AgentEvent.AssistantDelta(eventId = "a1", at = 1, text = "The tests"),
            AgentEvent.Error(eventId = "e1", at = 2, message = "tool denied", terminal = false),
        )
        val assistant = timeline.entries
            .filterIsInstance<AgentTimelineEntry.AssistantMessage>()
            .single()
        assertTrue(assistant.streaming)
        assertTrue(timeline.isStreaming)
    }

    @Test
    fun `a history snapshot with no local partial is appended`() {
        val timeline = apply(
            AgentEvent.AssistantMessage(
                eventId = "msg_history",
                at = 3,
                text = "Recovered answer",
                streaming = false,
            ),
        )
        val assistant = timeline.entries.single() as AgentTimelineEntry.AssistantMessage
        assertEquals("Recovered answer", assistant.text)
        assertFalse(assistant.streaming)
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
        val rows = (0 until AgentTimeline.MAX_ENTRIES + 25).map { i ->
            AgentTimelineEntry.Notice(id = "s$i", at = i.toLong(), text = "status $i")
        }
        val kept = AgentTimeline().trim(rows)
        assertEquals(AgentTimeline.MAX_ENTRIES, kept.size)
        assertTrue((kept.last() as AgentTimelineEntry.Notice).text.endsWith("${AgentTimeline.MAX_ENTRIES + 24}"))
    }

    @Test
    fun `apply enforces the entry cap, not just trim`() {
        // Pins the apply() -> trim() wiring: a regression that skipped trim
        // in apply would pass the trim-only tests above.
        var timeline = AgentTimeline()
        repeat(AgentTimeline.MAX_ENTRIES + 3) { i ->
            timeline = timeline.apply(
                AgentEvent.Status(eventId = "s$i", at = i.toLong(), text = "status $i")
            )
        }
        assertEquals(AgentTimeline.MAX_ENTRIES, timeline.entries.size)
        assertTrue((timeline.entries.last() as AgentTimelineEntry.Notice).text.endsWith("${AgentTimeline.MAX_ENTRIES + 2}"))
    }

    @Test
    fun `the cap never drops an unanswered approval`() {
        val approval = AgentTimelineEntry.Approval(
            id = "approval",
            at = 0,
            approval = AgentApproval(id = "ap-important", title = "Needs an answer"),
        )
        val rows = listOf(approval) + (0 until AgentTimeline.MAX_ENTRIES + 10).map { i ->
            AgentTimelineEntry.Notice(id = "s$i", at = i + 1L, text = "status $i")
        }
        val kept = AgentTimeline().trim(rows)
        assertEquals(AgentTimeline.MAX_ENTRIES, kept.size)
        assertEquals(approval, kept.first())
        assertTrue(kept.any { it is AgentTimelineEntry.Approval && it.approval.id == "ap-important" })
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
    fun `form text is capped per request and fits the transcript budget`() {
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
        repeat(8) { i ->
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
        // Eight 120k messages fit the 1M transcript budget, so none is dropped.
        assertEquals(8, timeline.entries.count { it is AgentTimelineEntry.AssistantMessage })
    }

    @Test
    fun `a side answer becomes an aside entry, not a turn`() {
        val timeline = apply(
            AgentEvent.Aside(
                eventId = "aside-1",
                at = 1,
                question = "what did we\u001b[31m change?",
                text = "only the mock",
            )
        )
        val aside = timeline.entries.single() as AgentTimelineEntry.Aside
        assertEquals("only the mock", aside.text)
        // Sanitized like every other piece of harness text: no escape sequences in
        // a card the user reads.
        assertEquals("what did we change?", aside.question)
    }

    @Test
    fun `a background job's own text is sanitized like any harness text`() {
        val timeline = apply(
            AgentEvent.BackgroundJobs(
                eventId = "jobs-1",
                at = 1,
                jobs = listOf(
                    AgentBackgroundJob(
                        id = "job-1",
                        kind = "shell",
                        status = "running",
                        // A command line is remote-authored: it may carry escape
                        // sequences, and this row is rendered as text.
                        detail = "echo \u001b[31mhi\u001b[0m",
                    ),
                ),
            ),
        )
        val jobs = timeline.entries.single() as AgentTimelineEntry.BackgroundJobs
        assertEquals("echo hi", jobs.jobs.single().detail)
        // kind and status are machine values the row's logic compares, so they are
        // not rewritten.
        assertEquals("shell", jobs.jobs.single().kind)
    }

    @Test
    fun `the background-job list is one row that refreshes in place`() {
        val timeline = apply(
            AgentEvent.AssistantMessage(eventId = "a1", at = 1, text = "working"),
            AgentEvent.BackgroundJobs(
                eventId = "jobs-1",
                at = 2,
                jobs = listOf(AgentBackgroundJob(id = "job-1", kind = "shell", status = "running")),
            ),
            AgentEvent.BackgroundJobs(
                eventId = "jobs-2",
                at = 3,
                jobs = listOf(
                    AgentBackgroundJob(id = "job-1", kind = "shell", status = "completed"),
                    AgentBackgroundJob(id = "job-2", kind = "subagent", status = "running"),
                ),
            ),
        )
        // A snapshot only ever changes, so appending a copy per read would fill the
        // transcript with the same list.
        val jobs = timeline.entries.filterIsInstance<AgentTimelineEntry.BackgroundJobs>()
        assertEquals(1, jobs.size)
        assertEquals(listOf("job-1", "job-2"), jobs.single().jobs.map { it.id })
        // It stays where it first appeared: the reading order of the transcript is
        // the order things happened, not the order they were re-read.
        assertEquals(1, timeline.entries.indexOf(jobs.single()))
    }

    @Test
    fun `a command answer appends under the command instead of replacing the old card`() {
        val timeline = apply(
            AgentEvent.BackgroundJobs(
                eventId = "jobs-1",
                at = 1,
                jobs = listOf(AgentBackgroundJob(id = "job-1", kind = "shell", status = "running")),
            ),
            AgentEvent.UserMessage(eventId = "u1", at = 2, text = "/subagents"),
            AgentEvent.BackgroundJobs(
                eventId = "jobs-2",
                at = 3,
                jobs = listOf(AgentBackgroundJob(id = "ses-child", kind = "subagent", status = "completed")),
                replace = false,
            ),
        )
        // The /subagents answer must be visible where the user asked for it,
        // not folded back into the earlier card.
        val jobs = timeline.entries.filterIsInstance<AgentTimelineEntry.BackgroundJobs>()
        assertEquals(2, jobs.size)
        assertEquals("jobs-1", jobs[0].id)
        assertEquals("jobs-2", jobs[1].id)
        assertEquals(listOf("ses-child"), jobs[1].jobs.map { it.id })
        assertEquals(2, timeline.entries.indexOf(jobs[1]))
    }

    @Test
    fun `a job snapshot does not split a streaming answer`() {
        val timeline = apply(
            AgentEvent.AssistantDelta(eventId = "d1", at = 1, text = "Hel"),
            AgentEvent.BackgroundJobs(
                eventId = "jobs-1",
                at = 2,
                jobs = listOf(AgentBackgroundJob(id = "job-1", kind="shell", status="running")),
            ),
            AgentEvent.AssistantDelta(eventId = "d2", at = 3, text = "lo"),
        )
        val messages = timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>()
        assertEquals(1, messages.size)
        assertEquals("Hello", messages.single().text)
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
        val messages = AgentTimeline.MAX_TOTAL_TEXT_CHARS / AgentSanitizer.MAX_TEXT_CHARS + 5
        var timeline = AgentTimeline()
        repeat(messages) { i ->
            timeline = timeline.apply(
                AgentEvent.AssistantMessage(
                    eventId = "a$i",
                    at = i.toLong(),
                    // Distinct texts so the duplicate-envelope merge does not
                    // collapse them into one row before the budget is tested.
                    text = "x".repeat(AgentSanitizer.MAX_TEXT_CHARS - 8) +
                        i.toString().padStart(8, '0'),
                )
            )
        }
        assertTrue(timeline.entries.size < messages)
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
            AgentEvent.ReasoningDelta(eventId = "r2", at = 2_400, text = " at the files"),
            AgentEvent.AssistantDelta(eventId = "a1", at = 3_000, text = "Here is"),
            AgentEvent.AssistantDelta(eventId = "a2", at = 6_000, text = " the answer"),
            AgentEvent.TurnFinished(
                eventId = "f1",
                at = 7_000,
                status = "completed",
                usage = AgentUsage(inputTokens = 120, outputTokens = 100),
            ),
        )
        val boundary = timeline.entries.last() as AgentTimelineEntry.TurnBoundary
        // The reasoning row streamed 2_000→2_400 and the answer row 3_000→6_000;
        // the tail after the last delta is harness finalisation, not generation.
        assertEquals(3_400L, boundary.generationMs)
        // Facts the UI divides: 100 reported output tokens over 3.4 s of writing.
        assertEquals(29L, AgentThroughput.exact(boundary.usage?.outputTokens, boundary.generationMs))
    }

    @Test
    fun `a turn whose harness splits reasoning counts it in the rate numerator`() {
        // OpenCode reports the model's thinking as a token count separate from
        // `output`, while the writing window spans the reasoning rows and the
        // answer rows alike. The rate must divide every generated token by that
        // window, or a thinking-heavy turn is reported as far slower than it was.
        val timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 1_000, text = "Solve this"),
            // The model thinks for two seconds ...
            AgentEvent.ReasoningDelta(eventId = "r1", at = 2_000, text = "Weighing the options"),
            AgentEvent.ReasoningDelta(eventId = "r2", at = 4_000, text = " and deciding"),
            // ... then writes the answer over two more seconds.
            AgentEvent.AssistantDelta(eventId = "a1", at = 5_000, text = "The answer is"),
            AgentEvent.AssistantDelta(eventId = "a2", at = 7_000, text = " forty two"),
            AgentEvent.TurnFinished(
                eventId = "f1",
                at = 8_000,
                status = "completed",
                usage = AgentUsage(inputTokens = 500, outputTokens = 200, reasoningTokens = 800),
            ),
        )
        val boundary = timeline.entries.last() as AgentTimelineEntry.TurnBoundary
        // Both rows streamed: two seconds of thinking plus two seconds of writing.
        assertEquals(4_000L, boundary.generationMs)
        // The numerator is everything the turn generated: answer plus reasoning.
        assertEquals(1_000L, boundary.usage?.generationTokens)
        // 1000 generated tokens over 4 s of writing is 250 tok/s. Dividing the
        // answer-only 200 by the same window would claim 50 tok/s - the bug.
        assertEquals(250L, AgentThroughput.exact(boundary.usage?.generationTokens, boundary.generationMs))
    }

    @Test
    fun `generation tokens fall back to the output count when reasoning is not split out`() {
        // A harness that folds thinking into its output count (or reports none)
        // leaves reasoningTokens null, so the numerator is exactly the output.
        val folded = AgentUsage(outputTokens = 100)
        assertEquals(100L, folded.generationTokens)
        val split = AgentUsage(outputTokens = 100, reasoningTokens = 40)
        assertEquals(140L, split.generationTokens)
        val none = AgentUsage(inputTokens = 10)
        assertNull(none.generationTokens, "no output count means no rate, reasoning or not")
    }

    @Test
    fun `the generation window leaves out the time spent between generated rows`() {
        val timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 0, text = "Do the thing"),
            AgentEvent.AssistantDelta(eventId = "a1", at = 1_000, text = "First half"),
            AgentEvent.AssistantDelta(eventId = "a2", at = 2_000, text = " done"),
            // A long tool run between the two rows: the model is not writing.
            AgentEvent.ToolStarted(eventId = "t1", at = 2_500, toolId = "tool-1", name = "Bash"),
            AgentEvent.ToolFinished(
                eventId = "t2",
                at = 30_000,
                toolId = "tool-1",
                status = "completed",
                exitCode = 0,
            ),
            AgentEvent.AssistantDelta(eventId = "a3", at = 31_000, text = "Second "),
            AgentEvent.AssistantDelta(eventId = "a4", at = 32_000, text = "half"),
            AgentEvent.TurnFinished(eventId = "f1", at = 33_000, status = "completed"),
        )
        val boundary = timeline.entries.last() as AgentTimelineEntry.TurnBoundary
        // One second of writing for each row; the 27.5 s tool run between them
        // is harness time, not the model generating.
        assertEquals(2_000L, boundary.generationMs)
    }

    @Test
    fun `a transcript rebuilt from complete messages has no generation window`() {
        val timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 1_000, text = "Recap"),
            // A history replay never observes the rows streaming: no deltas, so
            // no honest window exists and no rate may be invented for it.
            AgentEvent.AssistantMessage(
                eventId = "a1",
                at = 5_000,
                text = "The full answer.",
                streaming = false,
            ),
            AgentEvent.TurnFinished(
                eventId = "f1",
                at = 6_000,
                status = "completed",
                usage = AgentUsage(inputTokens = 10, outputTokens = 5),
            ),
        )
        val boundary = timeline.entries.last() as AgentTimelineEntry.TurnBoundary
        assertNull(boundary.generationMs, "a row that arrived complete was never observed streaming")
        assertNull(AgentThroughput.exact(boundary.usage?.outputTokens, boundary.generationMs))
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

    @Test
    fun `latest context usage is the newest boundary with tokens and a window`() {
        val timeline = AgentTimeline(
            entries = listOf(
                AgentTimelineEntry.TurnBoundary(
                    id = "b1", at = 1, status = "completed",
                    usage = AgentUsage(contextTokens = 100),
                ),
                AgentTimelineEntry.TurnBoundary(
                    id = "b2", at = 2, status = "completed",
                    usage = AgentUsage(contextTokens = 200, contextWindow = 1_000),
                ),
                AgentTimelineEntry.TurnBoundary(
                    id = "b3", at = 3, status = "completed",
                    usage = AgentUsage(contextTokens = 300),
                ),
            )
        )
        val usage = timeline.latestContextUsage
        assertEquals(200L, usage!!.contextTokens)
        assertEquals(1_000L, usage.contextWindow)
    }

    @Test
    fun `no boundary reporting both numbers means no context usage`() {
        val timeline = AgentTimeline(
            entries = listOf(
                AgentTimelineEntry.TurnBoundary(
                    id = "b1", at = 1, status = "completed",
                    usage = AgentUsage(contextTokens = 100),
                ),
            )
        )
        assertNull(timeline.latestContextUsage)
    }

    @Test
    fun `a completed compaction retires the context reading until a newer turn reports`() {
        val timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 1_000, text = "Do the work"),
            AgentEvent.AssistantDelta(eventId = "a1", at = 2_000, text = "Done"),
            AgentEvent.TurnFinished(
                eventId = "f1",
                at = 3_000,
                status = "completed",
                usage = AgentUsage(contextTokens = 65_000, contextWindow = 98_000),
            ),
            // The conversation was summarised: the pre-compaction count no
            // longer describes what the context holds.
            AgentEvent.Status(
                eventId = "c1",
                at = 4_000,
                text = "OpenCode compacted the conversation",
                kind = AgentStatusKind.OPENCODE_COMPACTED,
            ),
        )
        assertNull(
            timeline.latestContextUsage,
            "a retired reading must not be shown as if it were current",
        )

        // The next turn measures the smaller context and the indicator comes back.
        val afterNextTurn = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 1_000, text = "Do the work"),
            AgentEvent.TurnFinished(
                eventId = "f1",
                at = 3_000,
                status = "completed",
                usage = AgentUsage(contextTokens = 65_000, contextWindow = 98_000),
            ),
            AgentEvent.Status(
                eventId = "c1",
                at = 4_000,
                text = "OpenCode compacted the conversation",
                kind = AgentStatusKind.OPENCODE_COMPACTED,
            ),
            AgentEvent.UserMessage(eventId = "u2", at = 5_000, text = "Keep going"),
            AgentEvent.TurnFinished(
                eventId = "f2",
                at = 6_000,
                status = "completed",
                usage = AgentUsage(contextTokens = 12_000, contextWindow = 98_000),
            ),
        )
        val usage = afterNextTurn.latestContextUsage
        assertNotNull(usage)
        assertEquals(12_000L, usage!!.contextTokens)
    }

    @Test
    fun `a compaction still running keeps the last reading`() {
        val timeline = apply(
            AgentEvent.TurnFinished(
                eventId = "f1",
                at = 1_000,
                status = "completed",
                usage = AgentUsage(contextTokens = 65_000, contextWindow = 98_000),
            ),
            // Started, not finished: the context has not shrunk yet, so the
            // last measured reading is still the true one.
            AgentEvent.Status(
                eventId = "c1",
                at = 2_000,
                text = "OpenCode is compacting the conversation",
                kind = AgentStatusKind.OPENCODE_COMPACTING,
            ),
        )
        assertEquals(65_000L, timeline.latestContextUsage?.contextTokens)
    }

    @Test
    fun `claude's compaction boundary retires the reading too`() {
        val timeline = apply(
            AgentEvent.TurnFinished(
                eventId = "f1",
                at = 1_000,
                status = "completed",
                usage = AgentUsage(contextTokens = 65_000, contextWindow = 98_000),
            ),
            AgentEvent.Status(
                eventId = "c1",
                at = 2_000,
                text = "Claude compacted the conversation",
                kind = AgentStatusKind.CLAUDE_COMPACTED,
            ),
        )
        assertNull(timeline.latestContextUsage)
    }

    @Test
    fun `codex's compaction notification retires the reading too`() {
        val timeline = apply(
            AgentEvent.TurnFinished(
                eventId = "f1",
                at = 1_000,
                status = "completed",
                usage = AgentUsage(contextTokens = 65_000, contextWindow = 98_000),
            ),
            AgentEvent.Status(
                eventId = "c1",
                at = 2_000,
                text = "Codex compacted the conversation",
                kind = AgentStatusKind.CODEX_COMPACTED,
            ),
        )
        assertNull(timeline.latestContextUsage)
    }

    @Test
    fun `the last user and agent message timestamps follow transcript order`() {
        val timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 1_000, text = "first"),
            AgentEvent.AssistantMessage(eventId = "a1", at = 1_500, text = "first answer"),
            AgentEvent.UserMessage(eventId = "u2", at = 3_000, text = "second"),
            AgentEvent.AssistantDelta(eventId = "d1", at = 4_000, text = "second answer"),
            // Later non-message rows must not steal the agent's last-message slot.
            AgentEvent.ReasoningMessage(eventId = "r1", at = 4_200, text = "thinking"),
            AgentEvent.Aside(eventId = "btw", at = 4_300, question = "q", text = "side"),
            AgentEvent.ToolStarted(eventId = "t1", at = 4_400, toolId = "tool-1", name = "Read"),
            AgentEvent.TurnFinished(eventId = "f1", at = 4_500, status = "completed"),
        )
        assertEquals(3_000L, timeline.lastUserMessageAt)
        assertEquals(4_000L, timeline.lastAssistantMessageAt)
    }

    @Test
    fun `a recovered history answer carries its own local timestamp`() {
        val timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 10_000, text = "prompt"),
            AgentEvent.AssistantMessage(
                eventId = "msg_history",
                at = 10_050,
                text = "Recovered answer",
                history = true,
            ),
        )
        assertEquals(10_000L, timeline.lastUserMessageAt)
        assertEquals(10_050L, timeline.lastAssistantMessageAt)
    }

    @Test
    fun `an empty transcript has no last message timestamps`() {
        val timeline = AgentTimeline()
        assertNull(timeline.lastUserMessageAt)
        assertNull(timeline.lastAssistantMessageAt)
    }

    @Test
    fun `full history keeps repeated assistant and reasoning text as distinct rows`() {
        val timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 1, text = "go", history = true, fullHistory = true),
            AgentEvent.AssistantMessage(
                eventId = "a1", at = 2, text = "Done.",
                history = true, fullHistory = true,
            ),
            AgentEvent.ToolStarted(eventId = "t1", at = 3, toolId = "tool-1", name = "shell"),
            AgentEvent.AssistantMessage(
                eventId = "a2", at = 4, text = "Done.",
                history = true, fullHistory = true,
            ),
            AgentEvent.ReasoningMessage(
                eventId = "r1", at = 5, text = "same thought",
                history = true, fullHistory = true,
            ),
            AgentEvent.ReasoningMessage(
                eventId = "r2", at = 6, text = "same thought",
                history = true, fullHistory = true,
            ),
        )
        assertEquals(
            listOf("a1", "a2"),
            timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>().map { it.id },
        )
        assertEquals(
            listOf("r1", "r2"),
            timeline.entries.filterIsInstance<AgentTimelineEntry.ReasoningMessage>().map { it.id },
        )
    }

    @Test
    fun `reconnect snapshot still skips a duplicate settled answer without full history`() {
        val timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 1, text = "go"),
            AgentEvent.AssistantMessage(eventId = "a1", at = 2, text = "Done."),
            AgentEvent.AssistantMessage(
                eventId = "a-snapshot", at = 3, text = "Done.", history = true,
            ),
        )
        assertEquals(1, timeline.entries.count { it is AgentTimelineEntry.AssistantMessage })
    }

    @Test
    fun `trimming older rows sets hasOlder`() {
        var timeline = AgentTimeline()
        repeat(AgentTimeline.MAX_ENTRIES + 1) { i ->
            timeline = timeline.apply(AgentEvent.Status(eventId = "s$i", at = i.toLong(), text = "s$i"))
        }
        assertTrue(timeline.hasOlder)
    }


    @Test
    fun `a snapshot answer in a new turn with the same text but a new id is kept`() {
        val timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 10, text = "first"),
            AgentEvent.AssistantMessage(eventId = "a1", at = 20, text = "Done.", history = true),
            AgentEvent.UserMessage(eventId = "u2", at = 30, text = "second"),
            AgentEvent.AssistantMessage(eventId = "a2", at = 40, text = "Done.", history = true),
        )
        assertEquals(
            listOf("a1", "a2"),
            timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>().map { it.id },
        )
    }


    @Test
    fun `full history settles a streaming delta row and adopts the stable id`() {
        val timeline = apply(
            AgentEvent.UserMessage(eventId = "u1", at = 1, text = "go"),
            AgentEvent.AssistantDelta(eventId = "delta-1", at = 2, text = "Hel"),
            AgentEvent.AssistantMessage(
                eventId = "item-1", at = 3, text = "Hello",
                streaming = false, history = true, fullHistory = true,
            ),
        )
        val rows = timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>()
        assertEquals(1, rows.size)
        assertEquals("item-1", rows.single().id)
        assertEquals("Hello", rows.single().text)
        assertFalse(rows.single().streaming)
    }

    @Test
    fun `full history repairs a corrected shorter text instead of keeping the longer one`() {
        val timeline = apply(
            AgentEvent.AssistantMessage(
                eventId = "a1", at = 1, text = "longer draft",
                history = true, fullHistory = true,
            ),
            AgentEvent.AssistantMessage(
                eventId = "a1", at = 2, text = "fixed",
                history = true, fullHistory = true,
            ),
        )
        assertEquals(
            "fixed",
            timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>().single().text,
        )
    }

    @Test
    fun `a refreshed background job list keeps its stable row id`() {
        val timeline = apply(
            AgentEvent.BackgroundJobs(
                eventId = "jobs-1", at = 1,
                jobs = listOf(AgentBackgroundJob(id = "j1", kind = "shell", status = "running")),
            ),
            AgentEvent.BackgroundJobs(
                eventId = "jobs-2", at = 2,
                jobs = listOf(AgentBackgroundJob(id = "j1", kind = "shell", status = "completed")),
            ),
        )
        val row = timeline.entries.single() as AgentTimelineEntry.BackgroundJobs
        assertEquals("jobs-1", row.id)
    }

    @Test
    fun `a diff row with the same event id is replaced instead of duplicated`() {
        val timeline = apply(
            AgentEvent.Diff(eventId = "diff-1", at = 1, path = "a.kt", patch = "-old"),
            AgentEvent.Diff(eventId = "diff-1", at = 2, path = "a.kt", patch = "+new"),
        )
        val rows = timeline.entries.filterIsInstance<AgentTimelineEntry.Diff>()
        assertEquals(1, rows.size)
        assertEquals("+new", rows.single().patch)
    }

}
