package com.sangiorgisrl.screenlink.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * OpenCode's headless server protocol. Current OpenCode (v2) exposes an HTTP API
 * under /api and an SSE event stream; v1 used /session, /event and
 * /session/:id/permissions/:id. Both are supported because a remote host may
 * still be on the older line.
 */
enum class OpenCodeApiVersion { V1, V2 }

object OpenCodeProtocol {

    /** The result of reading a remote-authored OpenCode v2 form. */
    sealed interface FormParse {
        data class Supported(val form: AgentForm) : FormParse
        data class Unsupported(val id: String?, val detail: String) : FormParse
    }

    private const val MAX_FORM_FIELDS = 32
    private const val MAX_FORM_OPTIONS = 32
    private const val MAX_FORM_CONDITIONS = 16
    private const val MAX_APPROVAL_SUGGESTIONS = 32
    /** Bound on one `/models` catalogue: enough to choose from, short enough to read. */
    const val MAX_MODELS = 200
    /**
     * Reads allowed for one `/models` command while the answer stays empty. The
     * server's own startup window is ~2s, so three reads a beat apart cover it
     * without turning the command into a wait loop.
     */
    private const val MODELS_ATTEMPTS = 3
    private const val MODELS_RETRY_DELAY_MS = 700L
    /** Machine identifiers/values are sent back verbatim, so they must be bounded and control-free. */
    private const val MAX_MACHINE_TEXT = 4_096
    private const val MAX_URL_TEXT = 8_192
    /** Display strings are bounded separately so a hostile form cannot make the UI huge. */
    private const val MAX_FORM_DISPLAY_TEXT = 4_096

    fun createSessionBody(
        version: OpenCodeApiVersion,
        title: String,
        workspace: String,
        permissionMode: AgentPermissionMode,
        model: String?,
    ): String = JSONObject().apply {
        put("title", title)
        if (version == OpenCodeApiVersion.V2) {
            put("location", JSONObject().apply { put("directory", workspace) })
            // The v2 server ships a read-only planning agent. Asking for it by
            // id is the harness's own plan mode, not a client-side guess.
            if (permissionMode == AgentPermissionMode.PLAN) {
                put("agent", "plan")
            }
            if (permissionMode == AgentPermissionMode.ACCEPT_EDITS) {
                put("permissions", JSONArray().put(JSONObject().apply {
                    put("action", "edit")
                    put("resource", "*")
                    put("effect", "allow")
                }))
            }
            modelRef(model)?.let { put("model", it) }
        }
    }.toString()

    /** OpenCode model refs are `{ providerID, id }`; the UI accepts `provider/model`. */
    fun modelRef(model: String?): JSONObject? {
        val value = model?.trim().orEmpty()
        if (value.isEmpty()) return null
        val slash = value.indexOf('/')
        if (slash <= 0 || slash == value.lastIndex) return null
        return JSONObject().apply {
            put("providerID", value.substring(0, slash))
            put("id", value.substring(slash + 1))
        }
    }

    fun promptBody(
        version: OpenCodeApiVersion,
        text: String,
        model: String? = null,
    ): String = JSONObject().apply {
        if (version == OpenCodeApiVersion.V1) {
            put("parts", JSONArray().put(JSONObject().apply {
                put("type", "text")
                put("text", text)
            }))
            // v1 carries the model on the prompt; v2 selects it on the session.
            v1ModelRef(model)?.let { put("model", it) }
        } else {
            put("text", text)
        }
    }.toString()

    /** v1's model shape uses `modelID`, while v2's session API uses `id`. */
    fun v1ModelRef(model: String?): JSONObject? {
        val value = model?.trim().orEmpty()
        val slash = value.indexOf('/')
        if (slash <= 0 || slash == value.lastIndex) return null
        return JSONObject().apply {
            put("providerID", value.substring(0, slash))
            put("modelID", value.substring(slash + 1))
        }
    }

    fun permissionReplyBody(version: OpenCodeApiVersion, decision: ApprovalDecision): String {
        val reply = when (decision) {
            ApprovalDecision.ALLOW_ONCE -> "once"
            ApprovalDecision.ALLOW_SESSION -> "always"
            ApprovalDecision.DENY -> "reject"
        }
        return JSONObject().apply {
            // The v1 compatibility route is `/session/:id/permissions/:id` and
            // expects `response`; the newer global permission route uses `reply`.
            if (version == OpenCodeApiVersion.V1) put("response", reply)
            else put("decision", reply)
        }.toString()
    }

    /** v2 only: reply to a pending form with typed values. */
    fun formReplyBody(answers: Map<String, AgentFormValue>): String = JSONObject().apply {
        put("answer", JSONObject().apply {
            answers.forEach { (key, value) -> put(key, formValueToJson(value)) }
        })
    }.toString()

    fun createSessionPath(version: OpenCodeApiVersion): String =
        if (version == OpenCodeApiVersion.V1) "/session" else "/api/session"

    fun promptPath(version: OpenCodeApiVersion, sessionId: String): String =
        if (version == OpenCodeApiVersion.V1) {
            "/session/${encodePath(sessionId)}/prompt_async"
        } else {
            "/api/session/${encodePath(sessionId)}/prompt"
        }

    fun interruptPath(version: OpenCodeApiVersion, sessionId: String): String =
        if (version == OpenCodeApiVersion.V1) {
            "/session/${encodePath(sessionId)}/abort"
        } else {
            "/api/session/${encodePath(sessionId)}/interrupt"
        }

    fun permissionReplyPath(
        version: OpenCodeApiVersion,
        sessionId: String,
        requestId: String,
    ): String = if (version == OpenCodeApiVersion.V1) {
        "/session/${encodePath(sessionId)}/permissions/${encodePath(requestId)}"
    } else {
        "/api/session/${encodePath(sessionId)}/permission/${encodePath(requestId)}/reply"
    }

    /**
     * Pending permission requests. v2 is session-scoped and wrapped in
     * `{data:[...]}`; v1's deprecated global route returns a bare array that
     * must be filtered by `sessionID` after it is read.
     */
    fun permissionListPath(version: OpenCodeApiVersion, sessionId: String): String =
        if (version == OpenCodeApiVersion.V1) {
            "/permission"
        } else {
            "/api/session/${encodePath(sessionId)}/permission"
        }

    fun formListPath(version: OpenCodeApiVersion, sessionId: String): String? =
        if (version == OpenCodeApiVersion.V2) {
            "/api/session/${encodePath(sessionId)}/form"
        } else {
            null
        }

    fun formReplyPath(
        version: OpenCodeApiVersion,
        sessionId: String,
        formId: String,
    ): String? = if (version == OpenCodeApiVersion.V2) {
        "/api/session/${encodePath(sessionId)}/form/${encodePath(formId)}/reply"
    } else {
        null
    }

    fun formCancelPath(
        version: OpenCodeApiVersion,
        sessionId: String,
        formId: String,
        message: String? = null,
    ): String? {
        if (version != OpenCodeApiVersion.V2) return null
        val base = "/api/session/${encodePath(sessionId)}/form/${encodePath(formId)}"
        return if (message.isNullOrBlank()) base else "$base?message=${encodePath(message)}"
    }

    fun modelSwitchPath(version: OpenCodeApiVersion, sessionId: String): String? =
        if (version == OpenCodeApiVersion.V2) {
            "/api/session/${encodePath(sessionId)}/model"
        } else {
            null
        }

    // ---- slash-command routes ---------------------------------------------

    /**
     * The model catalogue behind `/models`.
     *
     * v2 answers `GET /api/model` with a flat `{data:[{id,providerID,name}]}` list.
     * The `types` filter is sent explicitly: some servers on the compatibility line
     * answer the unfiltered route with an EMPTY page, and an empty page reads to
     * the user exactly like "you have no models".
     *
     * v1 has no model route: its `/config/providers` carries providers with their
     * models inline, so v2 keeps that route as a fallback. Not `/api/config/providers`
     * - that path does not exist, and a v2-only server answers the bare
     * `/config/providers` with the web app's HTML under a 200. That is why the body
     * is checked for JSON, not just the status code.
     */
    fun modelsPath(version: OpenCodeApiVersion): String =
        if (version == OpenCodeApiVersion.V1) "/config/providers" else "/api/model?types=chat"

    fun modelsFallbackPath(version: OpenCodeApiVersion): String? =
        if (version == OpenCodeApiVersion.V2) "/config/providers" else null

    /** `POST /session/:id/summarize` is the manual compaction behind `/compact`. */
    fun summarizePath(version: OpenCodeApiVersion, sessionId: String): String =
        if (version == OpenCodeApiVersion.V1) {
            "/session/${encodePath(sessionId)}/summarize"
        } else {
            "/api/session/${encodePath(sessionId)}/summarize"
        }

    fun summarizeFallbackPath(version: OpenCodeApiVersion, sessionId: String): String? =
        if (version == OpenCodeApiVersion.V2) {
            "/session/${encodePath(sessionId)}/summarize"
        } else {
            null
        }

    /** The summarize body names the model that produces the summary. */
    fun summarizeBody(model: String): String? = v1ModelRef(model)?.let { ref ->
        JSONObject().apply {
            put("providerID", ref.optString("providerID"))
            put("modelID", ref.optString("modelID"))
        }.toString()
    }

    /** `POST/DELETE /session/:id/share` toggles the public share link. */
    fun sharePath(version: OpenCodeApiVersion, sessionId: String): String =
        if (version == OpenCodeApiVersion.V1) {
            "/session/${encodePath(sessionId)}/share"
        } else {
            "/api/session/${encodePath(sessionId)}/share"
        }

    fun shareFallbackPath(version: OpenCodeApiVersion, sessionId: String): String? =
        if (version == OpenCodeApiVersion.V2) {
            "/session/${encodePath(sessionId)}/share"
        } else {
            null
        }

    /** The share URL a share response carries, if any. */
    fun shareUrlFromResponse(body: JSONObject): String? {
        val data = body.optJSONObject("data") ?: body
        return data.optJSONObject("share")?.optString("url")?.takeIf { it.isNotBlank() }
            ?: data.optString("shareUrl").takeIf { it.isNotBlank() }
    }

    /** `GET /session/:id/diff` returns the file changes recorded for a session. */
    fun diffPath(version: OpenCodeApiVersion, sessionId: String): String =
        if (version == OpenCodeApiVersion.V1) {
            "/session/${encodePath(sessionId)}/diff"
        } else {
            "/api/session/${encodePath(sessionId)}/diff"
        }

    fun diffFallbackPath(version: OpenCodeApiVersion, sessionId: String): String? =
        if (version == OpenCodeApiVersion.V2) {
            "/session/${encodePath(sessionId)}/diff"
        } else {
            null
        }

    /** One `/diff` entry: a path plus either a patch or an additions/deletions summary. */
    data class OpenCodeDiff(val path: String?, val patch: String)

    /** Parse a `FileDiff[]` response (v2 wraps it in `{data:[...]}`). */
    fun diffsFromResponse(body: JSONObject): List<OpenCodeDiff> {
        val arr = body.optJSONArray("data") ?: body.optJSONArray("diffs") ?: return emptyList()
        return (0 until minOf(arr.length(), 64)).mapNotNull { i ->
            val entry = arr.optJSONObject(i) ?: return@mapNotNull null
            // OpenCode's FileDiff names the file `file`; older builds used
            // `filePath`/`path`.
            val path = entry.optString("file").takeIf { it.isNotBlank() }
                ?: entry.optString("filePath").takeIf { it.isNotBlank() }
                ?: entry.optString("path").takeIf { it.isNotBlank() }
            val patch = entry.optString("patch").takeIf { it.isNotBlank() }
                ?: entry.optString("diff").takeIf { it.isNotBlank() }
                ?: buildString {
                    val additions = entry.opt("additions")?.toString().orEmpty()
                    val deletions = entry.opt("deletions")?.toString().orEmpty()
                    if (additions.isNotBlank() || deletions.isNotBlank()) {
                        append("+$additions additions, -$deletions deletions")
                    }
                }
            if (path == null && patch.isNullOrEmpty()) return@mapNotNull null
            OpenCodeDiff(path = path, patch = patch.orEmpty())
        }
    }

    /** One `/models` entry: the `provider/model` id plus an optional display name. */
    data class OpenCodeModel(val ref: String, val label: String?)

    /**
     * Parse either catalogue shape:
     *
     * - **v2 flat**: `{data:[{id,modelID,providerID,name}]}` - one entry per model.
     * - **v1 providers**: `{providers:[{id,name,models:{id:{name}}}]}` - the models
     *   map may also arrive as an array of objects with an `id`.
     *
     * The result is de-duplicated, bounded and sorted. Sorting is not cosmetic:
     * `JSONObject` key order is unspecified, so an unsorted list would reshuffle
     * the same catalogue on every `/models` call.
     */
    fun modelsFromResponse(body: JSONObject): List<OpenCodeModel> {
        val entries = body.optJSONArray("providers") ?: body.optJSONArray("data")
            ?: return emptyList()
        val models = mutableListOf<OpenCodeModel>()
        for (i in 0 until minOf(entries.length(), MAX_MODELS)) {
            val entry = entries.optJSONObject(i) ?: continue
            // A flat v2 entry names its own provider.
            val providerId = entry.optString("providerID").takeIf { it.isNotBlank() }
            if (providerId != null) {
                val modelId = entry.optString("id").ifBlank { entry.optString("modelID") }
                    .takeIf { it.isNotBlank() } ?: continue
                models += OpenCodeModel(
                    ref = "$providerId/$modelId",
                    label = entry.optString("name").takeIf { it.isNotBlank() },
                )
                continue
            }
            // A v1 provider entry carries its models.
            val id = entry.optString("id").takeIf { it.isNotBlank() } ?: continue
            val map = entry.optJSONObject("models")
            if (map != null) {
                val keys = map.keys()
                while (keys.hasNext() && models.size < MAX_MODELS) {
                    val key = keys.next()
                    val model = map.optJSONObject(key)
                    models += OpenCodeModel(
                        ref = "$id/$key",
                        label = model?.optString("name")?.takeIf { it.isNotBlank() },
                    )
                }
            } else {
                val arr = entry.optJSONArray("models") ?: continue
                for (j in 0 until minOf(arr.length(), MAX_MODELS - models.size)) {
                    val model = arr.optJSONObject(j) ?: continue
                    val modelId = model.optString("id").takeIf { it.isNotBlank() } ?: continue
                    models += OpenCodeModel(
                        ref = "$id/$modelId",
                        label = model.optString("name").takeIf { it.isNotBlank() },
                    )
                }
            }
            if (models.size >= MAX_MODELS) break
        }
        return models.distinctBy { it.ref }.sortedBy { it.ref }.take(MAX_MODELS)
    }

    /** The provider-map spelling, kept as a named entry point for the v1 route. */
    fun modelsFromProviders(body: JSONObject): List<OpenCodeModel> = modelsFromResponse(body)

    /**
     * Read the catalogue with the server's startup race handled.
     *
     * Measured against `opencode v2.4.2`: the server binds its port before its
     * providers are loaded, so `GET /api/model?types=chat` answers **HTTP 200 with
     * `data: []`** for roughly the first two seconds and the real list after that.
     * Reading it once would tell the user their own machine has no models, so an
     * empty answer is re-read a bounded number of times. [pause] is injected so the
     * wait is testable. A failed re-read never replaces an answer already held: a
     * valid (empty) response must not turn into an error halfway through.
     */
    suspend fun modelsWithRetry(
        attempts: Int = MODELS_ATTEMPTS,
        delayMs: Long = MODELS_RETRY_DELAY_MS,
        pause: suspend (Long) -> Unit,
        fetch: () -> JSONObject,
    ): List<OpenCodeModel> {
        // The first read is allowed to fail: the caller reports that as a failed
        // command rather than as an empty catalogue.
        var models = modelsFromResponse(fetch())
        var attempt = 1
        while (models.isEmpty() && attempt < attempts.coerceAtLeast(1)) {
            pause(delayMs)
            attempt++
            models = runCatching { modelsFromResponse(fetch()) }.getOrNull() ?: continue
        }
        return models
    }

    fun sessionPath(version: OpenCodeApiVersion, sessionId: String): String =
        if (version == OpenCodeApiVersion.V1) {
            "/session/${encodePath(sessionId)}"
        } else {
            "/api/session/${encodePath(sessionId)}"
        }

    /** The model the server actually selected, if the session info reports one. */
    fun sessionModelFromResponse(version: OpenCodeApiVersion, body: JSONObject): String? {
        val info = if (version == OpenCodeApiVersion.V1) body else body.optJSONObject("data")
        val model = info?.optJSONObject("model") ?: return null
        val provider = model.optString("providerID").takeIf { it.isNotBlank() } ?: return null
        val id = model.optString("id").takeIf { it.isNotBlank() } ?: return null
        return "$provider/$id"
    }

    fun modelSwitchBody(model: String): String? = modelRef(model)?.let { ref ->
        JSONObject().apply { put("model", ref) }.toString()
    }

    fun eventPath(version: OpenCodeApiVersion): String =
        if (version == OpenCodeApiVersion.V1) "/event" else "/api/event"

    fun sessionIdFromCreateResponse(version: OpenCodeApiVersion, body: JSONObject): String? =
        if (version == OpenCodeApiVersion.V1) {
            body.optString("id").takeIf { it.isNotBlank() }
        } else {
            body.optJSONObject("data")?.optString("id")?.takeIf { it.isNotBlank() }
        }

    fun parseEvent(version: OpenCodeApiVersion, body: JSONObject): List<AgentEvent> =
        when (version) {
            OpenCodeApiVersion.V1 -> parseV1(body)
            OpenCodeApiVersion.V2 -> parseV2(body)
        }

    /**
     * The session that owns an event. Most v2 events carry it at the top of
     * `data`, but `form.created` nests it under `data.form.sessionID`.
     */
    fun eventSessionId(json: JSONObject): String? {
        val data = json.optJSONObject("data")
        return json.optJSONObject("properties")?.optString("sessionID")
            ?.takeIf { it.isNotBlank() }
            ?: data?.optString("sessionID")?.takeIf { it.isNotBlank() }
            ?: data?.optJSONObject("form")?.optString("sessionID")?.takeIf { it.isNotBlank() }
            ?: json.optString("sessionID").takeIf { it.isNotBlank() }
    }

    // ---- permissions -----------------------------------------------------

    /**
     * Normalize one permission request from either API line. v1's older event
     * carried `permission`/`patterns`/`always`; current v1 and v2 use
     * `action`/`resources`/`save`. Both are accepted so a reconnect to an older
     * server still hydrates its pending requests.
     */
    fun permissionRequestFromJson(request: JSONObject): AgentApproval? {
        val id = (request.opt("id") as? String)?.takeIf { it.isNotBlank() } ?: return null
        val action = (request.opt("action") as? String)?.takeIf { it.isNotBlank() }
            ?: (request.opt("permission") as? String)?.takeIf { it.isNotBlank() }
            ?: "tool"
        val resources = request.optJSONArray("resources")
            ?: request.optJSONArray("patterns")
            ?: JSONArray()
        val saveable = request.optJSONArray("save")
            ?: request.optJSONArray("always")
        val suggestions = saveable?.takeIf { it.length() > 0 } ?: resources
        val metadata = request.optJSONObject("metadata")
        val command = (metadata?.opt("command") as? String)?.takeIf { it.isNotBlank() }
        val message = (request.opt("message") as? String)?.takeIf { it.isNotBlank() }
        return AgentApproval(
            id = id,
            title = "",
            description = message,
            toolName = action,
            command = command,
            suggestions = (0 until minOf(suggestions.length(), MAX_APPROVAL_SUGGESTIONS))
                .mapNotNull { i -> (suggestions.opt(i) as? String)?.takeIf { it.isNotBlank() } },
            // v1 only persists an "always" reply when the request listed
            // saveable patterns; v2 uses the same `save` list.
            allowSession = saveable != null && saveable.length() > 0,
        )
    }

    // ---- v2 forms --------------------------------------------------------

    /**
     * Parse one OpenCode v2 form. A form is either fully renderable or rejected
     * as a whole: a half-rendered form could hide a required field and park the
     * remote turn forever. Unknown field types, unsafe external URLs, duplicate
     * keys, malformed visibility conditions and unbounded arrays all fail
     * closed, and the adapter cancels the form so the turn can continue.
     */
    fun parseForm(form: JSONObject): FormParse {
        val id = (form.opt("id") as? String)?.takeIf { it.isNotBlank() }
            ?: return FormParse.Unsupported(null, "the form has no id")
        val title = (form.opt("title") as? String)?.take(MAX_FORM_DISPLAY_TEXT).orEmpty()
        val metadata = form.optJSONObject("metadata")
        val message = (metadata?.opt("message") as? String)
            ?.take(MAX_FORM_DISPLAY_TEXT)
            ?.takeIf { it.isNotBlank() }
        val fieldsJson = form.optJSONArray("fields")
            ?: return FormParse.Unsupported(id, "the form has no fields")
        if (fieldsJson.length() == 0) {
            return FormParse.Unsupported(id, "the form has no fields")
        }
        if (fieldsJson.length() > MAX_FORM_FIELDS) {
            return FormParse.Unsupported(id, "the form has too many fields")
        }
        val keys = HashSet<String>(fieldsJson.length())
        val fields = ArrayList<AgentFormField>(fieldsJson.length())
        for (i in 0 until fieldsJson.length()) {
            val fieldJson = fieldsJson.optJSONObject(i)
                ?: return FormParse.Unsupported(id, "the form has a malformed field")
            when (val parsed = parseFormField(fieldJson)) {
                is FieldParse.Problem -> return FormParse.Unsupported(id, parsed.detail)
                is FieldParse.Ok -> {
                    if (!keys.add(parsed.field.key)) {
                        return FormParse.Unsupported(id, "the form has duplicate field keys")
                    }
                    fields += parsed.field
                }
            }
        }
        // The server checks this at creation time; doing it again means a
        // corrupted or hostile form cannot hide a required field behind a
        // condition that can never match.
        val earlier = HashMap<String, AgentFormField>()
        for (field in fields) {
            for (condition in field.conditions) {
                val target = earlier[condition.key]
                    ?: return FormParse.Unsupported(
                        id,
                        "a visibility condition references an unknown or later field",
                    )
                if (!conditionMatchesField(target, condition.value)) {
                    return FormParse.Unsupported(
                        id,
                        "a visibility condition has the wrong value type",
                    )
                }
                if (!conditionUsesAllowedOption(target, condition.value)) {
                    return FormParse.Unsupported(
                        id,
                        "a visibility condition uses an option that is not available",
                    )
                }
            }
            earlier[field.key] = field
        }
        return FormParse.Supported(
            AgentForm(id = id, title = title, message = message, fields = fields)
        )
    }

    private sealed interface FieldParse {
        data class Ok(val field: AgentFormField) : FieldParse
        data class Problem(val detail: String) : FieldParse
    }

    private fun parseFormField(o: JSONObject): FieldParse {
        val key = (o.opt("key") as? String)?.takeIf { it.isNotBlank() }
            ?: return FieldParse.Problem("the form has a field without a key")
        if (!isSafeMachineText(key)) {
            return FieldParse.Problem("a field key contains control characters")
        }
        val type = when (o.optString("type")) {
            "string" -> AgentFormFieldType.STRING
            "number" -> AgentFormFieldType.NUMBER
            "integer" -> AgentFormFieldType.INTEGER
            "boolean" -> AgentFormFieldType.BOOLEAN
            "multiselect" -> AgentFormFieldType.MULTISELECT
            "external" -> AgentFormFieldType.EXTERNAL
            else -> return FieldParse.Problem("the form uses an unknown field type")
        }
        if (type == AgentFormFieldType.EXTERNAL) {
            val url = (o.opt("url") as? String)?.takeIf { it.isNotBlank() }
                ?: return FieldParse.Problem("an external field has no URL")
            if (!isSafeMachineText(url, MAX_URL_TEXT) ||
                !AgentFormValidation.isSafeExternalUrl(url)
            ) {
                return FieldParse.Problem(
                    "an external field uses a link that is not safe http(s)"
                )
            }
            return FieldParse.Ok(
                AgentFormField(
                    key = key,
                    type = AgentFormFieldType.EXTERNAL,
                    title = (o.opt("title") as? String)
                        ?.take(MAX_FORM_DISPLAY_TEXT).orEmpty(),
                    description = (o.opt("description") as? String)
                        ?.take(MAX_FORM_DISPLAY_TEXT)?.takeIf { it.isNotBlank() },
                    url = url,
                )
            )
        }

        val optionsJson = o.optJSONArray("options")
        val options = optionsJson?.let { arr ->
            parseFormOptions(arr)
                ?: return FieldParse.Problem("the form has too many or malformed options")
        }.orEmpty()
        val conditions = o.optJSONArray("when")?.let { arr ->
            parseFormConditions(arr)
                ?: return FieldParse.Problem(
                    "the form has too many or malformed visibility conditions"
                )
        }.orEmpty()
        val custom = o.optBoolean("custom", false)
        val required = o.optBoolean("required", false)
        val defaultValue = if (o.has("default")) parseMachineValue(o.opt("default")) else null
        if (o.has("default") && defaultValue == null) {
            return FieldParse.Problem("a field has a malformed or unsafe default value")
        }
        val field = AgentFormField(
            key = key,
            type = type,
            title = (o.opt("title") as? String)?.take(MAX_FORM_DISPLAY_TEXT).orEmpty(),
            description = (o.opt("description") as? String)
                ?.take(MAX_FORM_DISPLAY_TEXT)?.takeIf { it.isNotBlank() },
            required = required,
            hidden = o.optBoolean("hidden", false),
            options = options,
            custom = custom,
            defaultValue = defaultValue,
            minLength = optNonNegativeInt(o, "minLength"),
            maxLength = optNonNegativeInt(o, "maxLength"),
            minimum = optNumber(o, "minimum"),
            maximum = optNumber(o, "maximum"),
            minItems = optNonNegativeInt(o, "minItems"),
            maxItems = optNonNegativeInt(o, "maxItems"),
            format = (o.opt("format") as? String)
                ?.takeIf { it in setOf("email", "uri", "date", "date-time") },
            placeholder = (o.opt("placeholder") as? String)
                ?.take(MAX_FORM_DISPLAY_TEXT)
                ?.takeIf { it.isNotBlank() },
            pattern = (o.opt("pattern") as? String)
                ?.takeIf { it.isNotBlank() && it.length <= MAX_MACHINE_TEXT },
            conditions = conditions,
        )

        // An explicitly empty options array is a closed choice with no valid
        // value (OpenCode checks `field.options` truthiness). An absent options
        // key means free text, which is fine. Reject the empty closed shape
        // rather than showing a control the server will always reject.
        if (type == AgentFormFieldType.STRING && optionsJson != null &&
            options.isEmpty() && !custom
        ) {
            return FieldParse.Problem("a choice field has no options")
        }
        if (type == AgentFormFieldType.MULTISELECT && options.isEmpty() && !custom) {
            return FieldParse.Problem("a multiselect field has no options")
        }
        // A hidden field is never rendered; if its default is invalid the user
        // could not fix it and Submit would be disabled with no explanation.
        if (field.hidden && defaultValue != null) {
            val error = AgentFormValidation.errorFor(field, mapOf(key to defaultValue))
            if (error != null && error != AgentFormError.REQUIRED) {
                return FieldParse.Problem("a hidden field has an invalid default value")
            }
        }
        return FieldParse.Ok(field)
    }

    private fun parseFormOptions(arr: JSONArray): List<AgentFormOption>? {
        if (arr.length() > MAX_FORM_OPTIONS) return null
        val result = ArrayList<AgentFormOption>(arr.length())
        for (i in 0 until arr.length()) {
            val option = arr.optJSONObject(i) ?: return null
            val label = (option.opt("label") as? String)
                ?.take(MAX_FORM_DISPLAY_TEXT)?.takeIf { it.isNotBlank() }
                ?: return null
            val value = option.opt("value") as? String ?: return null
            if (!isSafeMachineText(value)) return null
            result += AgentFormOption(
                value = value,
                label = label,
                description = (option.opt("description") as? String)
                    ?.take(MAX_FORM_DISPLAY_TEXT)?.takeIf { it.isNotBlank() },
            )
        }
        return result
    }

    private fun parseFormConditions(arr: JSONArray): List<AgentFormCondition>? {
        if (arr.length() > MAX_FORM_CONDITIONS) return null
        val result = ArrayList<AgentFormCondition>(arr.length())
        for (i in 0 until arr.length()) {
            val condition = arr.optJSONObject(i) ?: return null
            val key = (condition.opt("key") as? String)?.takeIf { it.isNotBlank() }
                ?: return null
            if (!isSafeMachineText(key)) return null
            val op = when (condition.optString("op")) {
                "eq" -> AgentFormConditionOp.EQ
                "neq" -> AgentFormConditionOp.NEQ
                else -> return null
            }
            val value = parseMachineValue(condition.opt("value")) ?: return null
            if (value is AgentFormValue.Selections) return null
            result += AgentFormCondition(key = key, op = op, value = value)
        }
        return result
    }

    private fun conditionMatchesField(
        field: AgentFormField,
        value: AgentFormValue,
    ): Boolean = when (field.type) {
        AgentFormFieldType.STRING, AgentFormFieldType.MULTISELECT ->
            value is AgentFormValue.Text
        AgentFormFieldType.NUMBER, AgentFormFieldType.INTEGER ->
            value is AgentFormValue.NumberValue
        AgentFormFieldType.BOOLEAN -> value is AgentFormValue.BooleanValue
        AgentFormFieldType.EXTERNAL -> false
    }

    private fun conditionUsesAllowedOption(
        field: AgentFormField,
        value: AgentFormValue,
    ): Boolean {
        if (value !is AgentFormValue.Text) return true
        val closed = when (field.type) {
            AgentFormFieldType.STRING -> field.options.isNotEmpty() && !field.custom
            AgentFormFieldType.MULTISELECT -> !field.custom
            else -> false
        }
        return !closed || field.options.any { it.value == value.value }
    }

    /** Decode a typed form value from a form default, condition or answer. */
    internal fun parseFormValue(value: Any?): AgentFormValue? = when (value) {
        is String -> AgentFormValue.Text(value)
        is Boolean -> AgentFormValue.BooleanValue(value)
        is Number -> value.toDouble().takeIf { it.isFinite() }
            ?.let(AgentFormValue::NumberValue)
        is JSONArray -> AgentFormValue.Selections(
            (0 until minOf(value.length(), MAX_FORM_OPTIONS)).mapNotNull { i ->
                (value.opt(i) as? String)?.takeIf { it.isNotEmpty() }
            }
        )
        else -> null
    }

    /**
     * Remote defaults/conditions are sent back to the server unchanged. Refuse
     * control characters and unbounded values rather than letting the timeline
     * sanitizer silently change a value that must round-trip exactly.
     */
    private fun parseMachineValue(value: Any?): AgentFormValue? {
        val parsed = parseFormValue(value) ?: return null
        return when (parsed) {
            is AgentFormValue.Text ->
                parsed.takeIf { isSafeMachineText(it.value) }
            is AgentFormValue.Selections ->
                parsed.takeIf { values -> values.values.all(::isSafeMachineText) }
            else -> parsed
        }
    }

    private fun isSafeMachineText(value: String, maxLength: Int = MAX_MACHINE_TEXT): Boolean =
        value.length <= maxLength && value.none { c ->
            c.code < 0x20 || c.code == 0x7F || c.code in 0x80..0x9F ||
                c.code in 0x202A..0x202E || c.code in 0x2066..0x2069 ||
                c == '\u200E' || c == '\u200F' || c == '\uFEFF'
        }

    private fun formValueToJson(value: AgentFormValue): Any = when (value) {
        is AgentFormValue.Text -> value.value
        is AgentFormValue.NumberValue -> value.value
        is AgentFormValue.BooleanValue -> value.value
        is AgentFormValue.Selections -> JSONArray(value.values)
    }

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

    // ---- v1 --------------------------------------------------------------

    private fun parseV1(o: JSONObject): List<AgentEvent> {
        val props = o.optJSONObject("properties") ?: JSONObject()
        return when (o.optString("type")) {
            "server.connected" -> listOf(
                AgentEvent.Status(
                    text = "OpenCode server connected",
                    kind = AgentStatusKind.OPENCODE_CONNECTED,
                )
            )
            "server.heartbeat" -> emptyList()
            "session.status" -> {
                val status = props.optJSONObject("status") ?: JSONObject()
                when (status.optString("type")) {
                    "idle" -> listOf(AgentEvent.TurnFinished(status = "idle"))
                    "busy" -> listOf(
                        AgentEvent.Status(
                            text = "OpenCode is running",
                            kind = AgentStatusKind.OPENCODE_RUNNING,
                        )
                    )
                    "retry" -> listOf(
                        AgentEvent.Status(
                            text = "OpenCode retry ${status.optInt("attempt")}: " +
                                status.optString("message"),
                            kind = AgentStatusKind.OPENCODE_RETRY,
                            arg1 = status.optInt("attempt").toString(),
                            arg2 = status.optString("message"),
                        )
                    )
                    else -> emptyList()
                }
            }
            "session.idle" -> listOf(AgentEvent.TurnFinished(status = "idle"))
            "session.error" -> listOf(
                AgentEvent.Error(message = errorText(props.opt("error")))
            )
            "session.diff" -> {
                val diffs = props.optJSONArray("diff") ?: JSONArray()
                (0 until diffs.length()).mapNotNull { i ->
                    val d = diffs.optJSONObject(i) ?: return@mapNotNull null
                    val patch = d.optString("patch").ifBlank {
                        d.optString("diff").ifBlank { d.toString() }
                    }
                    AgentEvent.Diff(
                        path = d.optString("file").ifBlank {
                            d.optString("path").ifBlank { d.optString("filename") }
                        }.takeIf { it.isNotBlank() },
                        patch = patch,
                    )
                }
            }
            "message.part.delta" -> {
                val field = props.optString("field")
                val delta = props.optString("delta")
                when (field) {
                    "text" -> listOf(AgentEvent.AssistantDelta(text = delta))
                    "reasoning", "thinking" -> listOf(AgentEvent.ReasoningDelta(text = delta))
                    else -> emptyList()
                }
            }
            "message.part.updated" -> parseV1Part(props.optJSONObject("part"))
            "message.updated" -> {
                val info = props.optJSONObject("info") ?: JSONObject()
                val error = info.optJSONObject("error")
                if (error != null) listOf(AgentEvent.Error(message = errorText(error)))
                else emptyList()
            }
            "permission.asked" -> {
                val request = props.optJSONObject("request") ?: props
                val approval = permissionRequestFromJson(request) ?: return emptyList()
                listOf(AgentEvent.ApprovalRequest(approval = approval))
            }
            "permission.replied" -> {
                val id = props.optString("requestID").takeIf { it.isNotBlank() } ?: return emptyList()
                listOf(
                    AgentEvent.ApprovalResolved(
                        approvalId = id,
                        decision = when (props.optString("reply")) {
                            "once" -> ApprovalDecision.ALLOW_ONCE
                            "always" -> ApprovalDecision.ALLOW_SESSION
                            else -> ApprovalDecision.DENY
                        },
                    )
                )
            }
            "session.updated", "session.created" -> emptyList()
            else -> emptyList()
        }
    }

    private fun parseV1Part(part: JSONObject?): List<AgentEvent> {
        if (part == null) return emptyList()
        return when (part.optString("type")) {
            "text" -> {
                val text = part.optString("text")
                if (text.isBlank()) emptyList() else listOf(AgentEvent.AssistantMessage(text = text))
            }
            "reasoning" -> {
                val text = part.optString("text")
                if (text.isBlank()) emptyList() else listOf(AgentEvent.ReasoningMessage(text = text))
            }
            "tool" -> {
                val id = part.optString("callID").takeIf { it.isNotBlank() }
                    ?: part.optString("id").takeIf { it.isNotBlank() }
                    ?: return emptyList()
                val state = part.optJSONObject("state") ?: JSONObject()
                val input = state.opt("input")?.toString()?.takeIf { it != "null" }
                val status = state.optString("status")
                buildList {
                    add(
                        AgentEvent.ToolStarted(
                            toolId = id,
                            name = part.optString("tool").ifBlank { "Tool" },
                            input = input,
                        )
                    )
                    when (status) {
                        "completed" -> {
                            val output = state.optString("output")
                            if (output.isNotBlank()) {
                                add(AgentEvent.ToolOutput(toolId = id, text = output, replace = true))
                            }
                            add(AgentEvent.ToolFinished(toolId = id, status = "completed"))
                        }
                        "error" -> {
                            val error = state.optString("error")
                            if (error.isNotBlank()) {
                                add(AgentEvent.ToolOutput(toolId = id, text = error, replace = true))
                            }
                            add(AgentEvent.ToolFinished(toolId = id, status = "failed"))
                        }
                        else -> Unit
                    }
                }
            }
            else -> emptyList()
        }
    }

    // ---- v2 --------------------------------------------------------------

    private fun parseV2(o: JSONObject): List<AgentEvent> {
        // The SSE data may be the event itself or an envelope with a data field.
        val data = o.optJSONObject("data") ?: o
        val type = o.optString("type").ifBlank { data.optString("type") }
        return when (type) {
            "server.connected" -> listOf(
                AgentEvent.Status(
                    text = "OpenCode server connected",
                    kind = AgentStatusKind.OPENCODE_CONNECTED,
                )
            )
            "server.heartbeat" -> emptyList()
            "session.text.delta" -> {
                val delta = data.optString("delta")
                if (delta.isEmpty()) emptyList() else listOf(AgentEvent.AssistantDelta(text = delta))
            }
            "session.text.ended" -> {
                val text = data.optString("text")
                if (text.isBlank()) emptyList() else listOf(AgentEvent.AssistantMessage(text = text))
            }
            "session.reasoning.delta" -> {
                val delta = data.optString("delta")
                if (delta.isEmpty()) emptyList() else listOf(AgentEvent.ReasoningDelta(text = delta))
            }
            "session.reasoning.ended" -> {
                val text = data.optString("text")
                if (text.isBlank()) emptyList() else listOf(AgentEvent.ReasoningMessage(text = text))
            }
            "session.tool.input.started" -> listOf(
                AgentEvent.ToolStarted(
                    toolId = data.optString("id").ifBlank { "tool" },
                    name = data.optString("name").ifBlank { "Tool" },
                )
            )
            "session.tool.input.delta" -> listOf(
                AgentEvent.ToolInputDelta(
                    toolId = data.optString("id").ifBlank { "tool" },
                    text = data.optString("delta"),
                )
            )
            // Input.Ended is the replayable full-value boundary. Treat it as a
            // replacement (ToolStarted upserts the same id) so a host that sent
            // both deltas and the final value does not duplicate the JSON.
            "session.tool.input.ended" -> listOf(
                AgentEvent.ToolStarted(
                    toolId = data.optString("id").ifBlank { "tool" },
                    name = "",
                    input = data.optString("text").takeIf { it.isNotBlank() },
                )
            )
            "session.tool.called" -> listOf(
                AgentEvent.ToolStarted(
                    toolId = data.optString("id").ifBlank { "tool" },
                    name = data.optString("tool").ifBlank { data.optString("name") },
                    input = data.opt("input")?.toString()?.takeIf { it != "null" },
                )
            )
            "session.tool.progress" -> emptyList()
            "session.tool.success" -> {
                val id = data.optString("id").ifBlank { "tool" }
                buildList {
                    val text = contentText(data.opt("content"))
                    if (text.isNotBlank()) {
                        add(AgentEvent.ToolOutput(toolId = id, text = text, replace = true))
                    }
                    add(AgentEvent.ToolFinished(toolId = id, status = "completed"))
                }
            }
            "session.tool.failed" -> {
                val id = data.optString("id").ifBlank { "tool" }
                buildList {
                    val text = errorText(data.opt("error"))
                    if (text.isNotBlank()) {
                        add(AgentEvent.ToolOutput(toolId = id, text = text, replace = true))
                    }
                    add(AgentEvent.ToolFinished(toolId = id, status = "failed"))
                }
            }
            "session.execution.started" -> listOf(
                AgentEvent.Status(
                    text = "OpenCode is running",
                    kind = AgentStatusKind.OPENCODE_RUNNING,
                )
            )
            "session.execution.succeeded" -> listOf(AgentEvent.TurnFinished(status = "succeeded"))
            "session.execution.interrupted" -> listOf(AgentEvent.TurnFinished(status = "interrupted"))
            "session.execution.failed" -> listOf(
                AgentEvent.Error(message = errorText(data.opt("error"))),
                AgentEvent.TurnFinished(status = "failed"),
            )
            "session.step.failed" -> listOf(
                AgentEvent.Error(
                    message = errorText(data.opt("error")),
                    // A failed step can be retried or followed by another step.
                    terminal = false,
                )
            )
            "session.retry.scheduled" -> listOf(
                AgentEvent.Status(
                    text = "OpenCode retry ${data.optInt("attempt")}: ${errorText(data.opt("error"))}",
                    kind = AgentStatusKind.OPENCODE_RETRY,
                    arg1 = data.optInt("attempt").toString(),
                    arg2 = errorText(data.opt("error")),
                )
            )
            "session.compaction.started" -> listOf(
                AgentEvent.Status(
                    text = "OpenCode is compacting the conversation",
                    kind = AgentStatusKind.OPENCODE_COMPACTING,
                )
            )
            "session.compaction.ended" -> listOf(
                AgentEvent.Status(
                    text = "OpenCode compacted the conversation",
                    kind = AgentStatusKind.OPENCODE_COMPACTED,
                )
            )
            "session.compaction.failed" -> listOf(
                AgentEvent.Error(
                    message = errorText(data.opt("error")),
                    terminal = false,
                )
            )
            "session.status" -> {
                val status = data.optJSONObject("status") ?: data
                when (status.optString("type")) {
                    "idle" -> listOf(AgentEvent.TurnFinished(status = "idle"))
                    "busy" -> listOf(
                        AgentEvent.Status(
                            text = "OpenCode is running",
                            kind = AgentStatusKind.OPENCODE_RUNNING,
                        )
                    )
                    "retry" -> listOf(
                        AgentEvent.Status(
                            text = "OpenCode retry ${status.optInt("attempt")}: ${status.optString("message")}",
                            kind = AgentStatusKind.OPENCODE_RETRY,
                            arg1 = status.optInt("attempt").toString(),
                            arg2 = status.optString("message"),
                        )
                    )
                    else -> emptyList()
                }
            }
            "session.idle" -> listOf(AgentEvent.TurnFinished(status = "idle"))
            "session.error" -> listOf(AgentEvent.Error(message = errorText(data.opt("error"))))
            "permission.asked" -> {
                val approval = permissionRequestFromJson(data) ?: return emptyList()
                listOf(AgentEvent.ApprovalRequest(approval = approval))
            }
            "permission.replied" -> {
                val id = data.optString("requestID").ifBlank { data.optString("id") }
                if (id.isBlank()) emptyList() else listOf(
                    AgentEvent.ApprovalResolved(
                        approvalId = id,
                        decision = when (data.optString("reply").ifBlank { data.optString("decision") }) {
                            "once" -> ApprovalDecision.ALLOW_ONCE
                            "always" -> ApprovalDecision.ALLOW_SESSION
                            else -> ApprovalDecision.DENY
                        },
                    )
                )
            }
            "form.created" -> {
                val formJson = data.optJSONObject("form") ?: return listOf(
                    AgentEvent.Error(
                        message = "OpenCode sent a form event without a form",
                        terminal = false,
                    )
                )
                when (val parsed = parseForm(formJson)) {
                    is FormParse.Supported -> listOf(
                        AgentEvent.ApprovalRequest(
                            approval = AgentApproval(
                                id = parsed.form.id,
                                title = parsed.form.title,
                                description = parsed.form.message,
                                kind = AgentApprovalKind.FORM,
                                form = parsed.form,
                                allowSession = false,
                            )
                        )
                    )
                    is FormParse.Unsupported -> listOf(
                        AgentEvent.Status(
                            text = "OpenCode form is not supported and was cancelled",
                            kind = AgentStatusKind.OPENCODE_FORM_UNSUPPORTED,
                            arg1 = parsed.id ?: "unknown",
                            arg2 = parsed.detail,
                        )
                    )
                }
            }
            "form.replied", "form.cancelled" -> {
                val id = (data.opt("id") as? String)?.takeIf { it.isNotBlank() }
                    ?: return emptyList()
                // The server settled the form; no app-side decision to record.
                listOf(AgentEvent.ApprovalResolved(approvalId = id))
            }
            else -> emptyList()
        }
    }

    private fun contentText(value: Any?): String = when (value) {
        is String -> value
        is JSONArray -> (0 until value.length()).joinToString("\n") { i ->
            val item = value.opt(i)
            when (item) {
                is JSONObject -> item.optString("text").ifBlank {
                    item.optString("content").ifBlank { item.toString() }
                }
                else -> item?.toString().orEmpty()
            }
        }
        is JSONObject -> value.optString("text").ifBlank { value.toString() }
        else -> value?.toString().orEmpty()
    }

    private fun errorText(value: Any?): String = when (value) {
        null -> ""
        is String -> value
        is JSONObject -> value.optString("message").ifBlank { value.toString() }
        else -> value.toString()
    }

    internal fun encodePath(value: String): String =
        java.net.URLEncoder.encode(value, Charsets.UTF_8.name())
            .replace("+", "%20")
}
