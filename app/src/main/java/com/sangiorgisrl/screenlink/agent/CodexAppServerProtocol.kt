package com.sangiorgisrl.screenlink.agent

import org.json.JSONArray
import org.json.JSONObject

/** The server-initiated request shapes that need a client answer. */
enum class CodexApprovalMethod {
    COMMAND_EXECUTION,
    FILE_CHANGE,
    PERMISSIONS,
    USER_INPUT,
}

/**
 * Codex app-server protocol (JSON-RPC 2.0 over newline-delimited JSON).
 *
 * The app-server is the integration surface Codex uses for rich clients: it
 * streams thread/turn/item events and asks the client for approvals. The parser
 * accepts unknown methods/fields so a newer Codex version degrades to "no extra
 * UI" instead of breaking the session.
 */
object CodexAppServerProtocol {

    const val CLIENT_NAME = "screenlink"
    const val CLIENT_TITLE = "ScreenLink"
    const val CLIENT_VERSION = "1.1.1"

    /** Bound the model catalogue a single `/models` can render. */
    private const val MAX_MODELS = 64

    /**
     * The question ids that must be answered. Codex documents one to three
     * questions, and the UI renders exactly that many; validating more ids
     * would make a hostile/oversized request impossible to satisfy.
     */
    fun requiredQuestionIds(params: JSONObject?): List<String> =
        params?.optJSONArray("questions")?.let { arr ->
            (0 until minOf(arr.length(), 3)).mapNotNull { i ->
                arr.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }
            }
        }.orEmpty()

    fun initializeRequest(id: Long): String = JSONObject().apply {
        put("id", id)
        put("method", "initialize")
        put("params", JSONObject().apply {
            put("clientInfo", JSONObject().apply {
                put("name", CLIENT_NAME)
                put("title", CLIENT_TITLE)
                put("version", CLIENT_VERSION)
            })
            // request_user_input is an experimental app-server method. Opting in
            // is required for the server to send its structured question request.
            put("capabilities", JSONObject().apply {
                put("experimentalApi", true)
            })
        })
    }.toString()

    fun initializedNotification(): String = JSONObject().apply {
        put("method", "initialized")
        put("params", JSONObject())
    }.toString()

    fun threadStartRequest(
        id: Long,
        model: String?,
        workspace: String,
        permissionMode: AgentPermissionMode,
        /**
         * `sessionStartSource: "clear"` tells app-server this thread replaces a
         * cleared conversation (SessionStart hooks see `source: "clear"`), which
         * is exactly `/clear`. Omitted for an ordinary startup.
         */
        sessionStartSource: String? = null,
    ): String = JSONObject().apply {
        put("id", id)
        put("method", "thread/start")
        put("params", JSONObject().apply {
            if (!model.isNullOrBlank()) put("model", model)
            put("cwd", workspace)
            put("serviceName", CLIENT_NAME)
            // A user's Codex config can be more restrictive; the app never asks
            // for a weaker policy than the selected mode.
            put("approvalPolicy", approvalPolicy(permissionMode))
            put("sandbox", sandboxMode(permissionMode))
            if (!sessionStartSource.isNullOrBlank()) put("sessionStartSource", sessionStartSource)
        })
    }.toString()

    fun threadResumeRequest(
        id: Long,
        threadId: String,
        workspace: String,
        permissionMode: AgentPermissionMode,
        model: String? = null,
    ): String = JSONObject().apply {
        put("id", id)
        put("method", "thread/resume")
        put("params", JSONObject().apply {
            put("threadId", threadId)
            put("cwd", workspace)
            // The app renders its own transcript and never hydrates the full
            // thread history from the server. Asking for metadata only avoids a
            // potentially huge resume response and keeps startup bounded.
            put("excludeTurns", true)
            if (!model.isNullOrBlank()) put("model", model)
            put("approvalPolicy", approvalPolicy(permissionMode))
            put("sandbox", sandboxMode(permissionMode))
        })
    }.toString()

    fun turnStartRequest(id: Long, threadId: String, text: String, model: String?, effort: String? = null): String =
        JSONObject().apply {
            put("id", id)
            put("method", "turn/start")
            put("params", JSONObject().apply {
                put("threadId", threadId)
                if (!model.isNullOrBlank()) put("model", model)
                // The v2 schema types this as anyOf [ReasoningEffort, null]:
                // an omitted key leaves the thread's setting alone, and the
                // adapter only sends levels this app's ladder knows.
                if (!effort.isNullOrBlank()) put("effort", effort)
                put("input", JSONArray().put(JSONObject().apply {
                    put("type", "text")
                    put("text", text)
                }))
            })
        }.toString()

    /**
     * Appending input to an active turn requires the active turn id as a
     * precondition. Sending only the thread id is rejected by the server.
     */
    fun turnSteerRequest(
        id: Long,
        threadId: String,
        text: String,
        expectedTurnId: String,
    ): String = JSONObject().apply {
        put("id", id)
        put("method", "turn/steer")
        put("params", JSONObject().apply {
            put("threadId", threadId)
            put("expectedTurnId", expectedTurnId)
            put("input", JSONArray().put(JSONObject().apply {
                put("type", "text")
                put("text", text)
            }))
        })
    }.toString()

    fun turnInterruptRequest(id: Long, threadId: String, turnId: String): String =
        JSONObject().apply {
            put("id", id)
            put("method", "turn/interrupt")
            put("params", JSONObject().apply {
                put("threadId", threadId)
                put("turnId", turnId)
            })
        }.toString()

    /** `model/list` answers the `/models` command on app-servers that have it. */
    fun modelListRequest(id: Long): String = JSONObject().apply {
        put("id", id)
        put("method", "model/list")
        put("params", JSONObject())
    }.toString()

    /** `thread/compact/start` is the manual compaction the `/compact` command maps to. */
    fun threadCompactStartRequest(id: Long, threadId: String): String = JSONObject().apply {
        put("id", id)
        put("method", "thread/compact/start")
        put("params", JSONObject().apply { put("threadId", threadId) })
    }.toString()

    /**
     * `review/start` runs the built-in reviewer. With no argument it reviews
     * uncommitted changes; an argument names the base branch to diff against.
     * Both targets are documented; anything else stays uncommittedChanges so a
     * stray argument cannot select an unintended target.
     */
    fun reviewStartRequest(id: Long, threadId: String, branch: String?): String = JSONObject().apply {
        put("id", id)
        put("method", "review/start")
        put("params", JSONObject().apply {
            put("threadId", threadId)
            put(
                "target",
                if (branch.isNullOrBlank()) {
                    JSONObject().apply { put("type", "uncommittedChanges") }
                } else {
                    JSONObject().apply {
                        put("type", "baseBranch")
                        put("branch", branch.trim())
                    }
                },
            )
        })
    }.toString()

    /**
     * Descendant threads of [ancestorThreadId]: every subagent the parent
     * spawned, at any depth. The filter is experimental, and the adapter
     * already opts into `experimentalApi` for request_user_input, so no
     * extra handshake is needed. `sourceKinds` is deliberately omitted: with
     * a relationship filter the server includes every source kind, and
     * naming only the subAgent kinds would drop a child whose source the
     * server reports differently.
     */
    fun threadListDescendantsRequest(
        id: Long,
        ancestorThreadId: String,
        limit: Int = 50,
    ): String = JSONObject().apply {
        put("id", id)
        put("method", "thread/list")
        put("params", JSONObject().apply {
            put("ancestorThreadId", ancestorThreadId)
            put("limit", limit)
            put("sortKey", "created_at")
            put("sortDirection", "asc")
        })
    }.toString()

    /** One page of a stored thread's persisted items, oldest first. */
    fun threadItemsListRequest(
        id: Long,
        threadId: String,
        cursor: String? = null,
        limit: Int = 100,
    ): String = JSONObject().apply {
        put("id", id)
        put("method", "thread/items/list")
        put("params", JSONObject().apply {
            put("threadId", threadId)
            if (!cursor.isNullOrBlank()) put("cursor", cursor)
            put("sortDirection", "asc")
            put("limit", limit)
        })
    }.toString()

    /**
     * The descendant threads a `thread/list` answer reported, as background
     * jobs the parent's card can open. The server's `status.type` is the only
     * liveness signal: `active` is running, `idle`/`notLoaded` have finished,
     * and anything else keeps the server's word rather than inventing one.
     * Timestamps arrive in epoch seconds and are converted to millis.
     */
    fun subagentJobsFromResult(message: JSONObject): List<AgentBackgroundJob> {
        val data = message.optJSONObject("result")?.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { i ->
            val thread = data.optJSONObject(i) ?: return@mapNotNull null
            val id = thread.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val status = thread.optJSONObject("status")?.optString("type").orEmpty()
            AgentBackgroundJob(
                id = id,
                kind = "subagent",
                status = when (status) {
                    "active" -> "running"
                    "idle", "notLoaded" -> "completed"
                    "systemError" -> "error"
                    else -> status.ifBlank { "completed" }
                },
                detail = thread.optString("name").takeIf { it.isNotBlank() }
                    ?: thread.optString("preview").takeIf { it.isNotBlank() },
                childSessionId = id,
                startedAt = thread.optLong("createdAt").takeIf { it > 0 }?.let(::epochMillis),
                completedAt = if (status == "active") null
                    else thread.optLong("updatedAt").takeIf { it > 0 }?.let(::epochMillis),
            )
        }
    }

    private fun epochMillis(value: Long): Long =
        if (value < 10_000_000_000L) value * 1_000L else value

    /**
     * History events from a `thread/items/list` page. Each entry carries one
     * persisted `item`; the live `item/started`/`item/completed` parsers are
     * reused by wrapping it in the same params shape, so a child's tool calls
     * render exactly as the parent's would. Text items become history rows
     * keyed by the item id, so a re-read repairs instead of duplicating.
     */
    fun historyEventsFromItems(items: JSONArray): List<AgentEvent> {
        val events = mutableListOf<AgentEvent>()
        for (i in 0 until items.length()) {
            val entry = items.optJSONObject(i) ?: continue
            val item = entry.optJSONObject("item") ?: continue
            val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
            val params = JSONObject().apply { put("item", item) }
            when (item.optString("type")) {
                "userMessage" -> {
                    val text = userMessageText(item)
                    if (text.isNotBlank()) {
                        events += AgentEvent.UserMessage(
                            eventId = id, text = text, history = true, fullHistory = true,
                        )
                    }
                }
                "agentMessage", "reasoning", "plan" -> {
                    for (event in parseCompleted(params)) {
                        events += when (event) {
                            is AgentEvent.AssistantMessage ->
                                event.copy(eventId = id, history = true, fullHistory = true)
                            is AgentEvent.ReasoningMessage ->
                                event.copy(eventId = id, history = true, fullHistory = true)
                            else -> event
                        }
                    }
                }
                "commandExecution", "fileChange", "mcpToolCall",
                "dynamicToolCall", "collabToolCall" -> {
                    events += parseStarted(params)
                    events += parseCompleted(params)
                }
                else -> Unit
            }
        }
        return events
    }

    private fun userMessageText(item: JSONObject): String {
        val content = item.optJSONArray("content") ?: return item.optString("text")
        return buildString {
            for (i in 0 until content.length()) {
                val block = content.optJSONObject(i) ?: continue
                if (block.optString("type") != "text") continue
                val value = block.optString("text")
                if (value.isBlank()) continue
                if (isNotEmpty()) append("\n\n")
                append(value)
            }
        }
    }

    /** One entry of a `model/list` response. */
    data class CodexModel(val id: String, val label: String?, val description: String?)

    /**
     * Parse a `model/list` response leniently: the array has appeared as both
     * `data` and `models`, and the id field as `model` or `id`. Unknown extra
     * fields are ignored; a response this parser cannot read yields no models
     * rather than a crash.
     */
    fun modelsFromResult(message: JSONObject): List<CodexModel> {
        val result = message.optJSONObject("result") ?: return emptyList()
        val arr = result.optJSONArray("data") ?: result.optJSONArray("models") ?: return emptyList()
        return (0 until minOf(arr.length(), MAX_MODELS)).mapNotNull { i ->
            val entry = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = entry.optString("model").takeIf { it.isNotBlank() }
                ?: entry.optString("id").takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            CodexModel(
                id = id,
                // app-server 0.172.0 spells the human name `displayName`; older
                // builds used `name`/`label`, so all three are accepted.
                label = entry.optString("displayName").takeIf { it.isNotBlank() }
                    ?: entry.optString("name").takeIf { it.isNotBlank() }
                    ?: entry.optString("label").takeIf { it.isNotBlank() },
                description = entry.optString("description").takeIf { it.isNotBlank() },
            )
        }
    }

    /**
     * Respond to a server-initiated request with the exact JSON-RPC id and the
     * response shape that request expects. The old implementation sent a bare
     * string (`"accept"`), but app-server deserializes
     * `{ "decision": "accept" }` for command/file requests and a permissions
     * object for permission requests.
     */
    fun approvalResponse(
        id: Any,
        method: CodexApprovalMethod,
        decision: ApprovalDecision,
        params: JSONObject? = null,
    ): String = JSONObject().apply {
        put("id", id)
        val result = when (method) {
            CodexApprovalMethod.COMMAND_EXECUTION,
            CodexApprovalMethod.FILE_CHANGE -> JSONObject().apply {
                put("decision", when (decision) {
                    ApprovalDecision.ALLOW_ONCE -> "accept"
                    ApprovalDecision.ALLOW_SESSION -> "acceptForSession"
                    ApprovalDecision.DENY -> denyDecision(params)
                })
            }
            CodexApprovalMethod.PERMISSIONS -> {
                val requested = params?.optJSONObject("permissions") ?: JSONObject()
                JSONObject().apply {
                    put(
                        "permissions",
                        if (decision == ApprovalDecision.DENY) JSONObject() else requested,
                    )
                    put(
                        "scope",
                        if (decision == ApprovalDecision.ALLOW_SESSION) "session" else "turn",
                    )
                }
            }
            // The adapter routes USER_INPUT through userInputResponse(). This
            // empty-map fallback is fail-closed and is only used if a caller
            // accidentally sends an approval decision for a question request.
            CodexApprovalMethod.USER_INPUT -> JSONObject().apply {
                put("answers", JSONObject())
            }
        }
        put("result", result)
    }.toString()

    /** Response payload for Codex's structured request_user_input request. */
    fun userInputResponse(id: Any, answers: Map<String, List<String>>): String =
        JSONObject().apply {
            put("id", id)
            put("result", JSONObject().apply {
                put("answers", JSONObject().apply {
                    answers.forEach { (questionId, values) ->
                        put(
                            questionId,
                            JSONObject().apply {
                                put("answers", JSONArray(values))
                            },
                        )
                    }
                })
            })
        }.toString()

    /**
     * Fail closed for an MCP elicitation ScreenLink does not render. Leaving it
     * unanswered parks the turn; decline is the documented MCP result and lets
     * Codex continue without granting anything.
     */
    fun elicitationDecline(id: Any): String = JSONObject().apply {
        put("id", id)
        put("result", JSONObject().apply {
            put("action", "decline")
            put("content", JSONObject.NULL)
        })
    }.toString()

    fun approvalMethodOf(method: String): CodexApprovalMethod? = when (method) {
        "item/commandExecution/requestApproval" -> CodexApprovalMethod.COMMAND_EXECUTION
        "item/fileChange/requestApproval" -> CodexApprovalMethod.FILE_CHANGE
        "item/permissions/requestApproval" -> CodexApprovalMethod.PERMISSIONS
        "item/tool/requestUserInput", "tool/requestUserInput" -> CodexApprovalMethod.USER_INPUT
        else -> null
    }

    /** Extract the thread id from a thread/start or thread/resume response. */
    fun threadIdFromResult(message: JSONObject): String? {
        val result = message.optJSONObject("result") ?: return null
        val thread = result.optJSONObject("thread") ?: return null
        return thread.optString("id").takeIf { it.isNotBlank() }
    }

    /** The model Codex actually selected, which may differ from the requested default. */
    fun modelFromThreadResult(message: JSONObject): String? {
        val result = message.optJSONObject("result") ?: return null
        return result.optJSONObject("thread")?.optString("model")?.takeIf { it.isNotBlank() }
            ?: result.optString("model").takeIf { it.isNotBlank() }
    }

    /**
     * Parse a `thread/tokenUsage/updated` notification. Measured against codex
     * 0.173.0: this is the **only** usage channel - `turn/completed` carries no
     * usage at all - so the app-server adapter keeps the latest reading and
     * merges it into the turn's boundary when the turn ends.
     *
     * `total` aggregates the turn's model calls; `last` is the most recent
     * call, whose `totalTokens` is what the model's context held on that call
     * (input plus cache plus output, the same number the Codex TUI measures
     * against the window). `modelContextWindow` is reported by the server;
     * when it is absent the window stays null and no percentage is shown.
     */
    fun tokenUsageOf(params: JSONObject): AgentUsage? {
        val usage = params.optJSONObject("tokenUsage") ?: return null
        val total = usage.optJSONObject("total")
        val last = usage.optJSONObject("last") ?: total
        val contextTokens = last?.let { positiveLong(it, "totalTokens", "total_tokens") }
        val contextWindow = positiveLong(usage, "modelContextWindow", "model_context_window")
        val inputTokens = total?.let { positiveLong(it, "inputTokens", "input_tokens") }
        val outputTokens = total?.let { positiveLong(it, "outputTokens", "output_tokens") }
        if (contextTokens == null && contextWindow == null &&
            inputTokens == null && outputTokens == null
        ) {
            return null
        }
        return AgentUsage(
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            contextTokens = contextTokens,
            contextWindow = contextWindow,
        )
    }

    private fun positiveLong(o: JSONObject, vararg keys: String): Long? {
        for (key in keys) {
            if (o.has(key)) return o.optLong(key).takeIf { it > 0 }
        }
        return null
    }

    /**
     * Attach the harness-reported token usage to the turn's boundary events,
     * filling only what the turn itself did not carry. A server version that
     * reports usage on `turn/completed` keeps its own numbers; the live
     * notification fills the gaps (context size, and input/output on 0.173.0
     * where the boundary has none).
     */
    fun mergeTurnUsage(events: List<AgentEvent>, reported: AgentUsage?): List<AgentEvent> {
        if (reported == null) return events
        return events.map { event ->
            if (event !is AgentEvent.TurnFinished) event
            else event.copy(usage = mergeUsage(event.usage, reported))
        }
    }

    /** Field-wise merge: the boundary keeps what it already reported. */
    private fun mergeUsage(base: AgentUsage?, reported: AgentUsage): AgentUsage = AgentUsage(
        inputTokens = base?.inputTokens ?: reported.inputTokens,
        outputTokens = base?.outputTokens ?: reported.outputTokens,
        costUsd = base?.costUsd ?: reported.costUsd,
        contextTokens = base?.contextTokens ?: reported.contextTokens,
        contextWindow = base?.contextWindow ?: reported.contextWindow,
    )

    /**
     * Parse one server message. Returns normalized events; JSON-RPC responses are
     * handled by the adapter (it owns the request-id map), so they produce none.
     */
    fun parse(message: JSONObject): List<AgentEvent> {
        val method = message.optString("method").takeIf { it.isNotBlank() } ?: return emptyList()
        val params = message.optJSONObject("params") ?: JSONObject()
        return when (method) {
            "item/agentMessage/delta" -> {
                val text = deltaOf(params)
                if (text.isEmpty()) emptyList() else listOf(AgentEvent.AssistantDelta(text = text))
            }

            "item/plan/delta" -> {
                val text = deltaOf(params)
                if (text.isEmpty()) emptyList() else listOf(AgentEvent.ReasoningDelta(text = text))
            }

            "item/reasoning/summaryTextDelta", "item/reasoning/textDelta" -> {
                val text = deltaOf(params)
                if (text.isEmpty()) emptyList() else listOf(AgentEvent.ReasoningDelta(text = text))
            }

            "item/commandExecution/outputDelta" -> {
                val text = deltaOf(params)
                if (text.isEmpty()) emptyList()
                else listOf(
                    AgentEvent.ToolOutput(
                        toolId = itemIdOf(params),
                        text = text,
                    )
                )
            }

            // The legacy apply_patch stream is still emitted by some hosts.
            "item/fileChange/outputDelta" -> {
                val text = deltaOf(params)
                if (text.isEmpty()) emptyList()
                else listOf(AgentEvent.ToolOutput(toolId = itemIdOf(params), text = text))
            }

            "item/started" -> parseStarted(params)
            "item/completed" -> parseCompleted(params)

            "item/commandExecution/requestApproval" -> listOf(
                AgentEvent.ApprovalRequest(
                    approval = AgentApproval(
                        id = requestId(message, params),
                        title = params.optString("reason").takeIf { it.isNotBlank() } ?: "",
                        description = params.optString("cwd").takeIf { it.isNotBlank() }
                            ?.let { "Working directory: $it" },
                        toolName = "Command",
                        command = commandOf(params),
                        allowSession = supportsSessionScope(params),
                    )
                )
            )

            "item/fileChange/requestApproval" -> listOf(
                AgentEvent.ApprovalRequest(
                    approval = AgentApproval(
                        id = requestId(message, params),
                        title = params.optString("reason").takeIf { it.isNotBlank() } ?: "",
                        description = params.optString("grantRoot").takeIf { it.isNotBlank() }
                            ?.let { "Root: $it" },
                        toolName = "File change",
                        allowSession = supportsSessionScope(params),
                    )
                )
            )

            "item/permissions/requestApproval" -> listOf(
                AgentEvent.ApprovalRequest(
                    approval = AgentApproval(
                        id = requestId(message, params),
                        title = params.optString("reason").takeIf { it.isNotBlank() } ?: "",
                        description = params.optJSONObject("permissions")?.toString()
                            ?: params.toString(),
                        toolName = "Permissions",
                    )
                )
            )

            "item/tool/requestUserInput", "tool/requestUserInput" -> listOf(
                AgentEvent.ApprovalRequest(
                    approval = AgentApproval(
                        id = requestId(message, params),
                        title = "",
                        toolName = params.optString("tool").takeIf { it.isNotBlank() },
                        kind = AgentApprovalKind.USER_INPUT,
                        questions = questionsOf(params),
                        // Questions are not permission grants. The UI renders a
                        // question form and sends userInputResponse() instead.
                        allowSession = false,
                    )
                )
            )

            "serverRequest/resolved" -> {
                val id = params.opt("requestId") ?: params.opt("approvalId")
                if (id == null) emptyList() else listOf(
                    AgentEvent.ApprovalResolved(approvalId = id.toString())
                )
            }

            "turn/started" -> listOf(
                AgentEvent.Status(
                    text = "Codex turn started",
                    kind = AgentStatusKind.CODEX_TURN_STARTED,
                )
            )
            "turn/completed" -> turnCompleted(params)
            "turn/failed" -> listOf(AgentEvent.Error(message = errorMessage(params)))
            "thread/started" -> {
                val threadId = params.optJSONObject("thread")?.optString("id")
                    ?.takeIf { it.isNotBlank() }
                if (threadId == null) emptyList()
                else listOf(
                    AgentEvent.SessionStarted(
                        remoteSessionId = threadId,
                        model = params.optJSONObject("thread")?.optString("model")
                            ?.takeIf { it.isNotBlank() },
                    )
                )
            }
            "thread/status/changed" -> {
                val status = params.opt("status")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
                if (status == null) emptyList() else listOf(
                    AgentEvent.Status(
                        text = "Thread status: $status",
                        kind = AgentStatusKind.CODEX_THREAD_STATUS,
                        arg1 = status,
                    )
                )
            }
            // The conversation was summarised: any context reading measured
            // before this moment no longer describes what the context holds,
            // so the timeline retires it until a newer turn reports.
            "thread/compacted" -> listOf(
                AgentEvent.Status(
                    text = "Codex compacted the conversation",
                    kind = AgentStatusKind.CODEX_COMPACTED,
                )
            )
            "error" -> {
                val message = errorMessage(params)
                if (params.optBoolean("willRetry", false)) {
                    listOf(
                        AgentEvent.Status(
                            text = "Codex retry: $message",
                            kind = AgentStatusKind.CODEX_RETRY,
                            arg1 = message,
                        )
                    )
                } else {
                    listOf(AgentEvent.Error(message = message))
                }
            }
            else -> emptyList()
        }
    }

    private fun approvalPolicy(mode: AgentPermissionMode): String = when (mode) {
        AgentPermissionMode.ASK -> "on-request"
        // Plan mode is enforced by a read-only sandbox; asking for approval would
        // only invite the model to request write access it cannot use.
        AgentPermissionMode.PLAN -> "never"
        // Codex has no "accept edits only" approval policy. Never weaken command
        // approvals to emulate it; the harness still asks.
        AgentPermissionMode.ACCEPT_EDITS -> "on-request"
    }

    private fun sandboxMode(mode: AgentPermissionMode): String = when (mode) {
        AgentPermissionMode.PLAN -> "read-only"
        AgentPermissionMode.ASK, AgentPermissionMode.ACCEPT_EDITS -> "workspace-write"
    }

    private fun parseStarted(params: JSONObject): List<AgentEvent> {
        val item = params.optJSONObject("item") ?: return emptyList()
        val id = item.optString("id").takeIf { it.isNotBlank() } ?: itemIdOf(params)
        return when (item.optString("type")) {
            "commandExecution" -> listOf(
                AgentEvent.ToolStarted(
                    toolId = id,
                    name = "Command",
                    input = buildString {
                        val cmd = commandOf(item)
                        if (cmd.isNotBlank()) append(cmd)
                        val cwd = item.optString("cwd")
                        if (cwd.isNotBlank()) {
                            if (isNotEmpty()) append("\n\n")
                            append("cwd: ").append(cwd)
                        }
                    }.takeIf { it.isNotBlank() },
                )
            )
            "fileChange" -> listOf(
                AgentEvent.ToolStarted(toolId = id, name = "File change")
            )
            "mcpToolCall", "dynamicToolCall", "collabToolCall" -> listOf(
                AgentEvent.ToolStarted(
                    toolId = id,
                    name = item.optString("tool").takeIf { it.isNotBlank() }
                        ?: item.optString("name").takeIf { it.isNotBlank() }
                        ?: "Tool",
                    input = jsonText(item.opt("arguments")),
                )
            )
            "agentMessage", "reasoning", "plan", "userMessage" -> emptyList()
            else -> listOf(
                AgentEvent.ToolStarted(
                    toolId = id,
                    name = item.optString("type").ifBlank { "Tool" },
                )
            )
        }
    }

    private fun parseCompleted(params: JSONObject): List<AgentEvent> {
        val item = params.optJSONObject("item") ?: return emptyList()
        val id = item.optString("id").takeIf { it.isNotBlank() } ?: itemIdOf(params)
        return when (item.optString("type")) {
            "agentMessage" -> {
                val text = item.optString("text")
                if (text.isBlank()) emptyList()
                else listOf(AgentEvent.AssistantMessage(eventId = id, text = text))
            }
            "reasoning" -> {
                val text = reasoningText(item)
                if (text.isBlank()) emptyList()
                else listOf(AgentEvent.ReasoningMessage(eventId = id, text = text))
            }
            "plan" -> {
                val text = item.optString("text")
                if (text.isBlank()) emptyList()
                else listOf(AgentEvent.ReasoningMessage(eventId = id, text = text))
            }
            "commandExecution" -> {
                val out = buildList {
                    item.optString("aggregatedOutput").takeIf { it.isNotBlank() }?.let {
                        // The full value supersedes the deltas already shown.
                        add(AgentEvent.ToolOutput(toolId = id, text = it, replace = true))
                    }
                    add(
                        AgentEvent.ToolFinished(
                            toolId = id,
                            status = item.optString("status").ifBlank { "completed" },
                            exitCode = if (item.has("exitCode")) item.optInt("exitCode") else null,
                        )
                    )
                }
                out
            }
            "fileChange" -> {
                val patch = patchOf(item)
                buildList {
                    if (patch.isNotBlank()) {
                        add(AgentEvent.Diff(eventId = id, path = pathOf(item), patch = patch))
                    }
                    add(AgentEvent.ToolFinished(toolId = id, status = item.optString("status").ifBlank { "completed" }))
                }
            }
            "mcpToolCall", "dynamicToolCall", "collabToolCall" -> {
                val out = jsonText(item.opt("contentItems"))
                buildList {
                    if (!out.isNullOrBlank()) add(AgentEvent.ToolOutput(toolId = id, text = out, replace = true))
                    add(AgentEvent.ToolFinished(toolId = id, status = item.optString("status").ifBlank { "completed" }))
                }
            }
            else -> listOf(AgentEvent.ToolFinished(toolId = id, status = item.optString("status").ifBlank { "completed" }))
        }
    }

    private fun turnCompleted(params: JSONObject): List<AgentEvent> {
        val turn = params.optJSONObject("turn")
        val status = turn?.optString("status")?.takeIf { it.isNotBlank() }
            ?: params.optString("status").takeIf { it.isNotBlank() }
            ?: "completed"
        val usage = turn?.optJSONObject("usage")?.let {
            AgentUsage(
                inputTokens = if (it.has("inputTokens")) it.optLong("inputTokens")
                else if (it.has("input_tokens")) it.optLong("input_tokens") else null,
                outputTokens = if (it.has("outputTokens")) it.optLong("outputTokens")
                else if (it.has("output_tokens")) it.optLong("output_tokens") else null,
                costUsd = if (it.has("costUsd")) it.optDouble("costUsd") else null,
            )
        }
        val events = mutableListOf<AgentEvent>()
        if (status != "completed" && status != "interrupted") {
            val error = turn?.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                ?: turn?.optString("error")?.takeIf { it.isNotBlank() }
                ?: "Codex turn $status"
            events += AgentEvent.Error(message = error)
        }
        events += AgentEvent.TurnFinished(status = status, usage = usage)
        return events
    }

    private fun reasoningText(item: JSONObject): String {
        val parts = mutableListOf<String>()
        item.optJSONArray("summary")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(parts::add)
        }
        item.optJSONArray("content")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(parts::add)
        }
        if (parts.isEmpty()) item.optString("text").takeIf { it.isNotBlank() }?.let(parts::add)
        return parts.joinToString("\n\n")
    }

    /**
     * Codex may advertise a restricted decision set (for example a managed
     * human-command checkpoint only allows accept/decline/cancel). Do not offer a
     * session-wide grant the server says is unavailable.
     */
    /**
     * Respect a restricted decision set. A managed checkpoint may allow
     * `cancel` but not `decline`; sending an unavailable value is rejected.
     */
    private fun denyDecision(params: JSONObject?): String {
        val decisions = params?.optJSONArray("availableDecisions") ?: return "decline"
        val values = (0 until decisions.length()).mapNotNull { i ->
            when (val value = decisions.opt(i)) {
                is String -> value
                is JSONObject -> if (value.has("cancel")) "cancel" else null
                else -> null
            }
        }
        return when {
            values.contains("decline") -> "decline"
            values.contains("cancel") -> "cancel"
            else -> "decline"
        }
    }

    private fun supportsSessionScope(params: JSONObject): Boolean {
        if (params.optString("kind").equals("humanCommand", ignoreCase = true)) return false
        val decisions = params.optJSONArray("availableDecisions") ?: return true
        return (0 until decisions.length()).any { i ->
            val value = decisions.opt(i)
            when (value) {
                is String -> value == "acceptForSession"
                is JSONObject -> value.has("acceptForSession")
                else -> false
            }
        }
    }

    private fun questionsOf(params: JSONObject): List<AgentQuestion> {
        val arr = params.optJSONArray("questions") ?: return emptyList()
        // Codex documents one to three questions. Cap hostile/oversized input
        // so a single approval cannot make the Compose form unbounded.
        return (0 until minOf(arr.length(), 3)).mapNotNull { i ->
            val q = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = q.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val options = q.optJSONArray("options")?.let { opts ->
                (0 until minOf(opts.length(), 8)).mapNotNull { j ->
                    val option = opts.optJSONObject(j) ?: return@mapNotNull null
                    val label = option.optString("label").takeIf { it.isNotBlank() }
                        ?: return@mapNotNull null
                    AgentQuestionOption(
                        label = label,
                        description = option.optString("description").takeIf { it.isNotBlank() },
                    )
                }
            }.orEmpty()
            AgentQuestion(
                id = id,
                header = q.optString("header"),
                question = q.optString("question"),
                options = options,
                isOther = q.optBoolean("isOther", false),
                isSecret = q.optBoolean("isSecret", false),
            )
        }
    }

    private fun requestId(message: JSONObject, params: JSONObject): String {
        val id = message.opt("id") ?: params.opt("itemId") ?: params.opt("requestId")
        return id?.toString()?.takeIf { it.isNotBlank() } ?: newId()
    }

    private fun itemIdOf(params: JSONObject): String =
        params.optString("itemId").takeIf { it.isNotBlank() }
            ?: params.optString("turnId").takeIf { it.isNotBlank() }
            ?: "item"

    private fun deltaOf(params: JSONObject): String {
        val value = params.opt("delta") ?: params.opt("text") ?: params.opt("chunk")
        return value?.toString()?.takeIf { it != "null" }.orEmpty()
    }

    private fun commandOf(o: JSONObject): String {
        val value = o.opt("command") ?: o.opt("cmd") ?: return ""
        return when (value) {
            is JSONArray -> (0 until value.length()).joinToString(" ") { value.optString(it) }
            else -> value.toString()
        }
    }

    private fun patchOf(item: JSONObject): String {
        item.optString("patch").takeIf { it.isNotBlank() }?.let { return it }
        val changes = item.optJSONArray("changes") ?: return ""
        return (0 until changes.length()).joinToString("\n") { i ->
            val change = changes.optJSONObject(i) ?: return@joinToString ""
            val path = change.optString("path")
            val diff = change.optString("diff").ifBlank { change.optString("patch") }
            if (path.isBlank()) diff else "--- $path\n$diff"
        }
    }

    private fun pathOf(item: JSONObject): String? {
        item.optString("path").takeIf { it.isNotBlank() }?.let { return it }
        val changes = item.optJSONArray("changes")
        return changes?.optJSONObject(0)?.optString("path")?.takeIf { it.isNotBlank() }
    }

    private fun errorMessage(params: JSONObject): String {
        val error = params.optJSONObject("error") ?: params
        return error.optString("message").takeIf { it.isNotBlank() }
            ?: error.toString()
    }
}
