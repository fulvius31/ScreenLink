package com.sangiorgisrl.screenlink.agent

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Background work: what OpenCode keeps running after the turn that started it.
 *
 * Every expectation here is taken from opencode v2.4.2's own schemas/routes, not
 * from what a client would find convenient. The routes are also probed on the
 * live server by the local E2E suite; what this file pins is how the answers are
 * read, including what must stay invisible.
 */
class OpenCodeBackgroundTest {

    private fun parseV2(json: String): List<AgentEvent> =
        OpenCodeProtocol.parseEvent(OpenCodeApiVersion.V2, JSONObject(json))

    @Test
    fun `background and job routes exist only on the v2 line`() {
        assertNull(OpenCodeProtocol.backgroundPath(OpenCodeApiVersion.V1, "ses 1"))
        assertNull(OpenCodeProtocol.jobsPath(OpenCodeApiVersion.V1, "ses 1"))
        assertNull(OpenCodeProtocol.jobCancelPath(OpenCodeApiVersion.V1, "job 1"))
        // A session id is a path segment, so it has to be escaped like every other.
        assertEquals(
            "/api/session/ses%201/background",
            OpenCodeProtocol.backgroundPath(OpenCodeApiVersion.V2, "ses 1"),
        )
        // descendants=true is what makes a subagent's own job visible from the
        // parent session, which is where the user is looking.
        assertEquals(
            "/api/experimental/job?sessionID=ses-1&descendants=true",
            OpenCodeProtocol.jobsPath(OpenCodeApiVersion.V2, "ses-1"),
        )
        assertEquals(
            "/api/experimental/job/job-1/cancel",
            OpenCodeProtocol.jobCancelPath(OpenCodeApiVersion.V2, "job-1"),
        )
    }

    @Test
    fun `job records keep the kind and status the server used`() {
        val jobs = OpenCodeProtocol.jobsFromJson(
            JSONObject(
                """
                {"data":[
                  {"id":"job_shell","sessionID":"ses-1","kind":"shell","status":"running",
                   "title":"Build","shellID":"sh1","command":"./gradlew build",
                   "time":{"started":1700000000000}},
                  {"id":"job_sub","sessionID":"ses-1","kind":"subagent","status":"completed",
                   "childSessionID":"ses-child","agent":"explore","description":"Map repo",
                   "time":{"started":1,"completed":2}},
                  {"id":"job_new","sessionID":"ses-1","kind":"music","status":"paused"}
                ]}
                """.trimIndent(),
            ),
        )
        assertEquals(3, jobs.size)
        val shell = jobs[0]
        assertEquals("job_shell", shell.id)
        assertEquals("shell", shell.kind)
        assertTrue(shell.isRunning)
        // The command is what tells two shell jobs apart on one row.
        assertEquals("./gradlew build", shell.detail)
        assertEquals(1700000000000L, shell.startedAt)
        assertNull(shell.completedAt)
        val subagent = jobs[1]
        assertEquals("ses-child", subagent.childSessionId)
        assertEquals("Map repo", subagent.detail)
        assertEquals(2L, subagent.completedAt)
        assertEquals(false, subagent.isRunning)
        // A kind this app has never seen must still be listed: hiding work that is
        // running on the user's server is worse than showing an unfamiliar word.
        assertEquals("music", jobs[2].kind)
        assertEquals("paused", jobs[2].status)
        assertEquals(false, jobs[2].isRunning)
    }

    @Test
    fun `a job list is only read as a job list`() {
        // Entries without an id cannot be cancelled or refreshed, and a non-object
        // is not a job at all.
        val jobs = OpenCodeProtocol.jobsFromJson(
            JSONObject("""{"data":[{"kind":"shell"},{"id":"ok","kind":"shell"},"nope"]}"""),
        )
        assertEquals(listOf("ok"), jobs.map { it.id })
        // A response of the wrong shape is "no jobs", not a crash and not a
        // fabricated row.
        assertTrue(OpenCodeProtocol.jobsFromJson(JSONObject("""{"data":"unexpected"}""")).isEmpty())
        assertTrue(OpenCodeProtocol.jobsFromJson(JSONObject("""{ }""")).isEmpty())
    }

    @Test
    fun `a background shell shows up while it runs and reports its result`() {
        val started = parseV2(
            """
            {"type":"session.shell.started","data":{"sessionID":"ses-1",
             "shell":{"id":"sh1","status":"running","command":"sleep 5 && echo done",
                      "cwd":"/srv/app","shell":"/bin/sh","pid":4242}}}
            """.trimIndent(),
        )
        val start = started.single() as AgentEvent.ToolStarted
        // Namespaced by the shell id: a shell and a tool call live in different
        // namespaces and their ids must not overwrite each other's row.
        assertEquals("shell:sh1", start.toolId)
        assertEquals("Shell", start.name)
        assertEquals("sleep 5 && echo done in /srv/app", start.input)

        val ended = parseV2(
            """
            {"type":"session.shell.ended","data":{"sessionID":"ses-1",
             "shell":{"id":"sh1","status":"completed","command":"sleep 5","exit":0},
             "output":"done"}}
            """.trimIndent(),
        )
        val output = ended.first() as AgentEvent.ToolOutput
        assertEquals("shell:sh1", output.toolId)
        assertEquals("done", output.text)
        assertTrue(output.replace)
        val finished = ended.last() as AgentEvent.ToolFinished
        assertEquals("completed", finished.status)
        assertEquals(0, finished.exitCode)

        // A non-zero exit is a failure, and the code has to survive to the row:
        // "it stopped" and "it stopped with 127" are different facts.
        val failed = parseV2(
            """
            {"type":"session.shell.ended","data":{"sessionID":"ses-1",
             "shell":{"id":"sh2","status":"error","command":"false","exit":127}}}
            """.trimIndent(),
        )
        val failedFinish = failed.last() as AgentEvent.ToolFinished
        assertEquals("shell:sh2", failedFinish.toolId)
        assertEquals("failed", failedFinish.status)
        assertEquals(127, failedFinish.exitCode)
    }

    @Test
    fun `tool progress is shown when it is readable and silent when it is not`() {
        val events = parseV2(
            """
            {"type":"session.tool.progress","data":{"sessionID":"ses-1","id":"tool-1",
             "metadata":{"message":"compiling 3 of 7 modules"}}}
            """.trimIndent(),
        )
        val progress = events.single() as AgentEvent.ToolOutput
        assertEquals("tool-1", progress.toolId)
        assertEquals("compiling 3 of 7 modules", progress.text)
        assertTrue(progress.replace)

        // The server types metadata as an arbitrary object. Dumping it would put
        // raw JSON in the transcript, so nothing is emitted instead.
        assertTrue(
            parseV2(
                """
                {"type":"session.tool.progress","data":{"sessionID":"ses-1","id":"tool-1",
                 "metadata":{"counts":{"files":7},"nested":{"a":1}}}}
                """.trimIndent(),
            ).isEmpty()
        )
        assertTrue(
            parseV2("""{"type":"session.tool.progress","data":{"sessionID":"ses-1"}}""").isEmpty()
        )
    }

    @Test
    fun `the inbox reports how background results reach the agent`() {
        for ((type, kind) in listOf(
            "session.inbox.enqueued" to AgentStatusKind.OPENCODE_INBOX_QUEUED,
            "session.inbox.delivered" to AgentStatusKind.OPENCODE_INBOX_DELIVERED,
            "session.inbox.cancelled" to AgentStatusKind.OPENCODE_INBOX_CANCELLED,
        )) {
            val event = parseV2(
                """{"type":"$type","data":{"sessionID":"ses-1",
                   "item":{"type":"synthetic","payload":{},"delivery":"idle"}}}""",
            ).single() as AgentEvent.Status
            assertEquals(kind, event.kind)
            // The row is localized through the kind, so the fallback text only has
            // to be readable when it is not.
            assertTrue(event.text.contains("background work"))
        }
    }

    @Test
    fun `subagents come from the session list by parentID, not the empty job list`() {
        // Measured on v2.6.7: GET /api/experimental/job answers {"data":[]} for
        // every session, parents with dozens of child sessions included, while
        // /api/session?parentID=<id> returns the children. The row is built
        // from the session record, so a finished child still shows up.
        assertEquals(
            "/api/session?parentID=ses-1&limit=1000",
            OpenCodeProtocol.sessionListPath(OpenCodeApiVersion.V2, "ses-1"),
        )
        assertEquals(
            "/session?parentID=ses%201&limit=1000",
            OpenCodeProtocol.sessionListPath(OpenCodeApiVersion.V1, "ses 1"),
        )
        val jobs = OpenCodeProtocol.subagentJobsFromSessionList(
            JSONObject(
                """
                {"data":[
                  {"id":"ses-child","parentID":"ses-1","agent":"general",
                   "outcome":"succeeded","title":"Review fix bullet 1",
                   "time":{"created":1,"busy":2,"idle":3}},
                  {"id":"ses-busy","parentID":"ses-1","agent":"explore",
                   "outcome":"failed","title":"Still working",
                   "time":{"created":1,"busy":5,"idle":3}},
                  {"id":"ses-failed","parentID":"ses-1","agent":"general",
                   "outcome":"failed","title":"Died",
                   "time":{"created":1,"busy":2,"idle":3}},
                  {"id":"ses-stopped","parentID":"ses-1","agent":"general",
                   "outcome":"interrupted","title":"Stopped",
                   "time":{"created":1,"busy":2,"idle":3}}
                ]}
                """.trimIndent(),
            ),
        )
        assertEquals(4, jobs.size)
        val done = jobs[0]
        assertEquals("ses-child", done.id)
        assertEquals("ses-child", done.childSessionId)
        assertEquals("subagent", done.kind)
        assertEquals("completed", done.status)
        assertEquals("Review fix bullet 1", done.title)
        assertEquals("general", done.detail)
        assertEquals(1L, done.startedAt)
        assertEquals(3L, done.completedAt)
        // Session-derived rows have no job id to cancel.
        assertEquals(false, done.cancellable)
        assertTrue(done.opensChildSession)
        // A busy stamp newer than the last idle wins over a stale outcome.
        assertEquals("running", jobs[1].status)
        assertNull(jobs[1].completedAt)
        assertEquals("error", jobs[2].status)
        assertEquals("cancelled", jobs[3].status)
        assertTrue(OpenCodeProtocol.subagentJobsFromSessionList(JSONObject("""{ }""")).isEmpty())
    }

    @Test
    fun `a job list answer becomes one snapshot event`() {
        val jobs = OpenCodeProtocol.jobsFromJson(
            JSONObject("""{"data":[{"id":"job-1","kind":"codemode","status":"running"}]}"""),
        )
        assertEquals(1, jobs.size)
        assertEquals("codemode", jobs.single().kind)
        assertNotNull(OpenCodeProtocol.progressText(JSONObject("""{"title":"working"}""")))
        assertNull(OpenCodeProtocol.progressText(null))
    }
}
