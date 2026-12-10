package com.sangiorgisrl.screenlink.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * Claude Code's documented print-mode stream protocol.
 *
 * The CLI is launched with:
 *   claude -p --input-format stream-json --output-format stream-json --verbose
 *          --include-partial-messages --replay-user-messages
 *
 * User messages and control responses are written as JSONL to stdin; assistant,
 * tool, result and control_request frames arrive as JSONL on stdout. Permission
 * asks arrive as `can_use_tool` control requests and are answered with a
 * `control_response`, which is the same mechanism the Agent SDK uses.
 */
object ClaudeStreamJsonProtocol {

    /** Bound on one `/models` catalogue: enough to choose from, short enough to read. */
    const val MAX_MODELS = 100

    fun initializeRequest(requestId: String): String = JSONObject().apply {
        put("type", "control_request")
        put("request_id", requestId)
        put("request", JSONObject().apply { put("subtype", "initialize") })
    }.toString()

    /**
     * The SDK's `SDKUserMessage` wire shape: the content is an array of blocks
     * and the message carries the session id (empty for a new session).
     */
    fun userMessage(text: String, sessionId: String = ""): String = JSONObject().apply {
        put("type", "user")
        put("session_id", sessionId)
        put("message", JSONObject().apply {
            put("role", "user")
            put("content", JSONArray().put(JSONObject().apply {
                put("type", "text")
                put("text", text)
            }))
        })
        put("parent_tool_use_id", JSONObject.NULL)
    }.toString()

    fun approvalResponse(
        requestId: String,
        decision: ApprovalDecision,
        updatedPermissions: JSONArray? = null,
        toolUseId: String? = null,
        denialMessage: String = "Denied by the user in ScreenLink",
    ): String {
        val response = if (decision == ApprovalDecision.DENY) {
            JSONObject().apply {
                put("behavior", "deny")
                put("message", denialMessage)
                put("interrupt", false)
            }
        } else {
            JSONObject().apply {
                put("behavior", "allow")
                if (decision == ApprovalDecision.ALLOW_SESSION &&
                    updatedPermissions != null && updatedPermissions.length() > 0
                ) {
                    put("updatedPermissions", updatedPermissions)
                }
            }
        }
        response.put(
            "decisionClassification",
            when (decision) {
                ApprovalDecision.ALLOW_ONCE -> "user_temporary"
                ApprovalDecision.ALLOW_SESSION -> "user_permanent"
                ApprovalDecision.DENY -> "user_reject"
            },
        )
        if (!toolUseId.isNullOrBlank()) response.put("toolUseID", toolUseId)
        return controlResponse(requestId, response)
    }

    /**
     * Answer Claude's AskUserQuestion tool. The tool's own input schema is
     * preserved, with `answers` keyed by the exact question text (the SDK's
     * AskUserQuestionOutput shape); multi-select answers are comma-separated.
     */
    fun questionResponse(
        requestId: String,
        updatedInput: JSONObject,
        toolUseId: String? = null,
    ): String {
        val response = JSONObject().apply {
            put("behavior", "allow")
            put("updatedInput", updatedInput)
            put("decisionClassification", "user_temporary")
            if (!toolUseId.isNullOrBlank()) put("toolUseID", toolUseId)
        }
        return controlResponse(requestId, response)
    }

    private fun controlResponse(requestId: String, response: JSONObject): String =
        JSONObject().apply {
            put("type", "control_response")
            put("response", JSONObject().apply {
                put("subtype", "success")
                put("request_id", requestId)
                put("response", response)
            })
        }.toString()

    /**
     * Fail closed for an MCP elicitation ScreenLink does not render. Leaving it
     * unanswered can park the CLI indefinitely; declining is the documented
     * MCP result and keeps the turn moving.
     */
    fun elicitationDecline(requestId: String): String = JSONObject().apply {
        put("type", "control_response")
        put("response", JSONObject().apply {
            put("subtype", "success")
            put("request_id", requestId)
            put("response", JSONObject().apply { put("action", "decline") })
        })
    }.toString()

    /**
     * Concrete permission suggestions from a can_use_tool request, for
     * allow-session. A malformed or empty entry is not a grantable rule; offering
     * "allow for session" for one would send an update the CLI cannot apply.
     */
    fun permissionSuggestions(message: JSONObject): JSONArray? {
        val raw = message.optJSONObject("request")?.optJSONArray("permission_suggestions")
            ?: return null
        val valid = JSONArray()
        for (i in 0 until raw.length()) {
            val item = raw.optJSONObject(i) ?: continue
            if (!isConcretePermissionUpdate(item)) continue
            valid.put(JSONObject(item.toString()))
        }
        return valid.takeIf { it.length() > 0 }
    }

    private fun isConcretePermissionUpdate(item: JSONObject): Boolean = when (item.optString("type")) {
        "addRules", "replaceRules", "removeRules" -> hasConcreteRule(item.optJSONArray("rules"))
        "addDirectories", "removeDirectories" -> hasNonBlankString(item.optJSONArray("directories"))
        "setMode" -> item.optString("mode").isNotBlank()
        else -> false
    }

    private fun hasConcreteRule(rules: JSONArray?): Boolean {
        if (rules == null) return false
        for (i in 0 until rules.length()) {
            val rule = rules.optJSONObject(i) ?: continue
            if (rule.optString("toolName").isNotBlank() ||
                rule.optString("ruleContent").isNotBlank()
            ) {
                return true
            }
        }
        return false
    }

    private fun hasNonBlankString(values: JSONArray?): Boolean {
        if (values == null) return false
        for (i in 0 until values.length()) {
            if (values.optString(i).isNotBlank()) return true
        }
        return false
    }

    fun interruptRequest(requestId: String): String = JSONObject().apply {
        put("type", "control_request")
        put("request_id", requestId)
        put("request", JSONObject().apply { put("subtype", "interrupt") })
    }.toString()

    /**
     * `/model`: the SDK's runtime model switch. An empty model resets to the
     * CLI default; the adapter only sends non-empty ids.
     */
    fun setModelRequest(requestId: String, model: String): String = JSONObject().apply {
        put("type", "control_request")
        put("request_id", requestId)
        put("request", JSONObject().apply {
            put("subtype", "set_model")
            put("model", model)
        })
    }.toString()

    /**
     * `/models`: the CLI's own model catalogue. Measured against Claude Code
     * 2.1.289 - the subtype is `list_models` (`get_models` is rejected), and the
     * answer is `{subtype:"success", response:{models:[{value,displayName,…}]}}`.
     */
    fun listModelsRequest(requestId: String): String = JSONObject().apply {
        put("type", "control_request")
        put("request_id", requestId)
        put("request", JSONObject().apply { put("subtype", "list_models") })
    }.toString()

    /** One `/models` entry. [value] is what `set_model` expects, so it is what the user types back. */
    data class ClaudeModel(val value: String, val label: String?, val description: String?)

    /**
     * Parse the `list_models` control response. [inner] is the `response` object of
     * the `control_response` frame (the shape `sendControlAndAwait` hands back).
     * A missing `models` array is an empty catalogue, not a parse failure.
     */
    fun modelsFromControl(inner: JSONObject): List<ClaudeModel> {
        val payload = inner.optJSONObject("response") ?: inner
        val arr = payload.optJSONArray("models") ?: return emptyList()
        return (0 until minOf(arr.length(), MAX_MODELS)).mapNotNull { i ->
            val entry = arr.optJSONObject(i) ?: return@mapNotNull null
            val value = entry.optString("value").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            ClaudeModel(
                value = value,
                label = entry.optString("displayName").takeIf { it.isNotBlank() },
                description = entry.optString("description").takeIf { it.isNotBlank() },
            )
        }
    }

    /** `/permissions`: the SDK's runtime permission-mode switch. */
    fun setPermissionModeRequest(requestId: String, mode: String): String = JSONObject().apply {
        put("type", "control_request")
        put("request_id", requestId)
        put("request", JSONObject().apply {
            put("subtype", "set_permission_mode")
            put("mode", mode)
        })
    }.toString()

    /**
     * Map a user-typed mode word onto Claude's wire mode name. The app's own
     * `ask` word is accepted so the autocomplete hint and the launch flag do
     * not disagree. Anything else returns null and the caller shows usage.
     */
    fun claudeModeOf(argument: String): String? = when (
        argument.lowercase().replace(" ", "").replace("-", "")
    ) {
        "default", "ask" -> "default"
        "plan" -> "plan"
        "acceptedits" -> "acceptEdits"
        else -> null
    }

    /**
     * Per-process parser state: Claude's streaming input JSON deltas are keyed by
     * content-block index, not by tool id, so the start block has to be remembered.
     */
    class State {
        internal val toolByIndex = mutableMapOf<Int, String>()
        var sessionId: String? = null
        var model: String? = null
        var lastResult: JSONObject? = null
    }

    fun parse(message: JSONObject, state: State): List<AgentEvent> {
        return when (message.optString("type")) {
            "system" -> parseSystem(message, state)
            "stream_event" -> parseStreamEvent(message, state)
            "assistant" -> parseAssistant(message)
            "user" -> parseUser(message)
            "result" -> parseResult(message, state)
            "control_request" -> parseControlRequest(message)
            "control_cancel_request" -> {
                val requestId = message.optString("request_id").takeIf { it.isNotBlank() }
                if (requestId == null) emptyList() else listOf(
                    AgentEvent.ApprovalResolved(approvalId = requestId)
                )
            }
            "control_response", "keep_alive" -> emptyList()
            "conversation_reset" -> {
                // Emitted when Claude resets mid-stream, e.g. a forwarded /clear.
                // The old session id rides this frame and the replacement arrives
                // in the next system/init; `trigger` is informational and absent
                // on older CLIs, but every reset frame means the context was
                // discarded, so it is always safe to announce.
                listOf(
                    AgentEvent.Status(
                        text = "Claude cleared the conversation",
                        kind = AgentStatusKind.SLASH_CLEARED,
                    )
                )
            }
            else -> emptyList()
        }
    }

    private fun parseSystem(message: JSONObject, state: State): List<AgentEvent> {
        return when (message.optString("subtype")) {
            "init" -> {
                val sessionId = message.optString("session_id").takeIf { it.isNotBlank() }
                val model = message.optString("model").takeIf { it.isNotBlank() }
                state.sessionId = sessionId
                state.model = model
                if (sessionId == null) emptyList() else listOf(
                    AgentEvent.SessionStarted(remoteSessionId = sessionId, model = model)
                )
            }
            "api_retry" -> {
                val attempt = "${message.optInt("attempt")}/${message.optInt("max_retries")}"
                listOf(
                    AgentEvent.Status(
                        text = "Claude API retry $attempt",
                        kind = AgentStatusKind.CLAUDE_API_RETRY,
                        arg1 = attempt,
                    )
                )
            }
            "permission_denied" -> listOf(
                AgentEvent.Error(
                    message = message.optString("message").ifBlank {
                        "Claude Code denied a tool call"
                    },
                    // A denial is surfaced, but the CLI can continue the turn.
                    terminal = false,
                )
            )
            "informational" -> {
                val text = message.optString("content")
                if (text.isBlank()) emptyList() else listOf(AgentEvent.Status(text = text))
            }
            "compact_boundary" -> listOf(
                AgentEvent.Status(
                    text = "Claude compacted the conversation",
                    kind = AgentStatusKind.CLAUDE_COMPACTED,
                )
            )
            "status" -> {
                val status = message.optString("status").takeIf { it.isNotBlank() }
                if (status == null) emptyList() else listOf(
                    AgentEvent.Status(
                        text = "Claude status: $status",
                        kind = AgentStatusKind.CLAUDE_STATUS,
                        arg1 = status,
                    )
                )
            }
            "control_request_progress" -> emptyList()
            else -> emptyList()
        }
    }

    private fun parseStreamEvent(message: JSONObject, state: State): List<AgentEvent> {
        val event = message.optJSONObject("event") ?: return emptyList()
        return when (event.optString("type")) {
            "content_block_start" -> {
                val index = event.optInt("index", -1)
                val block = event.optJSONObject("content_block") ?: return emptyList()
                when (block.optString("type")) {
                    "tool_use" -> {
                        val id = block.optString("id").takeIf { it.isNotBlank() } ?: return emptyList()
                        if (index >= 0) state.toolByIndex[index] = id
                        listOf(
                            AgentEvent.ToolStarted(
                                toolId = id,
                                name = block.optString("name").ifBlank { "Tool" },
                                input = jsonText(block.opt("input")),
                            )
                        )
                    }
                    else -> emptyList()
                }
            }
            "content_block_delta" -> {
                val index = event.optInt("index", -1)
                val delta = event.optJSONObject("delta") ?: return emptyList()
                when (delta.optString("type")) {
                    "text_delta" -> listOf(AgentEvent.AssistantDelta(text = delta.optString("text")))
                    "thinking_delta" -> listOf(AgentEvent.ReasoningDelta(text = delta.optString("thinking")))
                    "input_json_delta" -> {
                        val toolId = state.toolByIndex[index]
                        if (toolId == null) emptyList() else listOf(
                            AgentEvent.ToolInputDelta(
                                toolId = toolId,
                                text = delta.optString("partial_json"),
                            )
                        )
                    }
                    else -> emptyList()
                }
            }
            "message_start" -> listOf(
                AgentEvent.Status(
                    text = "Claude is responding",
                    kind = AgentStatusKind.CLAUDE_RESPONDING,
                )
            )
            "message_delta" -> emptyList()
            "message_stop" -> emptyList()
            "content_block_stop" -> emptyList()
            else -> emptyList()
        }
    }

    private fun parseAssistant(message: JSONObject): List<AgentEvent> {
        val content = message.optJSONObject("message")?.optJSONArray("content") ?: return emptyList()
        val events = mutableListOf<AgentEvent>()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            when (block.optString("type")) {
                "text" -> {
                    val text = block.optString("text")
                    if (text.isNotBlank()) events += AgentEvent.AssistantMessage(text = text)
                }
                "thinking" -> {
                    val text = block.optString("thinking")
                    if (text.isNotBlank()) events += AgentEvent.ReasoningMessage(text = text)
                }
                "tool_use" -> {
                    val id = block.optString("id").takeIf { it.isNotBlank() }
                    if (id != null) events += AgentEvent.ToolStarted(
                        toolId = id,
                        name = block.optString("name").ifBlank { "Tool" },
                        input = jsonText(block.opt("input")),
                    )
                }
            }
        }
        return events
    }

    private fun parseUser(message: JSONObject): List<AgentEvent> {
        val content = message.optJSONObject("message")?.optJSONArray("content") ?: return emptyList()
        val events = mutableListOf<AgentEvent>()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            if (block.optString("type") != "tool_result") continue
            val id = block.optString("tool_use_id").takeIf { it.isNotBlank() } ?: continue
            val text = contentOf(block.opt("content"))
            if (text.isNotBlank()) events += AgentEvent.ToolOutput(toolId = id, text = text)
            val isError = block.optBoolean("is_error", false)
            events += AgentEvent.ToolFinished(
                toolId = id,
                status = if (isError) "failed" else "completed",
            )
        }
        return events
    }

    private fun parseResult(message: JSONObject, state: State): List<AgentEvent> {
        state.lastResult = message
        val subtype = message.optString("subtype")
        // The documented error subtypes are error_during_execution,
        // error_max_turns, error_max_budget_usd and
        // error_max_structured_output_retries. Treat any `error*` subtype as
        // failed even if a producer forgot to set is_error.
        val isError = message.optBoolean("is_error", false) || subtype.startsWith("error")
        val result = message.optString("result")
        val errorText = result.takeIf { it.isNotBlank() } ?: message.optJSONArray("errors")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val item = arr.opt(i)
                when (item) {
                    is JSONObject -> item.optString("message").ifBlank { item.toString() }
                    else -> item?.toString()
                }
            }.joinToString("\n")
        }.orEmpty()
        val usage = message.optJSONObject("usage")?.let { u ->
            val input = if (u.has("input_tokens")) u.optLong("input_tokens") else null
            // Anthropic splits the prompt: `input_tokens` is the uncached part,
            // the two cache buckets are the rest of what the model read. The
            // context is the sum; the window comes from `modelUsage`, which the
            // result carries per model (parsed defensively - an expired or
            // partial result can leave it empty).
            val cacheCreate = if (u.has("cache_creation_input_tokens")) {
                u.optLong("cache_creation_input_tokens")
            } else {
                0L
            }
            val cacheRead = if (u.has("cache_read_input_tokens")) {
                u.optLong("cache_read_input_tokens")
            } else {
                0L
            }
            AgentUsage(
                inputTokens = input,
                outputTokens = if (u.has("output_tokens")) u.optLong("output_tokens") else null,
                costUsd = if (message.has("total_cost_usd")) message.optDouble("total_cost_usd") else null,
                contextTokens = input?.plus(cacheCreate)?.plus(cacheRead),
                contextWindow = contextWindowFromModelUsage(message.optJSONObject("modelUsage")),
            )
        }
        // `subtype: "success"` can still carry is_error=true for an API error;
        // the turn status must follow is_error rather than the subtype label.
        val status = if (isError) "error"
        else message.optString("subtype").ifBlank { "success" }
        val events = mutableListOf<AgentEvent>()
        if (isError) {
            events += AgentEvent.Error(
                message = errorText.ifBlank { "Claude turn failed" }
            )
        } else if (result.isNotBlank()) {
            // The final result repeats the assistant text for the common case, and
            // the reducer de-duplicates it. Older/partial-message-off CLIs only
            // send the result, so this is also what makes their transcript visible.
            events += AgentEvent.AssistantMessage(text = result)
        }
        events += AgentEvent.TurnFinished(status = status, usage = usage)
        return events
    }

    /**
     * The context window the result reports for its model. `modelUsage` maps
     * model names to per-model usage objects that carry `contextWindow`; the
     * first positive value wins. A missing or empty map stays null - the
     * percentage is only shown against a window the harness itself reported.
     */
    private fun contextWindowFromModelUsage(modelUsage: JSONObject?): Long? {
        modelUsage ?: return null
        val keys = modelUsage.keys()
        while (keys.hasNext()) {
            val entry = modelUsage.optJSONObject(keys.next()) ?: continue
            val window = entry.optLong("contextWindow").takeIf { it > 0 }
                ?: entry.optLong("context_window").takeIf { it > 0 }
            if (window != null) return window
        }
        return null
    }

    private fun parseControlRequest(message: JSONObject): List<AgentEvent> {
        val request = message.optJSONObject("request") ?: return emptyList()
        val requestId = message.optString("request_id").takeIf { it.isNotBlank() } ?: return emptyList()
        return when (request.optString("subtype")) {
            "can_use_tool" -> {
                val toolName = request.optString("tool_name").ifBlank { "tool" }
                val requiresUserInteraction = request.optBoolean("requires_user_interaction", false)
                if (requiresUserInteraction && toolName != ASK_USER_QUESTION) {
                    // The tool's own approval card is the interaction surface and
                    // ScreenLink does not render it. The adapter sends a fail-closed
                    // deny; the parser must not offer an allow button that would
                    // leave the tool without the input it needs.
                    return listOf(
                        AgentEvent.Status(
                            text = "Claude requested an interactive tool that ScreenLink cannot render",
                            kind = AgentStatusKind.CLAUDE_INTERACTION_UNSUPPORTED,
                            arg1 = toolName,
                        )
                    )
                }
                if (toolName == ASK_USER_QUESTION) {
                    val questions = questionsOf(request.optJSONObject("input"))
                    return if (questions.isEmpty()) {
                        listOf(
                            AgentEvent.Status(
                                text = "Claude sent a question request with no answerable questions",
                                kind = AgentStatusKind.CLAUDE_INTERACTION_UNSUPPORTED,
                                arg1 = toolName,
                            )
                        )
                    } else {
                        listOf(
                            AgentEvent.ApprovalRequest(
                                approval = AgentApproval(
                                    id = requestId,
                                    title = request.optString("title").takeIf { it.isNotBlank() }
                                        ?: "",
                                    description = request.optString("description")
                                        .takeIf { it.isNotBlank() },
                                    toolName = toolName,
                                    kind = AgentApprovalKind.USER_INPUT,
                                    questions = questions,
                                    allowSession = false,
                                )
                            )
                        )
                    }
                }
                val input = jsonText(request.opt("input"))
                val suggestionsArray = permissionSuggestions(message)
                val suggestions = suggestionsArray?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.toString() }
                }.orEmpty()
                val suppressAlwaysAllow = request.optBoolean("suppress_always_allow_rule", false)
                listOf(
                    AgentEvent.ApprovalRequest(
                        approval = AgentApproval(
                            id = requestId,
                            title = request.optString("title").takeIf { it.isNotBlank() }
                                ?: request.optString("display_name").takeIf { it.isNotBlank() }
                                ?: "",
                            description = request.optString("description").takeIf { it.isNotBlank() }
                                ?: request.optString("decision_reason").takeIf { it.isNotBlank() }
                                ?: request.optString("blocked_path").takeIf { it.isNotBlank() }
                                    ?.let { "Blocked path: $it" },
                            toolName = toolName,
                            command = commandOf(request),
                            input = input,
                            suggestions = suggestions,
                            // Claude can only grant session-wide permission when
                            // it supplied a concrete rule; some asks explicitly
                            // forbid a persistent rule.
                            allowSession = suggestionsArray != null && !suppressAlwaysAllow,
                        )
                    )
                )
            }
            "request_user_dialog" -> listOf(
                AgentEvent.Status(
                    text = "Claude requested an interactive dialog that ScreenLink cannot render",
                    kind = AgentStatusKind.CLAUDE_DIALOG_UNSUPPORTED,
                    arg1 = request.optString("dialog_kind").takeIf { it.isNotBlank() }
                        ?: "unknown",
                )
            )
            else -> emptyList()
        }
    }

    internal const val ASK_USER_QUESTION: String = "AskUserQuestion"

    /**
     * Claude's AskUserQuestion input. The UI keys answers by these synthetic ids;
     * the adapter maps them back to the question text on the wire.
     */
    fun questionsOf(input: JSONObject?): List<AgentQuestion> {
        val arr = input?.optJSONArray("questions") ?: return emptyList()
        // Claude documents one to four questions with two to four options.
        // Cap oversized input so one ask cannot make the Compose form unbounded.
        return (0 until minOf(arr.length(), 4)).mapNotNull { i ->
            val q = arr.optJSONObject(i) ?: return@mapNotNull null
            val text = q.optString("question").takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val options = q.optJSONArray("options")?.let { opts ->
                (0 until minOf(opts.length(), 4)).mapNotNull { j ->
                    val option = opts.optJSONObject(j) ?: return@mapNotNull null
                    val label = option.optString("label").takeIf { it.isNotBlank() }
                        ?: return@mapNotNull null
                    val description = option.optString("description").takeIf { it.isNotBlank() }
                    val preview = option.optString("preview").takeIf { it.isNotBlank() }
                    AgentQuestionOption(
                        label = label,
                        description = listOfNotNull(description, preview).joinToString("\n\n")
                            .takeIf { it.isNotBlank() },
                    )
                }
            }.orEmpty()
            AgentQuestion(
                id = "q$i",
                header = q.optString("header"),
                question = text,
                options = options,
                // Claude always supplies its own Other choice; expose free text.
                isOther = true,
                multiSelect = q.optBoolean("multiSelect", false),
            )
        }
    }

    private fun commandOf(request: JSONObject): String? {
        val input = request.optJSONObject("input") ?: return null
        val command = input.optString("command")
        return command.takeIf { it.isNotBlank() }
    }

    private fun jsonText(value: Any?): String? = when (value) {
        null, JSONObject.NULL -> null
        is String -> value.takeIf { it.isNotBlank() }
        is JSONObject -> value.takeIf { it.length() > 0 }?.toString()
        is JSONArray -> value.takeIf { it.length() > 0 }?.toString()
        else -> value.toString().takeIf { it != "null" }
    }

    private fun contentOf(value: Any?): String = when (value) {
        is String -> value
        is JSONArray -> (0 until value.length()).joinToString("\n") { i ->
            when (val item = value.opt(i)) {
                is JSONObject -> item.optString("text").ifBlank { item.toString() }
                else -> item?.toString().orEmpty()
            }
        }
        is JSONObject -> value.optString("text").ifBlank { value.toString() }
        else -> value?.toString().orEmpty()
    }
}
