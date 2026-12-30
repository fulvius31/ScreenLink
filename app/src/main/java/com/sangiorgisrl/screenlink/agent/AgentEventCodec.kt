package com.sangiorgisrl.screenlink.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * Persisted form of the normalized event stream (one JSON object per line).
 *
 * The log is intentionally a side artifact: live UI state comes from the
 * in-memory timeline. On a cold start the log is replayed through the same
 * reducer, so a session's transcript survives process death without putting
 * every streamed token into Room.
 */
object AgentEventCodec {

    private const val MAX_SUGGESTIONS = 32
    private const val MAX_QUESTIONS = 4
    private const val MAX_QUESTION_OPTIONS = 8
    private const val MAX_FORM_FIELDS = 32
    private const val MAX_FORM_OPTIONS = 32
    private const val MAX_FORM_CONDITIONS = 16
    private const val MAX_FORM_TEXT = 20_000

    fun toJson(event: AgentEvent): String = JSONObject().apply {
        put("id", event.eventId)
        put("at", event.at)
        when (event) {
            is AgentEvent.UserMessage -> {
                put("kind", "user")
                put("text", event.text)
                if (event.history) put("history", true)
                if (event.fullHistory) put("fullHistory", true)
            }
            is AgentEvent.AssistantDelta -> {
                put("kind", "assistant_delta")
                put("text", event.text)
            }
            is AgentEvent.AssistantMessage -> {
                put("kind", "assistant")
                put("text", event.text)
                if (event.streaming) put("streaming", true)
                if (event.history) put("history", true)
                if (event.fullHistory) put("fullHistory", true)
            }
            is AgentEvent.ReasoningDelta -> {
                put("kind", "reasoning_delta")
                put("text", event.text)
            }
            is AgentEvent.ReasoningMessage -> {
                put("kind", "reasoning")
                put("text", event.text)
                if (event.history) put("history", true)
                if (event.fullHistory) put("fullHistory", true)
            }
            is AgentEvent.ToolStarted -> {
                put("kind", "tool_started")
                put("toolId", event.toolId)
                put("name", event.name)
                event.input?.let { put("input", it) }
            }
            is AgentEvent.ToolInputDelta -> {
                put("kind", "tool_input_delta")
                put("toolId", event.toolId)
                put("text", event.text)
            }
            is AgentEvent.ToolOutput -> {
                put("kind", "tool_output")
                put("toolId", event.toolId)
                put("text", event.text)
                if (event.replace) put("replace", true)
            }
            is AgentEvent.ToolFinished -> {
                put("kind", "tool_finished")
                put("toolId", event.toolId)
                put("status", event.status)
                event.exitCode?.let { put("exitCode", it) }
            }
            is AgentEvent.Diff -> {
                put("kind", "diff")
                event.path?.let { put("path", it) }
                put("patch", event.patch)
            }
            is AgentEvent.ApprovalRequest -> {
                put("kind", "approval_request")
                put("approval", approvalToJson(event.approval))
            }
            is AgentEvent.ApprovalResolved -> {
                put("kind", "approval_resolved")
                put("approvalId", event.approvalId)
                event.decision?.let { put("decision", it.id) }
                if (event.byUser) put("byUser", true)
                if (event.cancelled) put("cancelled", true)
            }
            is AgentEvent.ModelChoices -> {
                put("kind", "model_choices")
                put("models", JSONArray().apply {
                    event.models.forEach { choice ->
                        put(JSONObject().apply {
                            put("id", choice.id)
                            choice.label?.let { put("label", it) }
                            choice.description?.let { put("description", it) }
                        })
                    }
                })
                event.current?.let { put("current", it) }
            }
            is AgentEvent.BackgroundJobs -> {
                put("kind", "background_jobs")
                if (!event.replace) put("replace", false)
                put("jobs", JSONArray().apply {
                    event.jobs.forEach { job ->
                        put(JSONObject().apply {
                            put("id", job.id)
                            put("kind", job.kind)
                            put("status", job.status)
                            job.title?.let { put("title", it) }
                            job.detail?.let { put("detail", it) }
                            job.childSessionId?.let { put("child", it) }
                            job.startedAt?.let { put("started", it) }
                            job.completedAt?.let { put("completed", it) }
                            if (!job.cancellable) put("cancellable", false)
                        })
                    }
                })
            }
            is AgentEvent.Aside -> {
                put("kind", "aside")
                put("question", event.question)
                put("text", event.text)
            }
            is AgentEvent.Status -> {
                put("kind", "status")
                put("text", event.text)
                event.kind?.let { put("statusKind", it.name) }
                event.arg1?.let { put("arg1", it) }
                event.arg2?.let { put("arg2", it) }
            }
            is AgentEvent.Error -> {
                put("kind", "error")
                put("message", event.message)
                if (!event.terminal) put("terminal", false)
            }
            is AgentEvent.TurnFinished -> {
                put("kind", "turn_finished")
                put("status", event.status)
                event.usage?.let { put("usage", usageToJson(it)) }
            }
            is AgentEvent.SessionStarted -> {
                put("kind", "session_started")
                put("remoteSessionId", event.remoteSessionId)
                event.model?.let { put("model", it) }
            }
        }
    }.toString()

    fun fromJson(line: String): AgentEvent? {
        val o = runCatching { JSONObject(line) }.getOrNull() ?: return null
        val id = o.optString("id").ifBlank { newId() }
        val at = o.optLong("at", System.currentTimeMillis())
        return when (o.optString("kind")) {
            "user" -> AgentEvent.UserMessage(
                id, at, o.optString("text"),
                o.optBoolean("history", false),
                o.optBoolean("fullHistory", false),
            )
            "assistant_delta" -> AgentEvent.AssistantDelta(id, at, o.optString("text"))
            "assistant" -> AgentEvent.AssistantMessage(
                id,
                at,
                o.optString("text"),
                o.optBoolean("streaming", false),
                o.optBoolean("history", false),
                o.optBoolean("fullHistory", false),
            )
            "reasoning_delta" -> AgentEvent.ReasoningDelta(id, at, o.optString("text"))
            "reasoning" -> AgentEvent.ReasoningMessage(
                id, at, o.optString("text"),
                o.optBoolean("history", false),
                o.optBoolean("fullHistory", false),
            )
            "tool_started" -> AgentEvent.ToolStarted(
                id, at,
                o.optString("toolId"),
                o.optString("name"),
                o.optString("input").takeIf { it.isNotBlank() },
            )
            "tool_input_delta" -> AgentEvent.ToolInputDelta(id, at, o.optString("toolId"), o.optString("text"))
            "tool_output" -> AgentEvent.ToolOutput(
                id, at,
                o.optString("toolId"),
                o.optString("text"),
                o.optBoolean("replace", false),
            )
            "tool_finished" -> AgentEvent.ToolFinished(
                id, at,
                o.optString("toolId"),
                o.optString("status", "finished"),
                if (o.has("exitCode")) o.optInt("exitCode") else null,
            )
            "diff" -> AgentEvent.Diff(
                id, at,
                o.optString("path").takeIf { it.isNotBlank() },
                o.optString("patch"),
            )
            "approval_request" -> AgentEvent.ApprovalRequest(
                id, at,
                approvalFromJson(o.optJSONObject("approval") ?: JSONObject()),
            )
            "approval_resolved" -> AgentEvent.ApprovalResolved(
                id, at,
                o.optString("approvalId"),
                o.optString("decision").takeIf { it.isNotBlank() }
                    ?.let(ApprovalDecision::fromId),
                o.optBoolean("byUser", false),
                o.optBoolean("cancelled", false),
            )
            "model_choices" -> {
                val catalogue = o.optJSONArray("models")
                AgentEvent.ModelChoices(
                    id, at,
                    if (catalogue == null) {
                        emptyList()
                    } else {
                        (0 until catalogue.length()).mapNotNull { i ->
                            val entry = catalogue.optJSONObject(i) ?: return@mapNotNull null
                            val choiceId = entry.optString("id").takeIf { it.isNotBlank() }
                                ?: return@mapNotNull null
                            AgentModelChoice(
                                id = choiceId,
                                label = entry.optString("label").takeIf { it.isNotBlank() },
                                description = entry.optString("description").takeIf { it.isNotBlank() },
                            )
                        }
                    },
                    o.optString("current").takeIf { it.isNotBlank() },
                )
            }
            "status" -> AgentEvent.Status(
                id,
                at,
                o.optString("text"),
                o.optString("statusKind").takeIf { it.isNotBlank() }
                    ?.let { name -> AgentStatusKind.entries.firstOrNull { it.name == name } },
                o.optString("arg1").takeIf { it.isNotBlank() },
                o.optString("arg2").takeIf { it.isNotBlank() },
            )
            "background_jobs" -> {
                val jobs = o.optJSONArray("jobs")
                AgentEvent.BackgroundJobs(
                    id, at,
                    if (jobs == null) {
                        emptyList()
                    } else {
                        (0 until jobs.length()).mapNotNull { i ->
                            val entry = jobs.optJSONObject(i) ?: return@mapNotNull null
                            val jobId = entry.optString("id").takeIf { it.isNotBlank() }
                                ?: return@mapNotNull null
                            AgentBackgroundJob(
                                id = jobId,
                                kind = entry.optString("kind").ifBlank { "unknown" },
                                status = entry.optString("status").ifBlank { "running" },
                                title = entry.optString("title").takeIf { it.isNotBlank() },
                                detail = entry.optString("detail").takeIf { it.isNotBlank() },
                                childSessionId = entry.optString("child").takeIf { it.isNotBlank() },
                                startedAt = entry.optLong("started").takeIf { it > 0L },
                                completedAt = entry.optLong("completed").takeIf { it > 0L },
                                cancellable = entry.optBoolean("cancellable", true),
                            )
                        }
                    },
                    // Absent means the pre-flag default: in-place refresh.
                    replace = o.optBoolean("replace", true),
                )
            }
            "aside" -> AgentEvent.Aside(
                id,
                at,
                o.optString("question"),
                o.optString("text"),
            )
            "error" -> AgentEvent.Error(
                id,
                at,
                o.optString("message"),
                o.optBoolean("terminal", true),
            )
            "turn_finished" -> AgentEvent.TurnFinished(
                id, at,
                o.optString("status", "finished"),
                o.optJSONObject("usage")?.let(::usageFromJson),
            )
            "session_started" -> AgentEvent.SessionStarted(
                id, at,
                o.optString("remoteSessionId"),
                o.optString("model").takeIf { it.isNotBlank() },
            )
            else -> null
        }
    }

    private fun approvalToJson(a: AgentApproval): JSONObject = JSONObject().apply {
        put("id", a.id)
        put("title", a.title)
        a.description?.let { put("description", it) }
        a.toolName?.let { put("toolName", it) }
        a.command?.let { put("command", it) }
        a.input?.let { put("input", it) }
        if (a.suggestions.isNotEmpty()) {
            put("suggestions", JSONArray(a.suggestions.take(MAX_SUGGESTIONS)))
        }
        if (a.kind != AgentApprovalKind.PERMISSION) put("approvalKind", a.kind.name)
        if (!a.allowSession) put("allowSession", false)
        if (a.questions.isNotEmpty()) {
            put("questions", JSONArray().apply {
                a.questions.take(MAX_QUESTIONS).forEach { q ->
                    put(JSONObject().apply {
                        put("id", q.id)
                        put("header", q.header)
                        put("question", q.question)
                        put("isOther", q.isOther)
                        put("isSecret", q.isSecret)
                        if (q.multiSelect) put("multiSelect", true)
                        if (q.options.isNotEmpty()) {
                            put("options", JSONArray().apply {
                                q.options.take(MAX_QUESTION_OPTIONS).forEach { option ->
                                    put(JSONObject().apply {
                                        put("label", option.label)
                                        option.description?.let { put("description", it) }
                                    })
                                }
                            })
                        }
                    })
                }
            })
        }
        a.form?.let { put("form", formToJson(it)) }
    }

    private fun approvalFromJson(o: JSONObject): AgentApproval = AgentApproval(
        id = o.optString("id"),
        title = o.optString("title"),
        description = o.optString("description").takeIf { it.isNotBlank() },
        toolName = o.optString("toolName").takeIf { it.isNotBlank() },
        command = o.optString("command").takeIf { it.isNotBlank() },
        input = o.optString("input").takeIf { it.isNotBlank() },
        suggestions = o.optJSONArray("suggestions")?.let { arr ->
            (0 until minOf(arr.length(), MAX_SUGGESTIONS))
                .mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
        }.orEmpty(),
        kind = o.optString("approvalKind").takeIf { it.isNotBlank() }
            ?.let { name -> AgentApprovalKind.entries.firstOrNull { it.name == name } }
            ?: if (o.has("form")) AgentApprovalKind.FORM else AgentApprovalKind.PERMISSION,
        questions = o.optJSONArray("questions")?.let { arr ->
            (0 until minOf(arr.length(), MAX_QUESTIONS)).mapNotNull { i ->
                val q = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = q.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                AgentQuestion(
                    id = id,
                    header = q.optString("header"),
                    question = q.optString("question"),
                    options = q.optJSONArray("options")?.let { opts ->
                        (0 until minOf(opts.length(), MAX_QUESTION_OPTIONS)).mapNotNull { j ->
                            val option = opts.optJSONObject(j) ?: return@mapNotNull null
                            val label = option.optString("label").takeIf { it.isNotBlank() }
                                ?: return@mapNotNull null
                            AgentQuestionOption(
                                label = label,
                                description = option.optString("description")
                                    .takeIf { it.isNotBlank() },
                            )
                        }
                    }.orEmpty(),
                    isOther = q.optBoolean("isOther", false),
                    isSecret = q.optBoolean("isSecret", false),
                    multiSelect = q.optBoolean("multiSelect", false),
                )
            }
        }.orEmpty(),
        form = o.optJSONObject("form")?.let(::formFromJson),
        allowSession = o.optBoolean("allowSession", true),
    )

    private fun formToJson(form: AgentForm): JSONObject = JSONObject().apply {
        put("id", form.id)
        put("title", form.title)
        form.message?.let { put("message", it) }
        put("fields", JSONArray().apply {
            form.fields.take(MAX_FORM_FIELDS).forEach { field ->
                put(fieldToJson(field))
            }
        })
    }

    private fun fieldToJson(field: AgentFormField): JSONObject = JSONObject().apply {
        put("key", field.key)
        put("type", field.type.name)
        put("title", field.title)
        field.description?.let { put("description", it) }
        if (field.required) put("required", true)
        if (field.hidden) put("hidden", true)
        if (field.options.isNotEmpty()) {
            put("options", JSONArray().apply {
                field.options.take(MAX_FORM_OPTIONS).forEach { option ->
                    put(JSONObject().apply {
                        put("value", option.value)
                        put("label", option.label)
                        option.description?.let { put("description", it) }
                    })
                }
            })
        }
        if (field.custom) put("custom", true)
        field.defaultValue?.let { put("default", formValueToJson(it)) }
        field.minLength?.let { put("minLength", it) }
        field.maxLength?.let { put("maxLength", it) }
        // Android's JSONObject rejects non-finite doubles. OpenCode represents
        // Infinity/NaN as strings on the wire, so persist them the same way.
        field.minimum?.let { put("minimum", jsonNumber(it)) }
        field.maximum?.let { put("maximum", jsonNumber(it)) }
        field.minItems?.let { put("minItems", it) }
        field.maxItems?.let { put("maxItems", it) }
        field.format?.let { put("format", it) }
        field.placeholder?.let { put("placeholder", it) }
        field.pattern?.let { put("pattern", it) }
        field.url?.let { put("url", it) }
        if (field.conditions.isNotEmpty()) {
            put("when", JSONArray().apply {
                field.conditions.take(MAX_FORM_CONDITIONS).forEach { condition ->
                    put(JSONObject().apply {
                        put("key", condition.key)
                        put("op", condition.op.name)
                        put("value", formValueToJson(condition.value))
                    })
                }
            })
        }
    }

    private fun formFromJson(o: JSONObject): AgentForm? {
        val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
        val title = readText(o, "title").orEmpty()
        val message = readText(o, "message")?.takeIf { it.isNotBlank() }
        val fields = o.optJSONArray("fields")?.let { arr ->
            (0 until minOf(arr.length(), MAX_FORM_FIELDS)).mapNotNull { i ->
                arr.optJSONObject(i)?.let(::fieldFromJson)
            }
        }.orEmpty()
        return AgentForm(id = id, title = title, message = message, fields = fields)
    }

    private fun fieldFromJson(o: JSONObject): AgentFormField? {
        val key = o.optString("key").takeIf { it.isNotBlank() } ?: return null
        val type = AgentFormFieldType.entries.firstOrNull {
            it.name.equals(o.optString("type"), ignoreCase = true)
        } ?: return null
        val options = o.optJSONArray("options")?.let { arr ->
            (0 until minOf(arr.length(), MAX_FORM_OPTIONS)).mapNotNull { i ->
                val option = arr.optJSONObject(i) ?: return@mapNotNull null
                val label = readText(option, "label")?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                AgentFormOption(
                    value = readText(option, "value").orEmpty(),
                    label = label,
                    description = readText(option, "description")?.takeIf { it.isNotBlank() },
                )
            }
        }.orEmpty()
        val conditions = o.optJSONArray("when")?.let { arr ->
            (0 until minOf(arr.length(), MAX_FORM_CONDITIONS)).mapNotNull { i ->
                val condition = arr.optJSONObject(i) ?: return@mapNotNull null
                val conditionKey = readText(condition, "key")?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val op = AgentFormConditionOp.entries.firstOrNull {
                    it.name.equals(condition.optString("op"), ignoreCase = true)
                } ?: return@mapNotNull null
                val value = formValueFromJson(condition.opt("value")) ?: return@mapNotNull null
                if (value is AgentFormValue.Selections) return@mapNotNull null
                AgentFormCondition(key = conditionKey, op = op, value = value)
            }
        }.orEmpty()
        val external = type == AgentFormFieldType.EXTERNAL
        return AgentFormField(
            key = key,
            type = type,
            title = readText(o, "title").orEmpty(),
            description = readText(o, "description")?.takeIf { it.isNotBlank() },
            // The OpenCode schema gives ExternalField no required/hidden/when.
            required = !external && o.optBoolean("required", false),
            hidden = !external && o.optBoolean("hidden", false),
            options = if (external) emptyList() else options,
            custom = !external && o.optBoolean("custom", false),
            defaultValue = if (o.has("default")) formValueFromJson(o.opt("default")) else null,
            minLength = optNonNegativeInt(o, "minLength"),
            maxLength = optNonNegativeInt(o, "maxLength"),
            minimum = optNumber(o, "minimum"),
            maximum = optNumber(o, "maximum"),
            minItems = optNonNegativeInt(o, "minItems"),
            maxItems = optNonNegativeInt(o, "maxItems"),
            format = readText(o, "format"),
            placeholder = readText(o, "placeholder"),
            pattern = readText(o, "pattern"),
            url = readText(o, "url"),
            conditions = if (external) emptyList() else conditions,
        )
    }

    private fun formValueToJson(value: AgentFormValue): JSONObject = JSONObject().apply {
        when (value) {
            is AgentFormValue.Text -> {
                put("kind", "text")
                put("value", value.value)
            }
            is AgentFormValue.NumberValue -> {
                put("kind", "number")
                put("value", jsonNumber(value.value))
            }
            is AgentFormValue.BooleanValue -> {
                put("kind", "boolean")
                put("value", value.value)
            }
            is AgentFormValue.Selections -> {
                put("kind", "selections")
                put(
                    "values",
                    JSONArray(
                        value.values.take(MAX_FORM_OPTIONS).map { it.take(MAX_FORM_TEXT) }
                    ),
                )
            }
        }
    }

    private fun formValueFromJson(value: Any?): AgentFormValue? = when (value) {
        is JSONObject -> when (value.optString("kind")) {
            "text" -> if (value.has("value")) {
                AgentFormValue.Text(value.optString("value"))
            } else {
                null
            }
            "number" -> if (value.has("value")) {
                value.optDouble("value").takeIf { it.isFinite() }
                    ?.let(AgentFormValue::NumberValue)
            } else {
                null
            }
            "boolean" -> if (value.has("value")) {
                AgentFormValue.BooleanValue(value.optBoolean("value"))
            } else {
                null
            }
            "selections" -> value.optJSONArray("values")?.let { arr ->
                AgentFormValue.Selections(
                    (0 until minOf(arr.length(), MAX_FORM_OPTIONS)).mapNotNull { i ->
                        (arr.opt(i) as? String)?.take(MAX_FORM_TEXT)?.takeIf { it.isNotEmpty() }
                    }
                )
            }
            else -> null
        }
        // Tolerate a raw wire value in a log written by an older build.
        is String -> AgentFormValue.Text(value.take(MAX_FORM_TEXT))
        is Boolean -> AgentFormValue.BooleanValue(value)
        is Number -> value.toDouble().takeIf { it.isFinite() }
            ?.let(AgentFormValue::NumberValue)
        is JSONArray -> AgentFormValue.Selections(
            (0 until minOf(value.length(), MAX_FORM_OPTIONS)).mapNotNull { i ->
                (value.opt(i) as? String)?.take(MAX_FORM_TEXT)?.takeIf { it.isNotEmpty() }
            }
        )
        else -> null
    }

    private fun jsonNumber(value: Double): Any =
        if (value.isFinite()) value else value.toString()

    private fun readText(o: JSONObject, key: String): String? =
        (o.opt(key) as? String)?.take(MAX_FORM_TEXT)

    private fun optNonNegativeInt(o: JSONObject, key: String): Int? {
        if (!o.has(key)) return null
        val value = o.optLong(key, -1L)
        if (value < 0) return null
        return value.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun optNumber(o: JSONObject, key: String): Double? {
        if (!o.has(key)) return null
        return when (val value = o.opt(key)) {
            is Number -> value.toDouble().takeIf { !it.isNaN() }
            is String -> when (value) {
                "Infinity" -> Double.POSITIVE_INFINITY
                "-Infinity" -> Double.NEGATIVE_INFINITY
                else -> value.toDoubleOrNull()?.takeIf { !it.isNaN() }
            }
            else -> null
        }
    }

    private fun usageToJson(u: AgentUsage): JSONObject = JSONObject().apply {
        u.inputTokens?.let { put("inputTokens", it) }
        u.outputTokens?.let { put("outputTokens", it) }
        u.reasoningTokens?.let { put("reasoningTokens", it) }
        // JSONObject rejects NaN/Infinity; a hostile harness must not be able
        // to make transcript persistence throw.
        u.costUsd?.takeIf { it.isFinite() }?.let { put("costUsd", it) }
        u.contextTokens?.let { put("contextTokens", it) }
        u.contextWindow?.let { put("contextWindow", it) }
    }

    private fun usageFromJson(o: JSONObject): AgentUsage = AgentUsage(
        inputTokens = if (o.has("inputTokens")) o.optLong("inputTokens") else null,
        outputTokens = if (o.has("outputTokens")) o.optLong("outputTokens") else null,
        reasoningTokens = if (o.has("reasoningTokens")) o.optLong("reasoningTokens") else null,
        costUsd = if (o.has("costUsd")) {
            o.optDouble("costUsd").takeIf { it.isFinite() }
        } else {
            null
        },
        contextTokens = if (o.has("contextTokens")) o.optLong("contextTokens") else null,
        contextWindow = if (o.has("contextWindow")) o.optLong("contextWindow") else null,
    )
}

/** Persisted metadata for one agent session (SharedPreferences list entry). */
object AgentSessionCodec {

    fun toJson(session: AgentSession): JSONObject = JSONObject().apply {
        put("id", session.id)
        put("connectionId", session.connectionId)
        put("connectionName", session.connectionName)
        put("harness", session.harness.id)
        put("workspace", session.workspace)
        session.model?.let { put("model", it) }
        put("permissionMode", session.permissionMode.id)
        session.remoteSessionId?.let { put("remoteSessionId", it) }
        put("title", session.title)
        put("status", session.status.id)
        put("createdAt", session.createdAt)
        put("updatedAt", session.updatedAt)
        session.lastError?.let { put("lastError", it) }
        session.version?.let { put("version", it) }
        session.profile?.let { put("profile", it) }
        // DEFAULT means "send nothing", so it stays out of the stored form.
        if (session.thinkingEffort != AgentThinkingEffort.DEFAULT) {
            put("thinkingEffort", session.thinkingEffort.id)
        }
        session.parentSessionId?.let { put("parentSessionId", it) }
        session.parentRemoteSessionId?.let { put("parentRemoteSessionId", it) }
        if (session.readOnly) put("readOnly", true)
        session.externalServerPort?.let { put("externalServerPort", it) }
        session.externalServerOwnerId?.let { put("externalServerOwnerId", it) }
    }

    fun fromJson(o: JSONObject): AgentSession? {
        val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
        val harness = AgentHarness.fromId(o.optString("harness")) ?: return null
        return AgentSession(
            id = id,
            connectionId = o.optLong("connectionId"),
            connectionName = o.optString("connectionName"),
            harness = harness,
            workspace = o.optString("workspace"),
            model = o.optString("model").takeIf { it.isNotBlank() },
            permissionMode = AgentPermissionMode.fromId(o.optString("permissionMode")),
            remoteSessionId = o.optString("remoteSessionId").takeIf { it.isNotBlank() },
            title = o.optString("title", harness.id),
            status = AgentSessionStatus.fromId(o.optString("status")),
            createdAt = o.optLong("createdAt"),
            updatedAt = o.optLong("updatedAt"),
            lastError = o.optString("lastError").takeIf { it.isNotBlank() },
            version = o.optString("version").takeIf { it.isNotBlank() },
            profile = o.optString("profile").takeIf { it.isNotBlank() },
            // Unknown or missing ids fall back to DEFAULT; fromId never throws.
            thinkingEffort = AgentThinkingEffort.fromId(o.optString("thinkingEffort")),
            parentSessionId = o.optString("parentSessionId").takeIf { it.isNotBlank() },
            parentRemoteSessionId = o.optString("parentRemoteSessionId").takeIf { it.isNotBlank() },
            readOnly = o.optBoolean("readOnly", false),
            externalServerPort = o.optInt("externalServerPort", 0).takeIf { it in 1..65535 },
            externalServerOwnerId = o.optString("externalServerOwnerId").takeIf { it.isNotBlank() },
        )
    }
}
