package com.sangiorgisrl.screenlink.agent

import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.ssh.SshClient
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Local, real-SSH end-to-end tests for the three machine protocols.
 *
 * These tests are deliberately opt-in: they need a local OpenSSH server, a
 * private key, and the mock harnesses from `tools/e2e`. CI without that setup
 * skips them rather than trying to start a daemon. Set:
 *
 *   SCREENLINK_E2E_SSH_KEY=/path/to/key
 *   SCREENLINK_E2E_SSH_PORT=2226      (default)
 *
 * and run `tools/e2e/run-local-e2e.sh` for a reproducible setup.
 */
class AgentHarnessEndToEndTest {

    companion object {
        private val sshKeyPath = System.getenv("SCREENLINK_E2E_SSH_KEY")
        private val sshHost = System.getenv("SCREENLINK_E2E_SSH_HOST") ?: "127.0.0.1"
        private val sshPort = (System.getenv("SCREENLINK_E2E_SSH_PORT") ?: "2226").toInt()
        // No personal defaults here: this file is published. The account and the remote
        // workspace come from the environment (tools/e2e/run-local-e2e.sh exports both)
        // or, for a manual run, from the machine executing the test.
        private val sshUser = System.getenv("SCREENLINK_E2E_SSH_USER")
            ?: System.getProperty("user.name")
        private val workspace = System.getenv("SCREENLINK_E2E_WORKSPACE")
            ?: System.getProperty("user.dir")
        private val stateDir = System.getenv("SCREENLINK_E2E_STATE_DIR") ?: "/tmp"
        private val claudeState = File(stateDir, "screenlink-mock-claude-state.json").path
        private val openCodeState = File(stateDir, "screenlink-mock-opencode-state.json").path
    }

    @BeforeEach
    fun requireLocalHarnessServer() {
        Assumptions.assumeTrue(
            !sshKeyPath.isNullOrBlank(),
            "SCREENLINK_E2E_SSH_KEY is not set; skipping local SSH harness E2E",
        )
        Assumptions.assumeTrue(
            portIsOpen(),
            "No SSH server listening on $sshHost:$sshPort; skipping local SSH harness E2E",
        )
    }

    @Test
    fun `codex app-server streams text and accepts an approval over SSH`(): Unit = runBlocking {
        val harnessEvents = CopyOnWriteArrayList<AgentEvent>()
        val ssh = SshClient()
        val session = connectSession()
        val adapter = CodexAppServerAdapter(
            ssh,
            session,
            agent(AgentHarness.CODEX),
            AgentEventSink(capacity = 1024, tag = "codex-e2e"),
        )
        val collector = launch {
            adapter.events.collect { harnessEvents += it }
        }
        try {
            withTimeout(60_000) {
                adapter.connect()
                awaitEvent(harnessEvents, "Codex session start") {
                    it is AgentEvent.SessionStarted && it.remoteSessionId == "thread_mock"
                }
                adapter.sendPrompt("hello")
                awaitEvent(harnessEvents, "Codex streamed assistant text") {
                    it is AgentEvent.AssistantDelta && it.text.contains("Hello from Codex mock")
                }
                val approval = awaitEvent(harnessEvents, "Codex approval request") {
                    it is AgentEvent.ApprovalRequest && it.approval.id == "99"
                } as AgentEvent.ApprovalRequest
                assertEquals(AgentApprovalKind.PERMISSION, approval.approval.kind)
                assertEquals("echo codex-mock", approval.approval.command)
                assertTrue(approval.approval.allowSession)

                adapter.respondApproval("99", ApprovalDecision.ALLOW_ONCE)
                awaitEvent(harnessEvents, "Codex approval resolution") {
                    it is AgentEvent.ApprovalResolved && it.approvalId == "99"
                }
                awaitEvent(harnessEvents, "Codex turn completion") {
                    it is AgentEvent.TurnFinished && it.status == "completed"
                }

                // `/models` is a real `model/list` call, and its answer must be a
                // tappable picker: ids the composer can send, labels from the
                // server, never a text blob the user has to copy from.
                adapter.runCommand("models", "")
                val catalogue = awaitEvent(harnessEvents, "Codex model catalogue") {
                    it is AgentEvent.ModelChoices
                } as AgentEvent.ModelChoices
                assertEquals(
                    listOf("mock-model", "mock-mini"),
                    catalogue.models.map { it.id },
                )
                assertEquals(
                    listOf("Mock", "Mock Mini"),
                    catalogue.models.map { it.label },
                )

                val timeline = timelineOf(harnessEvents)
                val assistant = timeline.entries.filterIsInstance<AgentTimelineEntry.AssistantMessage>()
                assertEquals("Hello from Codex mock", assistant.single().text)
                assertFalse(assistant.single().streaming)
                assertTrue(timeline.pendingApprovals.isEmpty())
            }
        } finally {
            // Deleting the session is what ends a detached harness, and these
            // tests own the mock process they started.
            runCatching { adapter.terminateRemote() }
            adapter.close()
            collector.cancel()
            session.disconnect()
        }
    }

    @Test
    fun `a codex harness survives a dropped connection and is re-attached, not restarted`(): Unit = runBlocking {
        val first = agent(AgentHarness.CODEX)
        val events1 = CopyOnWriteArrayList<AgentEvent>()
        val ssh1 = SshClient()
        val session1 = connectSession()
        val adapter1 = CodexAppServerAdapter(
            ssh1,
            session1,
            first,
            AgentEventSink(capacity = 1024, tag = "codex-e2e-detach-1"),
        )
        val collector1 = launch { adapter1.events.collect { events1 += it } }
        try {
            withTimeout(90_000) {
                adapter1.connect()
                awaitEvent(events1, "Codex session start") {
                    it is AgentEvent.SessionStarted && it.remoteSessionId == "thread_mock"
                }
                adapter1.sendPrompt("hello")
                awaitEvent(events1, "Codex text before the drop") {
                    it is AgentEvent.AssistantDelta && it.text.contains("Hello from Codex mock")
                }

                // The connection dies. Closing the adapter detaches; the harness
                // keeps running inside the remote Screen session.
                adapter1.close()
                collector1.cancel()
                session1.disconnect()

                val second = first.copy(remoteSessionId = "thread_mock")
                val events2 = CopyOnWriteArrayList<AgentEvent>()
                val session2 = connectSession()
                val adapter2 = CodexAppServerAdapter(
                    SshClient(),
                    session2,
                    second,
                    AgentEventSink(capacity = 1024, tag = "codex-e2e-detach-2"),
                )
                val collector2 = launch { adapter2.events.collect { events2 += it } }
                try {
                    adapter2.connect()
                    awaitEvent(events2, "re-attach notice") {
                        it is AgentEvent.Status && it.kind == AgentStatusKind.SLASH_REATTACHED
                    }
                    // The same process answered: it was never re-initialized, so
                    // no second SessionStarted may appear.
                    assertTrue(
                        events2.none { it is AgentEvent.SessionStarted },
                        "re-attach must not restart the harness: ${events2.describe()}",
                    )
                    adapter2.sendPrompt("still there?")
                    awaitEvent(events2, "Codex text after the re-attach") {
                        it is AgentEvent.AssistantDelta && it.text.contains("Hello from Codex mock")
                    }
                } finally {
                    // Deleting the session is what ends the detached harness.
                    adapter2.terminateRemote()
                    adapter2.close()
                    collector2.cancel()
                    session2.disconnect()
                }
            }
        } finally {
            runCatching { adapter1.close() }
            runCatching { collector1.cancel() }
            runCatching { session1.disconnect() }
        }
    }

    @Test
    fun `claude stream-json handles a permission and a structured question`(): Unit = runBlocking {
        File(claudeState).delete()
        val harnessEvents = CopyOnWriteArrayList<AgentEvent>()
        val ssh = SshClient()
        val session = connectSession()
        val adapter = ClaudeStreamJsonAdapter(
            ssh,
            session,
            agent(AgentHarness.CLAUDE),
            AgentEventSink(capacity = 1024, tag = "claude-e2e"),
        )
        val collector = launch {
            adapter.events.collect { harnessEvents += it }
        }
        try {
            withTimeout(90_000) {
                adapter.connect()
                adapter.sendPrompt("permission")
                awaitEvent(harnessEvents, "Claude session start") {
                    it is AgentEvent.SessionStarted && it.remoteSessionId == "session_mock"
                }
                val permission = awaitEvent(harnessEvents, "Claude permission request") {
                    it is AgentEvent.ApprovalRequest && it.approval.id == "perm-1"
                } as AgentEvent.ApprovalRequest
                assertEquals(AgentApprovalKind.PERMISSION, permission.approval.kind)
                assertEquals("Bash", permission.approval.toolName)
                assertTrue(permission.approval.allowSession)
                assertTrue(permission.approval.suggestions.isNotEmpty())

                adapter.respondApproval("perm-1", ApprovalDecision.ALLOW_SESSION)
                awaitEvent(harnessEvents, "Claude assistant response after approval") {
                    it is AgentEvent.AssistantMessage && it.text.contains("Hello from Claude mock")
                }
                awaitEvent(harnessEvents, "Claude turn result") {
                    it is AgentEvent.TurnFinished && it.status == "success"
                }
                val permissionState = awaitState(claudeState) { state ->
                    state.optJSONArray("control_responses")?.let { responses ->
                        (0 until responses.length()).any { i ->
                            responses.optJSONObject(i)?.optString("behavior") == "allow"
                        }
                    } == true
                }
                assertNotNull(permissionState)

                adapter.sendPrompt("question")
                val question = awaitEvent(harnessEvents, "Claude structured question") {
                    it is AgentEvent.ApprovalRequest && it.approval.id == "q-1"
                } as AgentEvent.ApprovalRequest
                assertEquals(AgentApprovalKind.USER_INPUT, question.approval.kind)
                assertEquals("Which environment?", question.approval.questions.single().question)

                adapter.respondUserInput("q-1", mapOf("q0" to listOf("staging")))
                awaitEvent(harnessEvents, "Claude answer acknowledgement") {
                    it is AgentEvent.AssistantMessage && it.text.contains("Hello from Claude mock")
                }
                val questionState = awaitState(claudeState) { state ->
                    state.optJSONArray("control_responses")?.let { responses ->
                        (0 until responses.length()).any { i ->
                            val response = responses.optJSONObject(i) ?: return@any false
                            response.optJSONObject("updatedInput")
                                ?.optJSONObject("answers")
                                ?.optString("Which environment?") == "staging"
                        }
                    } == true
                }
                assertNotNull(questionState)

                // `/models` is a real control call: the CLI answers `list_models`
                // with the account catalogue, and the app must turn it into a
                // picker whose ids `/model` accepts, not a local guess about what
                // models might exist.
                adapter.runCommand("models", "")
                val catalogue = awaitEvent(harnessEvents, "Claude model catalogue") {
                    it is AgentEvent.ModelChoices
                } as AgentEvent.ModelChoices
                assertEquals(listOf("default", "sonnet"), catalogue.models.map { it.id })
                assertEquals(
                    listOf("Default (recommended)", "Sonnet"),
                    catalogue.models.map { it.label },
                )
            }
        } finally {
            runCatching { adapter.terminateRemote() }
            adapter.close()
            collector.cancel()
            session.disconnect()
        }
    }

    @Test
    fun `opencode v2 hydrates, answers, cancels, streams, and reconnects`(): Unit = runBlocking {
        File(openCodeState).delete()
        val firstEvents = CopyOnWriteArrayList<AgentEvent>()
        val ssh = SshClient()
        val session = connectSession()
        val firstAgent = agent(AgentHarness.OPENCODE)
        val firstAdapter = OpenCodeAdapter(
            ssh,
            session,
            firstAgent,
            AgentEventSink(capacity = 1024, tag = "opencode-e2e"),
        )
        val firstCollector = launch {
            firstAdapter.events.collect { firstEvents += it }
        }
        var secondSession: Session? = null
        var secondAdapter: OpenCodeAdapter? = null
        var secondCollector: kotlinx.coroutines.Job? = null
        try {
            withTimeout(120_000) {
                firstAdapter.connect()
                awaitEvent(firstEvents, "OpenCode session start") {
                    it is AgentEvent.SessionStarted && it.remoteSessionId == "ses_mock"
                }
                awaitEvent(firstEvents, "OpenCode hydrated permission") {
                    it is AgentEvent.ApprovalRequest && it.approval.id == "per_mock"
                }
                awaitEvent(firstEvents, "OpenCode hydrated form") {
                    it is AgentEvent.ApprovalRequest && it.approval.id == "frm_hydrated"
                }
                awaitEvent(firstEvents, "OpenCode reconnect-pending form") {
                    it is AgentEvent.ApprovalRequest && it.approval.id == "frm_reconnect"
                }
                awaitEvent(firstEvents, "OpenCode live form") {
                    it is AgentEvent.ApprovalRequest && it.approval.id == "frm_live"
                }
                awaitEvent(firstEvents, "OpenCode unsupported form status") {
                    it is AgentEvent.Status && it.kind == AgentStatusKind.OPENCODE_FORM_UNSUPPORTED &&
                        it.arg1 == "frm_bad"
                }
                val badCancel = awaitState(openCodeState) { state ->
                    state.optJSONArray("form_cancels")?.let { cancels ->
                        (0 until cancels.length()).any { i ->
                            cancels.optJSONObject(i)?.optString("formID") == "frm_bad"
                        }
                    } == true
                }
                assertNotNull(badCancel)

                // Background work. A shell the harness runs outside any tool call,
                // a tool that only reports through progress, and the inbox event
                // that tells the model a background result has arrived. None of
                // these reached the transcript before, and a child session's text
                // must never be drawn as this session's answer.
                awaitEvent(firstEvents, "OpenCode background shell start") {
                    it is AgentEvent.ToolStarted && it.toolId == "shell:sh1" &&
                        it.input?.contains("./gradlew build") == true
                }
                awaitEvent(firstEvents, "OpenCode tool progress") {
                    it is AgentEvent.ToolOutput && it.toolId == "tool_bg" &&
                        it.text.contains("still running in the background")
                }
                awaitEvent(firstEvents, "OpenCode background shell end") {
                    it is AgentEvent.ToolFinished && it.toolId == "shell:sh1" &&
                        it.exitCode == 0
                }
                awaitEvent(firstEvents, "OpenCode inbox notice") {
                    it is AgentEvent.Status && it.kind == AgentStatusKind.OPENCODE_INBOX_QUEUED
                }
                // The inbox event is also the trigger: the job list is re-read on
                // its own, so the panel shows what is running without a request.
                awaitEvent(firstEvents, "OpenCode background job snapshot") {
                    it is AgentEvent.BackgroundJobs &&
                        it.jobs.any { job -> job.id == "job_shell" && job.isRunning } &&
                        it.jobs.any { job -> job.childSessionId == "ses_child" }
                }
                val firstAssistantText = firstEvents
                    .filterIsInstance<AgentEvent.AssistantDelta>().map { it.text } +
                    firstEvents.filterIsInstance<AgentEvent.AssistantMessage>().map { it.text }
                assertFalse(
                    firstAssistantText.any { it.contains("CHILD SESSION TEXT") },
                    "a child session's text leaked into this session: ${firstEvents.describe()}",
                )

                firstAdapter.respondForm(
                    "frm_hydrated",
                    mapOf(
                        "q0" to AgentFormValue.Text("staging"),
                        "q1" to AgentFormValue.BooleanValue(true),
                    ),
                )
                awaitEvent(firstEvents, "OpenCode form answer resolution") {
                    it is AgentEvent.ApprovalResolved && it.approvalId == "frm_hydrated"
                }
                val formReply = awaitState(openCodeState) { state ->
                    state.optJSONArray("form_replies")?.let { replies ->
                        (0 until replies.length()).any { i ->
                            val reply = replies.optJSONObject(i) ?: return@any false
                            reply.optString("formID") == "frm_hydrated" &&
                                reply.optJSONObject("answer")?.optString("q0") == "staging" &&
                                reply.optJSONObject("answer")?.optBoolean("q1") == true
                        }
                    } == true
                }
                assertNotNull(formReply)

                firstAdapter.cancelForm("frm_live")
                awaitEvent(firstEvents, "OpenCode form cancellation resolution") {
                    it is AgentEvent.ApprovalResolved && it.approvalId == "frm_live"
                }
                val liveCancel = awaitState(openCodeState) { state ->
                    state.optJSONArray("form_cancels")?.let { cancels ->
                        (0 until cancels.length()).any { i ->
                            val cancel = cancels.optJSONObject(i) ?: return@any false
                            cancel.optString("formID") == "frm_live" &&
                                cancel.optString("message") == "Cancelled in ScreenLink"
                        }
                    } == true
                }
                assertNotNull(liveCancel)

                firstAdapter.respondApproval("per_mock", ApprovalDecision.ALLOW_SESSION)
                awaitEvent(firstEvents, "OpenCode permission resolution") {
                    it is AgentEvent.ApprovalResolved && it.approvalId == "per_mock" &&
                        it.decision == ApprovalDecision.ALLOW_SESSION
                }
                val permissionReply = awaitState(openCodeState) { state ->
                    state.optJSONArray("permission_replies")?.let { replies ->
                        (0 until replies.length()).any { i ->
                            val reply = replies.optJSONObject(i) ?: return@any false
                            reply.optString("requestID") == "per_mock" &&
                                reply.optJSONObject("body")?.optString("decision") == "always"
                        }
                    } == true
                }
                assertNotNull(permissionReply)

                firstAdapter.sendPrompt("hello")
                awaitEvent(firstEvents, "OpenCode streamed text") {
                    it is AgentEvent.AssistantDelta && it.text.contains("Hello from OpenCode mock")
                }
                awaitEvent(firstEvents, "OpenCode turn completion") {
                    it is AgentEvent.TurnFinished && it.status == "succeeded"
                }

                firstAdapter.close()
                firstCollector.cancel()
                session.disconnect()
                delay(500)

                val reconnectSession = connectSession()
                secondSession = reconnectSession
                val reconnectEvents = CopyOnWriteArrayList<AgentEvent>()
                val reconnectAdapter = OpenCodeAdapter(
                    ssh,
                    reconnectSession,
                    firstAgent.copy(remoteSessionId = "ses_mock"),
                    AgentEventSink(capacity = 1024, tag = "opencode-e2e-reconnect"),
                )
                secondAdapter = reconnectAdapter
                secondCollector = launch {
                    reconnectAdapter.events.collect { reconnectEvents += it }
                }
                reconnectAdapter.connect()
                awaitEvent(reconnectEvents, "OpenCode reconnect session start") {
                    it is AgentEvent.SessionStarted && it.remoteSessionId == "ses_mock"
                }
                awaitEvent(reconnectEvents, "OpenCode reconnect hydration") {
                    it is AgentEvent.ApprovalRequest && it.approval.id == "frm_reconnect"
                }
                delay(1_000)
                assertFalse(
                    reconnectEvents.any {
                        it is AgentEvent.ApprovalRequest && it.approval.id in setOf(
                            "frm_hydrated",
                            "frm_live",
                            "per_mock",
                            "frm_bad",
                        )
                    },
                    "settled approvals must not be resurrected after reconnect: ${reconnectEvents.describe()}",
                )

                // `/models` must reach the v2 catalogue route and come back as a
                // picker of `providerID/modelID` refs, not as "no models": the mock
                // answers /api/model with two.
                reconnectAdapter.runCommand("models", "")
                val catalogue = awaitEvent(reconnectEvents, "OpenCode model catalogue") {
                    it is AgentEvent.ModelChoices
                } as AgentEvent.ModelChoices
                assertEquals(
                    listOf("mock/mock", "mock/mock-mini"),
                    catalogue.models.map { it.id },
                )
                assertEquals(
                    listOf("Mock Model", "Mock Mini"),
                    catalogue.models.map { it.label },
                )

                // `/compact` must use the route this server actually has. v2.4.2
                // spells compaction `compact` and has no `summarize` route, so a
                // call to the v1 name answers HTTP 405 and the command dies.
                reconnectAdapter.runCommand("compact", "")
                awaitEvent(reconnectEvents, "OpenCode compaction queued") {
                    it is AgentEvent.Status && it.kind == AgentStatusKind.OPENCODE_COMPACTING
                }
                awaitState(openCodeState) { state ->
                    state.optJSONArray("compacts")?.length()?.let { it > 0 } == true
                }.let(::assertNotNull)

                // `/btw` answers from the session's context without starting a turn,
                // so it arrives as an aside and the server sees the no-action
                // instruction that keeps it a side question rather than a turn.
                reconnectAdapter.runCommand("btw", "what did we just change?")
                val aside = awaitEvent(reconnectEvents, "OpenCode side answer") {
                    it is AgentEvent.Aside
                } as AgentEvent.Aside
                assertEquals("what did we just change?", aside.question)
                assertEquals("aside answer from the mock", aside.text)
                awaitState(openCodeState) { state ->
                    val asked = state.optJSONArray("asides")?.optJSONObject(0)?.optString("prompt")
                    asked != null && asked.contains("Do not call any tools")
                }.let(::assertNotNull)
                // A side question is not a turn: no execution events may follow it.
                assertFalse(
                    reconnectEvents.any { it is AgentEvent.TurnFinished && it.at >= aside.at },
                    "a side question must not produce a turn: ${reconnectEvents.describe()}",
                )

                // `/jobs` reads the harness's own background list: an experimental
                // route, so the transcript must show what the server actually
                // answers, and a cancel has to reach the server rather than just
                // grey out a row.
                reconnectAdapter.runCommand("jobs", "")
                val snapshot = awaitEvent(reconnectEvents, "OpenCode job list") {
                    it is AgentEvent.BackgroundJobs
                } as AgentEvent.BackgroundJobs
                assertEquals(listOf("job_shell", "job_sub"), snapshot.jobs.map { it.id })
                assertEquals("subagent", snapshot.jobs[1].kind)

                reconnectAdapter.runCommand("background", "")
                awaitState(openCodeState) { state ->
                    state.optJSONArray("backgrounds")?.length()?.let { it > 0 } == true
                }.let(::assertNotNull)

                reconnectAdapter.cancelBackgroundJob("job_shell")
                awaitState(openCodeState) { state ->
                    state.optJSONArray("job_cancels")?.let { ids ->
                        (0 until ids.length()).any { i -> ids.optString(i) == "job_shell" }
                    } == true
                }.let(::assertNotNull)
                // The row changes because the server answered, not because the tap
                // assumed it: the refreshed snapshot carries the cancelled state.
                awaitEvent(reconnectEvents, "OpenCode job list after cancel") {
                    it is AgentEvent.BackgroundJobs &&
                        it.jobs.any { job -> job.id == "job_shell" && job.status == "cancelled" }
                }

                reconnectAdapter.cancelForm("frm_reconnect")
                awaitState(openCodeState) { state ->
                    state.optJSONArray("form_cancels")?.let { cancels ->
                        (0 until cancels.length()).any { i ->
                            cancels.optJSONObject(i)?.optString("formID") == "frm_reconnect"
                        }
                    } == true
                }.let(::assertNotNull)
                // The SSE collector is a child of this withTimeout scope; it
                // must be cancelled before the block can finish.
                secondCollector?.cancel()
            }
        } finally {
            // Same agent session id on both adapters: one detached server, and
            // deleting the session is what ends it.
            runCatching { secondAdapter?.terminateRemote() }
            runCatching { firstAdapter.terminateRemote() }
            secondAdapter?.close()
            secondCollector?.cancel()
            secondSession?.disconnect()
            firstAdapter.close()
            firstCollector.cancel()
            session.disconnect()
        }
    }

    @Test
    fun `codex clear starts a replacement thread`(): Unit = runBlocking {
        val harnessEvents = CopyOnWriteArrayList<AgentEvent>()
        val ssh = SshClient()
        val session = connectSession()
        val adapter = CodexAppServerAdapter(
            ssh,
            session,
            agent(AgentHarness.CODEX),
            AgentEventSink(capacity = 1024, tag = "codex-clear-e2e"),
        )
        val collector = launch {
            adapter.events.collect { harnessEvents += it }
        }
        try {
            withTimeout(60_000) {
                adapter.connect()
                awaitEvent(harnessEvents, "Codex session start") {
                    it is AgentEvent.SessionStarted && it.remoteSessionId == "thread_mock"
                }
                // `sessionStartSource: "clear"` is the app-server's own marker
                // for a cleared conversation; the mock answers with a new id.
                adapter.runCommand("clear", "")
                awaitEvent(harnessEvents, "Codex replacement thread") {
                    it is AgentEvent.SessionStarted && it.remoteSessionId == "thread_mock_cleared"
                }
                assertEquals("thread_mock_cleared", adapter.remoteSessionId)
            }
        } finally {
            runCatching { adapter.terminateRemote() }
            adapter.close()
            collector.cancel()
            session.disconnect()
        }
    }

    @Test
    fun `claude clear is forwarded and answered with conversation_reset`(): Unit = runBlocking {
        File(claudeState).delete()
        val harnessEvents = CopyOnWriteArrayList<AgentEvent>()
        val ssh = SshClient()
        val session = connectSession()
        val adapter = ClaudeStreamJsonAdapter(
            ssh,
            session,
            agent(AgentHarness.CLAUDE),
            AgentEventSink(capacity = 1024, tag = "claude-clear-e2e"),
        )
        val collector = launch {
            adapter.events.collect { harnessEvents += it }
        }
        try {
            withTimeout(60_000) {
                adapter.connect()
                adapter.sendPrompt("hello")
                awaitEvent(harnessEvents, "Claude session start") {
                    it is AgentEvent.SessionStarted && it.remoteSessionId == "session_mock"
                }
                // /clear is a prompt line to Claude's own input processor; the
                // CLI retires the session id and announces the reset itself.
                adapter.sendPrompt("/clear")
                awaitEvent(harnessEvents, "Claude conversation reset notice") {
                    it is AgentEvent.Status && it.kind == AgentStatusKind.SLASH_CLEARED
                }
                awaitEvent(harnessEvents, "Claude rotated session id") {
                    it is AgentEvent.SessionStarted &&
                        it.remoteSessionId == "session_mock_cleared"
                }
                val clearState = awaitState(claudeState) { state ->
                    state.optJSONArray("clears")?.length()?.let { it > 0 } == true
                }
                assertNotNull(clearState)
            }
        } finally {
            runCatching { adapter.terminateRemote() }
            adapter.close()
            collector.cancel()
            session.disconnect()
        }
    }

    @Test
    fun `opencode clear creates a replacement session and follows its stream`(): Unit = runBlocking {
        File(openCodeState).delete()
        val harnessEvents = CopyOnWriteArrayList<AgentEvent>()
        val ssh = SshClient()
        val session = connectSession()
        val adapter = OpenCodeAdapter(
            ssh,
            session,
            agent(AgentHarness.OPENCODE),
            AgentEventSink(capacity = 1024, tag = "opencode-clear-e2e"),
        )
        val collector = launch {
            adapter.events.collect { harnessEvents += it }
        }
        try {
            withTimeout(90_000) {
                adapter.connect()
                awaitEvent(harnessEvents, "OpenCode session start") {
                    it is AgentEvent.SessionStarted && it.remoteSessionId == "ses_mock"
                }
                // The TUI's /clear is /new: POST /api/session starts the
                // replacement, and the SSE filter must follow the new id.
                adapter.runCommand("clear", "")
                awaitEvent(harnessEvents, "OpenCode replacement session") {
                    it is AgentEvent.SessionStarted &&
                        it.remoteSessionId == "ses_mock_clear_2"
                }
                assertEquals("ses_mock_clear_2", adapter.remoteSessionId)
                val createState = awaitState(openCodeState) { state ->
                    state.optJSONArray("session_creates")?.length() == 2
                }
                assertNotNull(createState)

                adapter.sendPrompt("after clear")
                awaitEvent(harnessEvents, "OpenCode answer in the replacement session") {
                    it is AgentEvent.AssistantDelta &&
                        it.text.contains("Hello from OpenCode mock")
                }
            }
        } finally {
            runCatching { adapter.terminateRemote() }
            adapter.close()
            collector.cancel()
            session.disconnect()
        }
    }

    private fun agent(
        harness: AgentHarness,
        remoteSessionId: String? = null,
    ): AgentSession {
        val now = System.currentTimeMillis()
        return AgentSession(
            id = UUID.randomUUID().toString(),
            connectionId = 1L,
            connectionName = "Local E2E",
            harness = harness,
            workspace = workspace,
            model = null,
            permissionMode = AgentPermissionMode.ASK,
            remoteSessionId = remoteSessionId,
            title = "Local E2E ${harness.id}",
            status = AgentSessionStatus.CONNECTING,
            createdAt = now,
            updatedAt = now,
        )
    }

    private fun connectSession(): Session {
        val jsch = JSch()
        jsch.addIdentity(sshKeyPath!!)
        val session = jsch.getSession(sshUser, sshHost, sshPort)
        session.setConfig("StrictHostKeyChecking", "no")
        session.setConfig("PreferredAuthentications", "publickey")
        session.setTimeout(15_000)
        session.connect(15_000)
        return session
    }

    private fun portIsOpen(): Boolean = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(sshHost, sshPort), 1_000)
        }
        true
    }.getOrDefault(false)

    private suspend fun awaitEvent(
        events: List<AgentEvent>,
        description: String,
        timeoutMs: Long = 20_000,
        predicate: (AgentEvent) -> Boolean,
    ): AgentEvent {
        val found = withTimeoutOrNull(timeoutMs) {
            while (true) {
                events.firstOrNull(predicate)?.let { return@withTimeoutOrNull it }
                delay(50)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
        return found ?: throw AssertionError(
            "Timed out waiting for $description; received: ${events.describe()}"
        )
    }

    private suspend fun awaitState(
        path: String,
        timeoutMs: Long = 10_000,
        predicate: (JSONObject) -> Boolean,
    ): JSONObject? {
        return withTimeoutOrNull(timeoutMs) {
            while (true) {
                val state = runCatching { JSONObject(File(path).readText()) }.getOrNull()
                if (state != null && predicate(state)) return@withTimeoutOrNull state
                delay(50)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
    }

    private fun timelineOf(events: List<AgentEvent>): AgentTimeline {
        var timeline = AgentTimeline()
        events.forEach { timeline = timeline.apply(it) }
        return timeline
    }

    private fun List<AgentEvent>.describe(): String = joinToString("\n") { event ->
        when (event) {
            is AgentEvent.ApprovalRequest ->
                "ApprovalRequest(${event.approval.id}, ${event.approval.kind})"
            is AgentEvent.ApprovalResolved ->
                "ApprovalResolved(${event.approvalId}, decision=${event.decision}, byUser=${event.byUser})"
            is AgentEvent.AssistantDelta -> "AssistantDelta(${event.text})"
            is AgentEvent.AssistantMessage -> "AssistantMessage(${event.text})"
            is AgentEvent.TurnFinished -> "TurnFinished(${event.status})"
            is AgentEvent.SessionStarted -> "SessionStarted(${event.remoteSessionId})"
            is AgentEvent.Status -> "Status(${event.kind}, ${event.arg1})"
            is AgentEvent.Error -> "Error(${event.message})"
            else -> event::class.simpleName.orEmpty()
        }
    }
}
