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

/**
 * What one capability probe saw. [status] is null when the path never answered
 * (nothing listening, reset, timeout); [json] is whether the body was JSON.
 *
 * The JSON half is not decoration. Measured on `opencode v2.4.2`, **every** v1 path
 * answers `200 text/html` - the server's own web app: `/session`, `/session/:id`,
 * `/config/providers` and `/event` all serve markup. So a 2xx status proves only
 * that a socket answered, and a status-only probe reads a v2 server as a v1 one.
 */
data class OpenCodeProbeAnswer(val status: Int?, val json: Boolean)

/** The reading the version probes add up to. */
sealed interface OpenCodeVersionReading {
    /** One line's own route answered with JSON. */
    data class Detected(val version: OpenCodeApiVersion) : OpenCodeVersionReading

    /**
     * The v2 routes refused the credential. Decided **before** any v1 reading:
     * measured on v2.4.2, `GET /session` answers `200` with the web app whether or
     * not the password matches, while `/api/info` answers `401`. Reading that as a
     * v1 server puts every later call on v1 routes, which answer `405`, and blames
     * the server's version for a password that changed.
     */
    data class RefusedPassword(val status: Int) : OpenCodeVersionReading

    /** Deliberate 4xx answers on both lines: the server is up and has neither API. */
    data object NoUsableApi : OpenCodeVersionReading

    /** Nothing decisive yet - usually the server is still starting. */
    data object KeepPolling : OpenCodeVersionReading
}

object OpenCodeProtocol {

    /**
     * Decide the API line from the two probes: `/api/info` (v2 only) and `/session`
     * (the v1 session list). Ordered deliberately - see [OpenCodeVersionReading.RefusedPassword].
     *
     * A 2xx on a v1 path counts only with a JSON body, because a v2 server serves its
     * web app for every path it does not know.
     */
    fun readApiVersion(
        info: OpenCodeProbeAnswer,
        session: OpenCodeProbeAnswer,
    ): OpenCodeVersionReading = when {
        info.status?.let { it in 200..299 } == true && info.json ->
            OpenCodeVersionReading.Detected(OpenCodeApiVersion.V2)
        info.status?.let { it in 401..403 } == true ->
            OpenCodeVersionReading.RefusedPassword(info.status!!)
        session.status?.let { it in 200..299 } == true && session.json ->
            OpenCodeVersionReading.Detected(OpenCodeApiVersion.V1)
        info.status != null && session.status != null &&
            info.status in 400..499 && session.status in 400..499 ->
            // Two deliberate 4xx answers mean the HTTP layer is up and simply has
            // neither API. Waiting out the rest of the window would only delay the
            // same conclusion, and the user would read it as the app hanging.
            OpenCodeVersionReading.NoUsableApi
        else -> OpenCodeVersionReading.KeepPolling
    }

    /** The result of reading a remote-authored OpenCode v2 form. */
    sealed interface FormParse {
        data class Supported(val form: AgentForm) : FormParse
        data class Unsupported(val id: String?, val detail: String) : FormParse
    }

    /**
     * Messages read on reconnect. Only the newest assistant text is used, but a
     * page of twenty leaves room for a turn whose last rows are reasoning/tool
     * messages, so the text block before them is still found.
     */
    private const val MESSAGE_HISTORY_LIMIT = 20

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

    /**
     * OpenCode model refs are `{ providerID, id }`, optionally carrying a
     * `variant` - measured on `opencode v2.4.2`, the session's model ref is
     * `{id, providerID, variant?}` and the CLI spells `provider/model[#variant]`.
     * The UI accepts `provider/model`.
     */
    fun modelRef(model: String?, variant: String? = null): JSONObject? {
        val value = model?.trim().orEmpty()
        if (value.isEmpty()) return null
        val slash = value.indexOf('/')
        if (slash <= 0 || slash == value.lastIndex) return null
        return JSONObject().apply {
            put("providerID", value.substring(0, slash))
            put("id", value.substring(slash + 1))
            variant?.trim()?.takeIf { it.isNotEmpty() }?.let { put("variant", it) }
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

    /** The version-native session base: `/session/<id>` on v1, `/api/session/<id>` on v2. */
    private fun sessionBase(version: OpenCodeApiVersion, sessionId: String): String =
        if (version == OpenCodeApiVersion.V1) "/session/${encodePath(sessionId)}"
        else "/api/session/${encodePath(sessionId)}"

    /** The v1 spelling of a session base, used as the compatibility fallback. */
    private fun fallbackSessionBase(sessionId: String): String = "/session/${encodePath(sessionId)}"

    /** The session collection: `/session` on v1, `/api/session` on v2. */
    private fun sessionCollectionBase(version: OpenCodeApiVersion): String =
        if (version == OpenCodeApiVersion.V1) "/session" else "/api/session"

    fun createSessionPath(version: OpenCodeApiVersion): String = sessionCollectionBase(version)

    fun promptPath(version: OpenCodeApiVersion, sessionId: String): String =
        if (version == OpenCodeApiVersion.V1) {
            "${sessionBase(version, sessionId)}/prompt_async"
        } else {
            "${sessionBase(version, sessionId)}/prompt"
        }

    /**
     * The session's projected messages: `GET /api/session/:id/message` on v2,
     * `GET /session/:id/message` on v1.
     *
     * The SSE stream is live-only and does not replay what was produced while the
     * app was disconnected. This route is the only way to recover the tail of a
     * turn after a reconnect, so it is read on every attach - see
     * [OpenCodeHistory] for the shape and the merge rule.
     *
     * v2 pages newest-first (`order=desc`); v1 takes a plain `limit`. Both are
     * read through the array helper, which accepts v2's `{data:[…]}` and v1's
     * bare array.
     */
    fun messagesPath(version: OpenCodeApiVersion, sessionId: String): String =
        "${sessionBase(version, sessionId)}/message"

    fun messagesQuery(
        version: OpenCodeApiVersion,
        limit: Int = MESSAGE_HISTORY_LIMIT,
    ): String = if (version == OpenCodeApiVersion.V1) {
        "?limit=$limit"
    } else {
        "?limit=$limit&order=desc"
    }

    fun interruptPath(version: OpenCodeApiVersion, sessionId: String): String =
        if (version == OpenCodeApiVersion.V1) {
            "${sessionBase(version, sessionId)}/abort"
        } else {
            "${sessionBase(version, sessionId)}/interrupt"
        }

    fun permissionReplyPath(
        version: OpenCodeApiVersion,
        sessionId: String,
        requestId: String,
    ): String = if (version == OpenCodeApiVersion.V1) {
        "${sessionBase(version, sessionId)}/permissions/${encodePath(requestId)}"
    } else {
        "${sessionBase(version, sessionId)}/permission/${encodePath(requestId)}/reply"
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
            "${sessionBase(version, sessionId)}/permission"
        }

    fun formListPath(version: OpenCodeApiVersion, sessionId: String): String? =
        if (version == OpenCodeApiVersion.V2) {
            "${sessionBase(version, sessionId)}/form"
        } else {
            null
        }

    fun formReplyPath(
        version: OpenCodeApiVersion,
        sessionId: String,
        formId: String,
    ): String? = if (version == OpenCodeApiVersion.V2) {
        "${sessionBase(version, sessionId)}/form/${encodePath(formId)}/reply"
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
        val base = "${sessionBase(version, sessionId)}/form/${encodePath(formId)}"
        return if (message.isNullOrBlank()) base else "$base?message=${encodePath(message)}"
    }

    fun modelSwitchPath(version: OpenCodeApiVersion, sessionId: String): String? =
        if (version == OpenCodeApiVersion.V2) {
            "${sessionBase(version, sessionId)}/model"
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

    /**
     * The manual compaction behind `/compact`.
     *
     * Measured against `opencode v2.4.2` and its own route table: v2 spells this
     * `POST /api/session/:sessionID/compact` ("Queue a summary of the session's
     * history") and **has no `/summarize` route at all**; v1 spells it
     * `POST /session/:id/summarize` and asks which model writes the summary, which
     * v2 does not. Calling the v1 name on a v2 server is what answers
     * `HTTP 405 ... the server does not accept POST on that route`.
     */
    fun compactPath(version: OpenCodeApiVersion, sessionId: String): String =
        if (version == OpenCodeApiVersion.V1) {
            "${sessionBase(version, sessionId)}/summarize"
        } else {
            "${sessionBase(version, sessionId)}/compact"
        }

    /** Older servers may only have the v1 spelling; v1 has no second route to try. */
    fun compactFallbackPath(version: OpenCodeApiVersion, sessionId: String): String? =
        if (version == OpenCodeApiVersion.V2) {
            "${fallbackSessionBase(sessionId)}/summarize"
        } else {
            null
        }

    /** Only v1 asks who writes the summary, so only v1 needs a model to compact. */
    fun compactNeedsModel(version: OpenCodeApiVersion): Boolean = version == OpenCodeApiVersion.V1

    /**
     * The compaction body. Measured on `opencode v2.4.2`: the route takes an **object**
     * (`{id?, delivery?}`, both optional) and answers
     * `400 {"_tag":"InvalidRequestError","message":"Expected object"}` when the request
     * carries no body at all - so a body-less POST, which is what the SDK sends for
     * routes like `interrupt`, fails here. An empty object is the valid "no preference"
     * call and answers `200` with the queued compaction.
     */
    fun compactBody(version: OpenCodeApiVersion, model: String? = null): String? =
        if (version == OpenCodeApiVersion.V1) {
            model?.let { summarizeBody(it) }
        } else {
            JSONObject().toString()
        }

    /** The summarize body names the model that produces the summary. */
    fun summarizeBody(model: String): String? = v1ModelRef(model)?.let { ref ->
        JSONObject().apply {
            put("providerID", ref.optString("providerID"))
            put("modelID", ref.optString("modelID"))
        }.toString()
    }

    /**
     * The route behind `/btw`: one side answer that must not enter the
     * conversation. Measured on `opencode v2.4.2`, the TUI implements `/btw`
     * itself on top of `POST /api/session/:sessionID/generate` - "Generate
     * transient text from the current session context without modifying the
     * session", payload `{prompt}`, answer at `data.text`. v1 has no generate
     * route, so a v1 server simply cannot answer this.
     */
    fun asidePath(version: OpenCodeApiVersion, sessionId: String): String? =
        if (version == OpenCodeApiVersion.V2) {
            "${sessionBase(version, sessionId)}/generate"
        } else {
            null
        }

    /**
     * The instruction OpenCode's own client puts in front of a side question.
     * Quoted verbatim from `opencode v2.4.2`: the harness answers from context
     * only and takes no action, which is the whole difference between a side
     * question and a turn.
     */
    fun asidePrompt(question: String): String =
        (
            "The user is asking a quick side question about the conversation so far. " +
                "Answer directly and concisely in markdown from what you already know. " +
                "Do not call any tools and do not take any actions."
        ) + "\n\n" + question.trim()

    fun asideBody(question: String): String =
        JSONObject().apply { put("prompt", asidePrompt(question)) }.toString()

    /** The answer text, accepting the wrapped and the bare response shape. */
    fun asideText(response: JSONObject): String? =
        response.optJSONObject("data")?.optString("text").orEmpty()
            .ifBlank { response.optString("text") }
            .takeIf { it.isNotBlank() }

    /** `POST/DELETE /session/:id/share` toggles the public share link. */
    fun sharePath(version: OpenCodeApiVersion, sessionId: String): String =
        "${sessionBase(version, sessionId)}/share"

    fun shareFallbackPath(version: OpenCodeApiVersion, sessionId: String): String? =
        if (version == OpenCodeApiVersion.V2) {
            "${fallbackSessionBase(sessionId)}/share"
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
        "${sessionBase(version, sessionId)}/diff"

    fun diffFallbackPath(version: OpenCodeApiVersion, sessionId: String): String? =
        if (version == OpenCodeApiVersion.V2) {
            "${fallbackSessionBase(sessionId)}/diff"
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

    /**
     * One `/models` entry: the `provider/model` id, an optional display name,
     * the effort variants the entry offers (empty when it offers none), and
     * the model's context window in tokens when the catalogue reports one
     * (`limit.context`, measured on v2.4.2; null when it does not).
     */
    data class OpenCodeModel(
        val ref: String,
        val label: String?,
        val variants: List<String> = emptyList(),
        val contextWindow: Long? = null,
    )

    /**
     * Parse either catalogue shape:
     *
     * - **v2 flat**: `{data:[{id,modelID,providerID,name,variants?}]}` - one
     *   entry per model; `variants` (measured on v2.4.2) lists the effort
     *   levels the model offers as `{id, settings}` objects.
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
                    variants = variantIdsFrom(entry.optJSONArray("variants")),
                    contextWindow = contextWindowOf(entry),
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
                        contextWindow = model?.let { contextWindowOf(it) },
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
                        contextWindow = contextWindowOf(model),
                    )
                }
            }
            if (models.size >= MAX_MODELS) break
        }
        return models.distinctBy { it.ref }.sortedBy { it.ref }.take(MAX_MODELS)
    }

    /**
     * The context window one catalogue entry reports, or null. Measured on
     * `opencode v2.4.2`: `limit: {context, output}`. The v1 provider shape is
     * not known to carry one; the same lookup is tried there defensively and
     * a missing or non-positive value stays null - the percentage is only ever
     * shown against a window the server itself reported.
     */
    private fun contextWindowOf(entry: JSONObject): Long? =
        entry.optJSONObject("limit")?.optLong("context")?.takeIf { it > 0 }
            ?: entry.optLong("contextWindow").takeIf { it > 0 }

    /**
     * The variant ids one catalogue entry offers. Measured on `opencode v2.4.2`:
     * `variants: [{id, settings: {reasoningEffort}}]` - the id is what the
     * session's model ref carries and what the CLI spells after `#`. The v1
     * provider shape has no variants at all, so it parses to an empty list.
     * A malformed entry is dropped rather than guessed at.
     */
    private fun variantIdsFrom(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until minOf(arr.length(), MAX_MODELS)).mapNotNull { i ->
            arr.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }
        }
    }

    /**
     * The variant id one model offers for an effort level, or null when the
     * catalogue does not carry it. Measured on `opencode v2.4.2`: the server
     * validates nothing - a variant no model defines answers `204`, and so does
     * a variant on a model without variants - so the catalogue is the only
     * check that may stand between a chosen level and the session.
     */
    fun effortVariant(model: OpenCodeModel, effort: AgentThinkingEffort): String? =
        effort.id.takeIf { it in model.variants }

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
        sessionBase(version, sessionId)

    /** The model the server actually selected, if the session info reports one. */
    fun sessionModelFromResponse(version: OpenCodeApiVersion, body: JSONObject): String? {
        val info = if (version == OpenCodeApiVersion.V1) body else body.optJSONObject("data")
        val model = info?.optJSONObject("model") ?: return null
        val provider = model.optString("providerID").takeIf { it.isNotBlank() } ?: return null
        val id = model.optString("id").takeIf { it.isNotBlank() } ?: return null
        return "$provider/$id"
    }

    /**
     * The `/api/session/:id/model` switch body. Measured on `opencode v2.4.2`
     * the route takes `{model: {id, providerID, variant?}}` and persists the
     * whole ref on the session, so a switch with a variant also changes the
     * reasoning depth; a switch without one drops whatever variant was there.
     */
    fun modelSwitchBody(model: String, variant: String? = null): String? =
        modelRef(model, variant)?.let { ref ->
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

    /**
     * The route that moves this session's blocking tools into background
     * observation. Measured on `opencode v2.4.2`:
     * `POST /api/session/:sessionID/background` - "Move active foreground
     * backgroundable tools for this session into background observation. Idle
     * requests are a no-op" - `204`, no body required (like `interrupt`, unlike
     * `compact`). v1 has no such route.
     */
    fun backgroundPath(version: OpenCodeApiVersion, sessionId: String): String? =
        if (version == OpenCodeApiVersion.V2) {
            "${sessionBase(version, sessionId)}/background"
        } else {
            null
        }

    /**
     * The background jobs of one session: `GET /api/experimental/job` filtered by
     * owning session, measured on v2.4.2 to answer `{data:[…]}` with `200`.
     * `descendants=true` includes the child sessions a subagent runs in, which is
     * where background work actually lives.
     *
     * The route is labelled experimental by the server ("may change without
     * compatibility guarantees"), so every caller must treat a miss as "this server
     * has no job view" rather than as a broken session.
     */
    fun jobsPath(version: OpenCodeApiVersion, sessionId: String): String? =
        if (version == OpenCodeApiVersion.V2) {
            "/api/experimental/job?sessionID=${encodePath(sessionId)}&descendants=true"
        } else {
            null
        }

    /** `POST /api/experimental/job/:id/cancel` - cancel one background job. */
    fun jobCancelPath(version: OpenCodeApiVersion, jobId: String): String? =
        if (version == OpenCodeApiVersion.V2) {
            "/api/experimental/job/${encodePath(jobId)}/cancel"
        } else {
            null
        }

    /**
     * The job records of a `job.list` answer. Measured shape (one variant per kind):
     * `{id, sessionID, status: running|completed|error|cancelled, title?, time:{started,
     * completed?}, kind: shell|subagent|image|video|codemode}` plus `shellID`/`command`
     * for a shell and `childSessionID`/`agent`/`description` for a subagent.
     *
     * Unknown kinds are kept with their name rather than dropped: a newer server that
     * adds a kind must not make its work invisible.
     */
    fun jobsFromJson(response: JSONObject): List<AgentBackgroundJob> {
        val list = response.optJSONArray("data") ?: response.optJSONArray("jobs") ?: return emptyList()
        return buildList {
            for (i in 0 until list.length()) {
                val o = list.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isBlank()) continue
                val time = o.optJSONObject("time")
                add(
                    AgentBackgroundJob(
                        id = id,
                        kind = o.optString("kind").ifBlank { "unknown" },
                        status = o.optString("status").ifBlank { "running" },
                        title = o.optString("title").takeIf { it.isNotBlank() },
                        // A shell job names its command; a subagent job names what it
                        // was asked to do, and only then which agent runs it. Both are
                        // what tells two running jobs apart on one row.
                        detail = o.optString("command")
                            .ifBlank { o.optString("description") }
                            .ifBlank { o.optString("agent") }
                            .takeIf { it.isNotBlank() },
                        childSessionId = o.optString("childSessionID").takeIf { it.isNotBlank() },
                        startedAt = time?.optLong("started")?.takeIf { it > 0L },
                        completedAt = time?.optLong("completed")?.takeIf { it > 0L },
                    )
                )
            }
        }
    }

    /**
     * The sessions a session spawned, one `parentID` level at a time:
     * `GET /api/session?parentID=<id>` (v1: `/session`). Measured on v2.6.7:
     * the filter returns every direct child, the plain list caps at 50 rows, and
     * `offset` is ignored, so descendants are walked level by level rather than
     * paged. The limit is wide enough that one level fits in a single answer.
     */
    fun sessionListPath(version: OpenCodeApiVersion, parentId: String): String =
        "${sessionCollectionBase(version)}?parentID=${encodePath(parentId)}&limit=1000"

    /**
     * The child sessions of one `parentID` answer, as subagent rows.
     *
     * `/subagents` reads the session list, not the job list: on v2.6.7
     * `GET /api/experimental/job` answers `{"data":[]}` for every session, even
     * parents with dozens of child sessions in `/api/session` - finished jobs
     * are gone from the job view, but the child sessions persist. The job list
     * still backs `/jobs`, which is about work running right now.
     *
     * A child with a `busy` stamp newer than its last `idle` is still working;
     * otherwise its last outcome (`succeeded`/`failed`/`interrupted`) is what
     * the row reports. These rows are history, not live jobs, so they are never
     * cancellable: there is no job id to cancel, only the child session itself.
     */
    fun subagentJobsFromSessionList(response: JSONObject): List<AgentBackgroundJob> {
        val list = response.optJSONArray("data") ?: return emptyList()
        return buildList {
            for (i in 0 until list.length()) {
                val o = list.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isBlank()) continue
                val time = o.optJSONObject("time")
                val busy = time?.optLong("busy")?.takeIf { it > 0L }
                val idle = time?.optLong("idle")?.takeIf { it > 0L }
                val running = busy != null && (idle == null || busy > idle)
                add(
                    AgentBackgroundJob(
                        id = id,
                        kind = "subagent",
                        status = when {
                            running -> "running"
                            else -> when (o.optString("outcome")) {
                                "failed" -> "error"
                                "interrupted" -> "cancelled"
                                else -> "completed"
                            }
                        },
                        title = o.optString("title").takeIf { it.isNotBlank() },
                        detail = o.optString("agent").takeIf { it.isNotBlank() },
                        childSessionId = id,
                        startedAt = time?.optLong("created")?.takeIf { it > 0L },
                        completedAt = if (running) null else idle,
                        cancellable = false,
                    )
                )
            }
        }
    }

    /**
     * The readable part of a running tool's progress metadata. The server types it as
     * an arbitrary object, so the readable candidates are probed by name and anything
     * else is dropped rather than dumped: a row that shows `{...}` is worse than a row
     * that stays quiet.
     */
    fun progressText(metadata: JSONObject?): String? =
        sequenceOf("message", "text", "title", "output", "detail", "status")
            .mapNotNull { key -> metadata?.optString(key)?.takeIf { it.isNotBlank() } }
            .firstOrNull()

    /**
     * Fallback text for one inbox event. The row is localized through
     * [AgentStatusKind], so this only has to be readable when the app does not
     * know the kind. The item's `type` (`user`, `synthetic`, `compaction`,
     * `move`) is server vocabulary, so it is kept in the fallback text and never
     * in a user-facing string.
     */
    private fun inboxText(data: JSONObject, verb: String): String {
        val type = data.optJSONObject("item")?.optString("type")
            ?.takeIf { it.isNotBlank() }
            ?: data.optString("type").takeIf { it.isNotBlank() }
        return "OpenCode background work $verb" + (type?.let { " ($it)" }.orEmpty())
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
            "session.tool.progress" -> {
                // The server updates the tool's metadata while it runs, which for a
                // backgrounded tool is the only sign of life there is. Show it when it
                // is readable text, stay silent when it is not.
                val id = data.optString("id").ifBlank { "tool" }
                val text = progressText(data.optJSONObject("metadata"))
                if (text.isNullOrBlank()) emptyList() else listOf(
                    AgentEvent.ToolOutput(toolId = id, text = text, replace = true)
                )
            }
            /**
             * A shell the harness runs **outside** the tool call: measured on v2.4.2,
             * `session.shell.started` carries `shell:{id,command,cwd,shell,pid,…}` and
             * `session.shell.ended` adds `output` and `exit`. ScreenLink ignored both,
             * so a background command - and its result - never reached the transcript.
             */
            "session.shell.started" -> {
                val shell = data.optJSONObject("shell")
                val id = shell?.optString("id").orEmpty().ifBlank { data.optString("id") }
                    .ifBlank { "shell" }
                listOf(
                    AgentEvent.ToolStarted(
                        toolId = "shell:$id",
                        name = "Shell",
                        input = listOfNotNull(
                            shell?.optString("command")?.takeIf { it.isNotBlank() },
                            shell?.optString("cwd")?.takeIf { it.isNotBlank() }?.let { "in $it" },
                        ).takeIf { it.isNotEmpty() }?.joinToString(" "),
                    )
                )
            }
            "session.shell.ended" -> {
                val shell = data.optJSONObject("shell")
                val id = shell?.optString("id").orEmpty().ifBlank { data.optString("id") }
                    .ifBlank { "shell" }
                val exit = shell?.opt("exit") as? Int
                buildList {
                    val output = data.optString("output")
                        .ifBlank { shell?.optString("metadata").orEmpty() }
                    if (output.isNotBlank()) {
                        add(AgentEvent.ToolOutput(toolId = "shell:$id", text = output, replace = true))
                    }
                    add(
                        AgentEvent.ToolFinished(
                            toolId = "shell:$id",
                            status = if (exit == null || exit == 0) "completed" else "failed",
                            exitCode = exit,
                        )
                    )
                }
            }
            /**
             * The inbox is how backgrounded work reports back: the server enqueues a
             * completion item and delivers it to the model later ("do not wait … until
             * a later completion notification is added"). Without these rows a
             * background job ends in silence and the user cannot tell whether it did.
             */
            "session.inbox.enqueued" -> listOf(
                AgentEvent.Status(
                    text = inboxText(data, "queued"),
                    kind = AgentStatusKind.OPENCODE_INBOX_QUEUED,
                )
            )
            "session.inbox.delivered" -> listOf(
                AgentEvent.Status(
                    text = inboxText(data, "delivered"),
                    kind = AgentStatusKind.OPENCODE_INBOX_DELIVERED,
                )
            )
            "session.inbox.cancelled" -> listOf(
                AgentEvent.Status(
                    text = inboxText(data, "cancelled"),
                    kind = AgentStatusKind.OPENCODE_INBOX_CANCELLED,
                )
            )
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

/**
 * Per-turn token accounting for the v2 SSE stream.
 *
 * `parseEvent` is stateless, but a turn's context is not one event: each
 * `session.step.ended` carries the tokens of a single model call, and the
 * context the model held at the end of the turn is the **last** step's prompt
 * (uncached input plus both cache buckets - the way OpenCode itself counts
 * contextTokens, measured on v2.4.2). Input, output, reasoning and cost
 * accumulate over every step of the turn, because each step re-sends the
 * context and pays for it again. Reasoning is the count OpenCode reports
 * apart from the output - the model's hidden thinking - and is accumulated
 * only when a step actually carries the field, so a server that omits it
 * leaves the split unknown rather than zero.
 *
 * [session.usage.updated] is deliberately not consumed: after the turn ends
 * the server also reports usage for its own follow-up work (title generation
 * and the like), which is not part of the user's turn.
 */
class OpenCodeTurnUsage {

    /** The `provider/model` of the most recent step; the catalogue is keyed by it. */
    var modelRef: String? = null
        private set

    private var inputTokens = 0L
    private var outputTokens = 0L
    private var reasoningTokens = 0L
    private var sawReasoning = false
    private var costUsd = 0.0
    private var sawTokens = false
    private var contextTokens: Long? = null

    /** Feed one raw SSE event. Only the step lifecycle events move the state. */
    fun onEvent(type: String, data: JSONObject) {
        when (type) {
            "session.execution.started" -> reset()
            "session.step.started" -> {
                val model = data.optJSONObject("model")
                val provider = model?.optString("providerID")?.takeIf { it.isNotBlank() }
                val id = model?.optString("id")?.takeIf { it.isNotBlank() }
                if (provider != null && id != null) modelRef = "$provider/$id"
            }
            "session.step.ended" -> {
                val tokens = data.optJSONObject("tokens") ?: return
                val input = tokens.optLong("input")
                val output = tokens.optLong("output")
                val cache = tokens.optJSONObject("cache")
                val cacheRead = cache?.optLong("read") ?: 0L
                val cacheWrite = cache?.optLong("write") ?: 0L
                sawTokens = true
                inputTokens += input
                outputTokens += output
                // OpenCode reports the model's thinking as a count separate from
                // `output`. Fold it in only when the server actually sent the
                // field, so an older server that omits it leaves the split
                // unknown (null) rather than pretending zero thinking.
                if (tokens.has("reasoning")) {
                    reasoningTokens += tokens.optLong("reasoning")
                    sawReasoning = true
                }
                if (data.has("cost")) {
                    costUsd += data.optDouble("cost").takeIf { it.isFinite() } ?: 0.0
                }
                contextTokens = input + cacheRead + cacheWrite
            }
        }
    }

    /**
     * The turn's usage, or null when the stream reported no tokens for it -
     * which is different from reporting zero, and why [sawTokens] is tracked
     * separately from the sums.
     */
    fun toUsage(contextWindow: Long?): AgentUsage? {
        if (!sawTokens) return null
        return AgentUsage(
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            reasoningTokens = if (sawReasoning) reasoningTokens else null,
            costUsd = if (costUsd > 0.0) costUsd else null,
            contextTokens = contextTokens,
            contextWindow = contextWindow,
        )
    }

    fun reset() {
        modelRef = null
        inputTokens = 0L
        outputTokens = 0L
        reasoningTokens = 0L
        sawReasoning = false
        costUsd = 0.0
        sawTokens = false
        contextTokens = null
    }
}
