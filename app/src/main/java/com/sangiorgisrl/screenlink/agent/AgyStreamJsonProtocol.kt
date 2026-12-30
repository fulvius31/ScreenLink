package com.sangiorgisrl.screenlink.agent

import org.json.JSONObject

/**
 * Antigravity CLI's stream-json protocol, measured on `agy` 1.6.5.
 *
 * The CLI is launched with `--input-format stream-json --output-format
 * stream-json` and kept alive on one process: each stdin line is a
 * `{"event":"user","message":{"content":...}}` prompt, and each turn answers
 * with one `init` (once per process), `step_update` events and a terminal
 * `result` event. There is no control protocol: a slash command the CLI
 * answers itself (e.g. `/model`) ends the session with an `ERROR` result,
 * so ScreenLink never forwards slash commands into this stream.
 */
object AgyStreamJsonProtocol {

    /** Bound on one `/models` catalogue: enough to choose from, short enough to read. */
    const val MAX_MODELS = 100

    /** A user turn: the docs' string form of `message.content`. */
    fun userMessage(text: String): String = JSONObject().apply {
        put("event", "user")
        put("message", JSONObject().apply { put("content", text) })
    }.toString()

    /** Remembers which tool steps have started, so a lone `DONE` still gets a card. */
    class State {
        val seenToolSteps = HashSet<Int>()
    }

    /**
     * Parse one NDJSON line into events. Malformed lines and unknown event
     * types produce nothing: the CLI skips unrecognized input with a warning
     * on stderr, and this side should not invent answers for frames it does
     * not understand.
     */
    fun parseEvent(line: String, state: State): List<AgentEvent> {
        val root = runCatching { JSONObject(line) }.getOrNull() ?: return emptyList()
        return when (root.optString("event")) {
            "init" -> parseInit(root)
            "step_update" -> parseStep(root.optJSONObject("step_update"), state)
            "result" -> parseResult(root.optJSONObject("result"))
            else -> emptyList()
        }
    }

    private fun parseInit(root: JSONObject): List<AgentEvent> {
        val conversationId = root.optString("conversation_id").takeIf { it.isNotBlank() }
            ?: return emptyList()
        val model = root.optJSONObject("init")?.optString("model").takeIf { !it.isNullOrBlank() }
        return listOf(AgentEvent.SessionStarted(remoteSessionId = conversationId, model = model))
    }

    private fun parseStep(step: JSONObject?, state: State): List<AgentEvent> {
        val stepJson = step ?: return emptyList()
        return when (stepJson.optString("step_type")) {
            "agent_response" -> parseAgentResponse(stepJson)
            "tool" -> parseTool(stepJson, state)
            else -> emptyList() // user_input, checkpoint, subagent steps: no card of their own
        }
    }

    private fun parseAgentResponse(step: JSONObject): List<AgentEvent> {
        val delta = step.optString("text_delta").takeIf { it.isNotBlank() }
            ?: return emptyList()
        return listOf(AgentEvent.AssistantDelta(text = delta))
    }

    private fun parseTool(step: JSONObject, state: State): List<AgentEvent> {
        val index = step.optInt("step_index")
        val name = step.optString("tool_name").takeIf { it.isNotBlank() } ?: "tool"
        val toolId = "agy-step-$index"
        val info = step.optJSONObject("tool_info")
        val parameters = info?.optJSONObject("parameters")
        val started = if (state.seenToolSteps.add(index)) {
            listOf(
                AgentEvent.ToolStarted(
                    toolId = toolId,
                    name = name,
                    input = parameters?.toString(),
                )
            )
        } else {
            emptyList()
        }
        if (step.optString("state") != "DONE") return started
        val error = info?.optJSONObject("error")
        val failed = error != null
        val output = info?.optString("output").takeIf { !it.isNullOrBlank() }
        val finished = AgentEvent.ToolFinished(
            toolId = toolId,
            status = if (failed) "error" else "completed",
        )
        return started +
            output?.let { listOf(AgentEvent.ToolOutput(toolId = toolId, text = it, replace = true)) }
                .orEmpty() +
            listOf(finished)
    }

    private fun parseResult(result: JSONObject?): List<AgentEvent> {
        val json = result ?: return emptyList()
        val events = ArrayList<AgentEvent>()
        val response = json.optString("response").takeIf { it.isNotBlank() }
        if (response != null && json.optString("status") == "SUCCESS") {
            events += AgentEvent.AssistantMessage(text = response)
        }
        val usage = json.optJSONObject("usage")?.let { usageJson ->
            AgentUsage(
                inputTokens = usageJson.optLong("input_tokens").takeIf { it > 0L },
                outputTokens = usageJson.optLong("output_tokens").takeIf { it > 0L },
                reasoningTokens = usageJson.optLong("thinking_tokens").takeIf { it > 0L },
            )
        }
        when (json.optString("status")) {
            "SUCCESS" -> events += AgentEvent.TurnFinished(status = "succeeded", usage = usage)
            "ERROR" -> {
                events += AgentEvent.Error(
                    message = json.optString("error").takeIf { it.isNotBlank() }
                        ?: "Antigravity run failed",
                )
                // The turn still has to end: without this the row would sit
                // in RUNNING after the run reported its error.
                events += AgentEvent.TurnFinished(status = "failed", usage = usage)
            }
            "CANCELED", "INTERRUPTED" ->
                events += AgentEvent.TurnFinished(status = "interrupted", usage = usage)
            else -> events += AgentEvent.TurnFinished(
                status = json.optString("status").takeIf { it.isNotBlank() } ?: "failed",
                usage = usage,
            )
        }
        return events
    }

    /**
     * Parse `agy models` output: a `Fetching available models...` header
     * followed by tab-separated `slug<TAB>Display Name` lines. The slug is
     * what `--model` takes; the display name is what the user reads.
     */
    fun modelsFromOutput(output: String): List<AgentModelChoice> =
        output.lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() && !it.startsWith("Fetching") }
            .mapNotNull { line ->
                val slug = line.substringBefore('\t').trim()
                val label = line.substringAfter('\t', slug).trim()
                if (slug.isBlank() || slug.contains(' ')) null
                else AgentModelChoice(id = slug, label = label.takeIf { it.isNotBlank() })
            }
            .take(MAX_MODELS)
            .toList()
}
