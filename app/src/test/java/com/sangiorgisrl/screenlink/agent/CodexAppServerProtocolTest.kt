package com.sangiorgisrl.screenlink.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CodexAppServerProtocolTest {

    @Test
    fun `initialize carries the client identity and initialized is a notification`() {
        val init = JSONObject(CodexAppServerProtocol.initializeRequest(7))
        assertEquals(7, init.getInt("id"))
        assertEquals("initialize", init.getString("method"))
        assertEquals(
            "ScreenLink",
            init.getJSONObject("params").getJSONObject("clientInfo").getString("title"),
        )
        assertTrue(
            init.getJSONObject("params").getJSONObject("capabilities")
                .getBoolean("experimentalApi")
        )
        val initialized = JSONObject(CodexAppServerProtocol.initializedNotification())
        assertEquals("initialized", initialized.getString("method"))
        assertFalse(initialized.has("id"))
        assertTrue(initialized.has("params"))
    }

    @Test
    fun `thread start carries the absolute cwd and the selected safety policy`() {
        val ask = JSONObject(
            CodexAppServerProtocol.threadStartRequest(
                id = 1,
                model = "gpt-test",
                workspace = "/srv/app",
                permissionMode = AgentPermissionMode.ASK,
            )
        ).getJSONObject("params")
        assertEquals("/srv/app", ask.getString("cwd"))
        assertEquals("gpt-test", ask.getString("model"))
        assertEquals("on-request", ask.getString("approvalPolicy"))
        assertEquals("workspace-write", ask.getString("sandbox"))

        val plan = JSONObject(
            CodexAppServerProtocol.threadStartRequest(
                id = 2,
                model = null,
                workspace = "/srv/app",
                permissionMode = AgentPermissionMode.PLAN,
            )
        ).getJSONObject("params")
        assertEquals("never", plan.getString("approvalPolicy"))
        assertEquals("read-only", plan.getString("sandbox"))
        assertFalse(plan.has("model"))
    }

    @Test
    fun `thread start marks a cleared conversation only when asked`() {
        val clear = JSONObject(
            CodexAppServerProtocol.threadStartRequest(
                id = 2,
                model = null,
                workspace = "/srv/app",
                permissionMode = AgentPermissionMode.ASK,
                sessionStartSource = "clear",
            )
        ).getJSONObject("params")
        assertEquals("clear", clear.getString("sessionStartSource"))

        val ordinary = JSONObject(
            CodexAppServerProtocol.threadStartRequest(
                id = 3,
                model = null,
                workspace = "/srv/app",
                permissionMode = AgentPermissionMode.ASK,
            )
        ).getJSONObject("params")
        assertFalse(ordinary.has("sessionStartSource"))
    }

    @Test
    fun `turn start carries the model and effort overrides only when set`() {
        val withOverrides = JSONObject(
            CodexAppServerProtocol.turnStartRequest(
                id = 3,
                threadId = "thread-1",
                text = "hi",
                model = "gpt-test",
                effort = "high",
            )
        ).getJSONObject("params")
        assertEquals("gpt-test", withOverrides.getString("model"))
        assertEquals("high", withOverrides.getString("effort"))

        // The default level sends nothing, so the thread keeps its own setting
        // and an older server never sees an unknown key.
        val bare = JSONObject(
            CodexAppServerProtocol.turnStartRequest(
                id = 4,
                threadId = "thread-1",
                text = "hi",
                model = null,
                effort = null,
            )
        ).getJSONObject("params")
        assertFalse(bare.has("model"))
        assertFalse(bare.has("effort"))
    }

    @Test
    fun `thread resume requests metadata only and reapplies the selected model and policy`() {
        val params = JSONObject(
            CodexAppServerProtocol.threadResumeRequest(
                id = 9,
                threadId = "thread-1",
                workspace = "/srv/app",
                permissionMode = AgentPermissionMode.ASK,
                model = "gpt-test",
            )
        ).getJSONObject("params")
        assertEquals("thread-1", params.getString("threadId"))
        assertEquals("/srv/app", params.getString("cwd"))
        assertEquals("gpt-test", params.getString("model"))
        assertEquals("on-request", params.getString("approvalPolicy"))
        assertEquals("workspace-write", params.getString("sandbox"))
        assertTrue(params.getBoolean("excludeTurns"))
    }

    @Test
    fun `MCP elicitation declines fail closed with the documented result`() {
        val response = JSONObject(CodexAppServerProtocol.elicitationDecline(77))
        assertEquals(77, response.getInt("id"))
        val result = response.getJSONObject("result")
        assertEquals("decline", result.getString("action"))
        assertTrue(result.isNull("content"))
    }

    @Test
    fun `steer requires the active turn id and interrupt requires the turn id`() {
        val steer = JSONObject(
            CodexAppServerProtocol.turnSteerRequest(3, "thread-1", "focus on tests", "turn-9")
        ).getJSONObject("params")
        assertEquals("thread-1", steer.getString("threadId"))
        assertEquals("turn-9", steer.getString("expectedTurnId"))
        assertEquals("focus on tests", steer.getJSONArray("input").getJSONObject(0).getString("text"))

        val interrupt = JSONObject(
            CodexAppServerProtocol.turnInterruptRequest(4, "thread-1", "turn-9")
        ).getJSONObject("params")
        assertEquals("thread-1", interrupt.getString("threadId"))
        assertEquals("turn-9", interrupt.getString("turnId"))
    }

    @Test
    fun `command and file approvals use the documented decision object`() {
        val command = JSONObject(
            CodexAppServerProtocol.approvalResponse(
                id = 11,
                method = CodexApprovalMethod.COMMAND_EXECUTION,
                decision = ApprovalDecision.ALLOW_SESSION,
            )
        )
        assertEquals(11, command.getInt("id"))
        assertEquals("acceptForSession", command.getJSONObject("result").getString("decision"))

        val file = JSONObject(
            CodexAppServerProtocol.approvalResponse(
                id = "req-2",
                method = CodexApprovalMethod.FILE_CHANGE,
                decision = ApprovalDecision.DENY,
            )
        )
        assertEquals("decline", file.getJSONObject("result").getString("decision"))
    }

    @Test
    fun `permissions approvals grant only the requested subset and honor session scope`() {
        val params = JSONObject().apply {
            put(
                "permissions",
                JSONObject().apply {
                    put("network", JSONObject().apply { put("enabled", true) })
                },
            )
        }
        val allowed = JSONObject(
            CodexAppServerProtocol.approvalResponse(
                id = 5,
                method = CodexApprovalMethod.PERMISSIONS,
                decision = ApprovalDecision.ALLOW_SESSION,
                params = params,
            )
        ).getJSONObject("result")
        assertEquals("session", allowed.getString("scope"))
        assertTrue(allowed.getJSONObject("permissions").getJSONObject("network").getBoolean("enabled"))

        val denied = JSONObject(
            CodexAppServerProtocol.approvalResponse(
                id = 6,
                method = CodexApprovalMethod.PERMISSIONS,
                decision = ApprovalDecision.DENY,
                params = params,
            )
        ).getJSONObject("result")
        assertEquals("turn", denied.getString("scope"))
        assertEquals(0, denied.getJSONObject("permissions").length())
    }

    @Test
    fun `request user input settles fail closed with an empty answer map`() {
        val response = JSONObject(
            CodexAppServerProtocol.approvalResponse(
                id = 8,
                method = CodexApprovalMethod.USER_INPUT,
                decision = ApprovalDecision.ALLOW_ONCE,
            )
        ).getJSONObject("result")
        assertEquals(0, response.getJSONObject("answers").length())
    }

    @Test
    fun `request user input carries questions and answers in the documented shape`() {
        val message = JSONObject().apply {
            put("id", 9)
            put("method", "item/tool/requestUserInput")
            put(
                "params",
                JSONObject().apply {
                    put("threadId", "thread-1")
                    put("turnId", "turn-1")
                    put("itemId", "item-1")
                    put(
                        "questions",
                        org.json.JSONArray().put(
                            JSONObject().apply {
                                put("id", "q1")
                                put("header", "Target")
                                put("question", "Which environment?")
                                put("isOther", true)
                                put("isSecret", false)
                                put(
                                    "options",
                                    org.json.JSONArray().put(
                                        JSONObject().apply {
                                            put("label", "staging")
                                            put("description", "The staging server")
                                        }
                                    )
                                )
                            }
                        )
                    )
                },
            )
        }
        val approval = (CodexAppServerProtocol.parse(message).single() as AgentEvent.ApprovalRequest).approval
        assertEquals(AgentApprovalKind.USER_INPUT, approval.kind)
        assertEquals("9", approval.id)
        assertFalse(approval.allowSession)
        assertEquals(1, approval.questions.size)
        val question = approval.questions.single()
        assertEquals("q1", question.id)
        assertEquals("Which environment?", question.question)
        assertTrue(question.isOther)
        assertEquals("staging", question.options.single().label)

        val response = JSONObject(
            CodexAppServerProtocol.userInputResponse(
                id = 9,
                answers = mapOf("q1" to listOf("production")),
            )
        )
        assertEquals(9, response.getInt("id"))
        assertEquals(
            "production",
            response.getJSONObject("result").getJSONObject("answers")
                .getJSONObject("q1").getJSONArray("answers").getString(0),
        )
        assertEquals(CodexApprovalMethod.USER_INPUT, CodexAppServerProtocol.approvalMethodOf("tool/requestUserInput"))
    }

    @Test
    fun `streaming deltas and item lifecycle become normalized events`() {
        val delta = CodexAppServerProtocol.parse(
            JSONObject().apply {
                put("method", "item/agentMessage/delta")
                put("params", JSONObject().apply { put("itemId", "msg-1"); put("delta", "Hello") })
            }
        )
        assertEquals("Hello", (delta.single() as AgentEvent.AssistantDelta).text)

        val reasoning = CodexAppServerProtocol.parse(
            JSONObject().apply {
                put("method", "item/reasoning/summaryTextDelta")
                put("params", JSONObject().apply { put("delta", "thinking") })
            }
        )
        assertEquals("thinking", (reasoning.single() as AgentEvent.ReasoningDelta).text)

        val output = CodexAppServerProtocol.parse(
            JSONObject().apply {
                put("method", "item/commandExecution/outputDelta")
                put("params", JSONObject().apply { put("itemId", "cmd-1"); put("delta", "ok\n") })
            }
        )
        val toolOutput = output.single() as AgentEvent.ToolOutput
        assertEquals("cmd-1", toolOutput.toolId)
        assertEquals("ok\n", toolOutput.text)
        assertFalse(toolOutput.replace)

        val completed = CodexAppServerProtocol.parse(
            JSONObject().apply {
                put("method", "item/completed")
                put(
                    "params",
                    JSONObject().apply {
                        put(
                            "item",
                            JSONObject().apply {
                                put("type", "commandExecution")
                                put("id", "cmd-1")
                                put("command", "ls")
                                put("cwd", "/srv/app")
                                put("status", "completed")
                                put("aggregatedOutput", "a\nb\n")
                                put("exitCode", 0)
                            },
                        )
                    },
                )
            }
        )
        val finalOutput = completed.first { it is AgentEvent.ToolOutput } as AgentEvent.ToolOutput
        assertTrue(finalOutput.replace)
        val finished = completed.first { it is AgentEvent.ToolFinished } as AgentEvent.ToolFinished
        assertEquals(0, finished.exitCode)
    }

    @Test
    fun `reasoning completion reads summary and content arrays`() {
        val events = CodexAppServerProtocol.parse(
            JSONObject().apply {
                put("method", "item/completed")
                put(
                    "params",
                    JSONObject().apply {
                        put(
                            "item",
                            JSONObject().apply {
                                put("type", "reasoning")
                                put("id", "r-1")
                                put("summary", org.json.JSONArray().put("first"))
                                put("content", org.json.JSONArray().put("second"))
                            },
                        )
                    },
                )
            }
        )
        assertEquals("first\n\nsecond", (events.single() as AgentEvent.ReasoningMessage).text)
    }

    @Test
    fun `approval requests are surfaced with their exact wire ids`() {
        val events = CodexAppServerProtocol.parse(
            JSONObject().apply {
                put("id", 42)
                put("method", "item/commandExecution/requestApproval")
                put(
                    "params",
                    JSONObject().apply {
                        put("itemId", "cmd-1")
                        put("threadId", "thread-1")
                        put("turnId", "turn-1")
                        put("command", "rm -rf build")
                        put("cwd", "/srv/app")
                        put("reason", "Clean build output")
                    },
                )
            }
        )
        val approval = (events.single() as AgentEvent.ApprovalRequest).approval
        assertEquals("42", approval.id)
        assertEquals("rm -rf build", approval.command)
        assertEquals("Clean build output", approval.title)
    }

    @Test
    fun `server request resolved clears an approval without inventing a decision`() {
        val events = CodexAppServerProtocol.parse(
            JSONObject().apply {
                put("method", "serverRequest/resolved")
                put("params", JSONObject().apply { put("requestId", 42); put("threadId", "thread-1") })
            }
        )
        val resolved = events.single() as AgentEvent.ApprovalResolved
        assertEquals("42", resolved.approvalId)
        assertNull(resolved.decision)
    }

    @Test
    fun `a completed compaction is surfaced so the timeline can retire the context reading`() {
        val events = CodexAppServerProtocol.parse(
            JSONObject().apply {
                put("method", "thread/compacted")
                put("params", JSONObject().apply { put("threadId", "thread-1") })
            }
        )
        val status = events.single() as AgentEvent.Status
        assertEquals(AgentStatusKind.CODEX_COMPACTED, status.kind)
    }

    @Test
    fun `a failed turn reports an error and a terminal boundary`() {
        val events = CodexAppServerProtocol.parse(
            JSONObject().apply {
                put("method", "turn/completed")
                put(
                    "params",
                    JSONObject().apply {
                        put(
                            "turn",
                            JSONObject().apply {
                                put("id", "turn-1")
                                put("status", "failed")
                                put("error", JSONObject().apply { put("message", "context window exceeded") })
                            },
                        )
                    },
                )
            }
        )
        assertEquals(2, events.size)
        assertEquals("context window exceeded", (events[0] as AgentEvent.Error).message)
        assertEquals("failed", (events[1] as AgentEvent.TurnFinished).status)
    }

    @Test
    fun `a retrying error is a status rather than a terminal error`() {
        val events = CodexAppServerProtocol.parse(
            JSONObject().apply {
                put("method", "error")
                put(
                    "params",
                    JSONObject().apply {
                        put("willRetry", true)
                        put("error", JSONObject().apply { put("message", "overloaded") })
                    },
                )
            }
        )
        assertTrue(events.single() is AgentEvent.Status)
    }

    @Test
    fun `thread started carries the remote identity`() {
        val events = CodexAppServerProtocol.parse(
            JSONObject().apply {
                put("method", "thread/started")
                put(
                    "params",
                    JSONObject().apply {
                        put("thread", JSONObject().apply { put("id", "thread-1"); put("model", "gpt-test") })
                    },
                )
            }
        )
        val started = events.single() as AgentEvent.SessionStarted
        assertEquals("thread-1", started.remoteSessionId)
        assertEquals("gpt-test", started.model)
        val result = JSONObject().apply {
            put("result", JSONObject().apply {
                put("thread", JSONObject().apply {
                    put("id", "thread-2")
                    put("model", "gpt-selected")
                })
            })
        }
        assertEquals("thread-2", CodexAppServerProtocol.threadIdFromResult(result))
        assertEquals("gpt-selected", CodexAppServerProtocol.modelFromThreadResult(result))
    }

    @Test
    fun `a restricted decision set maps deny to an available cancel`() {
        val params = JSONObject().apply {
            put("availableDecisions", JSONArray().put("accept").put("cancel"))
        }
        val response = JSONObject(
            CodexAppServerProtocol.approvalResponse(
                55,
                CodexApprovalMethod.COMMAND_EXECUTION,
                ApprovalDecision.DENY,
                params,
            )
        )
        assertEquals("cancel", response.getJSONObject("result").getString("decision"))
    }

    @Test
    fun `required question ids are capped to the three the card renders`() {
        val questions = JSONArray()
        repeat(5) { i ->
            questions.put(JSONObject().apply { put("id", "q$i") })
        }
        val params = JSONObject().apply { put("questions", questions) }
        assertEquals(
            listOf("q0", "q1", "q2"),
            CodexAppServerProtocol.requiredQuestionIds(params),
        )
        assertEquals(emptyList<String>(), CodexAppServerProtocol.requiredQuestionIds(null))
        assertEquals(
            listOf("only"),
            CodexAppServerProtocol.requiredQuestionIds(
                JSONObject().apply {
                    put("questions", JSONArray().put(JSONObject().put("id", "only")))
                }
            ),
        )
    }

    @Test
    fun `the token usage notification is parsed in the measured 0_173_0 shape`() {
        val params = JSONObject(
            """
            {
              "threadId": "th-1",
              "turnId": "tn-1",
              "tokenUsage": {
                "total": {
                  "totalTokens": 6271,
                  "inputTokens": 6246,
                  "cachedInputTokens": 0,
                  "cacheWriteInputTokens": 0,
                  "outputTokens": 25,
                  "reasoningOutputTokens": 0
                },
                "last": {
                  "totalTokens": 6271,
                  "inputTokens": 6246,
                  "outputTokens": 25
                },
                "modelContextWindow": 258400
              }
            }
            """.trimIndent()
        )
        val usage = CodexAppServerProtocol.tokenUsageOf(params)
        assertNotNull(usage)
        // The context is what the last call held; input/output are the turn's
        // totals, and the window is the one the server itself reported.
        assertEquals(6271L, usage!!.contextTokens)
        assertEquals(258_400L, usage.contextWindow)
        assertEquals(6246L, usage.inputTokens)
        assertEquals(25L, usage.outputTokens)
    }

    @Test
    fun `a token usage notification without usable fields yields no usage`() {
        assertNull(CodexAppServerProtocol.tokenUsageOf(JSONObject("{}")))
        assertNull(CodexAppServerProtocol.tokenUsageOf(JSONObject("""{"tokenUsage":{}}""")))
    }

    @Test
    fun `turn usage fills the boundary gaps without overwriting reported numbers`() {
        val boundary = AgentEvent.TurnFinished(
            eventId = "t1",
            at = 2,
            status = "completed",
            usage = AgentUsage(inputTokens = 10, outputTokens = 4),
        )
        val untouched = AgentEvent.SessionStarted(
            eventId = "s1",
            at = 1,
            remoteSessionId = "remote-1",
            model = "m",
        )
        val reported = AgentUsage(
            inputTokens = 6246,
            outputTokens = 25,
            contextTokens = 6271,
            contextWindow = 258_400,
        )
        val merged = CodexAppServerProtocol.mergeTurnUsage(listOf(untouched, boundary), reported)
        assertEquals(untouched, merged[0])
        val usage = (merged[1] as AgentEvent.TurnFinished).usage
        // A boundary that reported its own numbers keeps them; the live
        // notification only fills the gaps it alone knows.
        assertEquals(10L, usage!!.inputTokens)
        assertEquals(4L, usage.outputTokens)
        assertEquals(6271L, usage.contextTokens)
        assertEquals(258_400L, usage.contextWindow)
    }

    @Test
    fun `a turn with no reported usage is left unchanged`() {
        val boundary = AgentEvent.TurnFinished(eventId = "t1", at = 2, status = "completed")
        val merged = CodexAppServerProtocol.mergeTurnUsage(listOf(boundary), null)
        assertEquals(boundary, merged[0])
    }
}
