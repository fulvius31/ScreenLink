package com.sangiorgisrl.screenlink.agent

import org.json.JSONObject

/**
 * Claude Code sub-agent transcripts on the host.
 *
 * A sub-agent is not a resumable session: Claude Code writes one JSONL trace
 * per invocation at `~/.claude/projects/<slug>/<parent-session-id>/subagents/
 * agent-<agentId>.jsonl`, with a small `agent-<agentId>.meta.json` sidecar
 * carrying the agent type and task description. The project slug is a lossy
 * encoding of the working directory, so discovery never guesses it: the
 * parent session id names the directory exactly, and the shell finds it.
 *
 * Everything here is pure except the two command strings; the adapter runs
 * them over SSH and feeds the output through [parse] / [metaFromJson].
 */
object ClaudeSubagentTranscript {

    /** Cap on one transcript read: a runaway trace must not flood the phone. */
    const val MAX_TRANSCRIPT_BYTES = 2_000_000

    /** Subagents listed per `/subagents`; more than this is a listing, not a card. */
    const val MAX_SUBAGENTS = 50

    private val SAFE_ID = Regex("""[A-Za-z0-9_-]+""")

    fun isSafeId(id: String): Boolean = id.isNotEmpty() && SAFE_ID.matches(id)

    /**
     * Find the parent session's subagent traces and print one path per line.
     * `CLAUDE_CONFIG_DIR` moves the whole tree, so it wins when set; otherwise
     * the default `~/.claude` is used. Missing directories print nothing and
     * exit 0: "no sub-agents" is an answer, not an error.
     */
    fun listCommand(parentSessionId: String): String {
        require(isSafeId(parentSessionId)) { "Claude session id is not a safe path segment" }
        return "d=\$(find \"\${CLAUDE_CONFIG_DIR:-\$HOME/.claude}/projects\" -maxdepth 2 " +
            "-type d -name '$parentSessionId' 2>/dev/null | head -n 1); " +
            "[ -n \"\$d\" ] && ls -1 \"\$d/subagents\"/agent-*.jsonl 2>/dev/null | head -n $MAX_SUBAGENTS; true"
    }

    /**
     * Find one trace by its agent id. When the parent's remote session id is
     * known, the search is scoped to that parent's `subagents/` directory:
     * agent ids are only unique per parent, so a global search can return
     * another parent's trace. Without a parent id it falls back to a global
     * search (older child rows have no parent id stored).
     */
    fun findByAgentIdCommand(agentId: String, parentRemoteSessionId: String? = null): String {
        require(isSafeId(agentId)) { "Claude agent id is not a safe file name" }
        if (parentRemoteSessionId != null) {
            require(isSafeId(parentRemoteSessionId)) {
                "Claude parent session id is not a safe path segment"
            }
            return "d=\$(find \"\${CLAUDE_CONFIG_DIR:-\$HOME/.claude}/projects\" -maxdepth 2 " +
                "-type d -name '$parentRemoteSessionId' 2>/dev/null | head -n 1); " +
                "[ -n \"\$d\" ] && echo \"\$d/subagents/agent-$agentId.jsonl\"; true"
        }
        return "find \"\${CLAUDE_CONFIG_DIR:-\$HOME/.claude}/projects\" -type f " +
            "-name 'agent-$agentId.jsonl' 2>/dev/null | head -n 1"
    }

    /** Read one trace, bounded; a cut-off final line is skipped by the parser. */
    fun readCommand(path: String): String {
        require(path.startsWith("/")) { "Claude transcript path must be absolute" }
        require("/subagents/agent-" in path && path.endsWith(".jsonl")) {
            "Claude transcript path is not a subagent trace"
        }
        return "head -c $MAX_TRANSCRIPT_BYTES -- '${path.replace("'", "'\\''")}'"
    }

    /**
     * Read every sidecar for [jsonlPaths] in ONE shell invocation, printing
     * `<jsonlPath>\t<json>` per line (empty json when the sidecar is absent).
     * One SSH exec per sub-agent would pin the listing UI for minutes.
     */
    fun metaAllCommand(jsonlPaths: List<String>): String {
        require(jsonlPaths.isNotEmpty()) { "no transcript paths to read meta for" }
        val files = jsonlPaths.joinToString(" ") { path ->
            val meta = path.removeSuffix(".jsonl") + ".meta.json"
            require(meta.startsWith("/")) { "Claude meta path must be absolute" }
            "'${meta.replace("'", "'\\''")}'"
        }
        return "for m in $files; do p=\"\${m%.meta.json}.jsonl\"; " +
            "printf '%s\\t' \"\$p\"; cat -- \"\$m\" 2>/dev/null || true; echo; done"
    }

    /** The `agentId` named by a trace path, or null for a foreign path. */
    fun agentIdOf(path: String): String? {
        val name = path.substringAfterLast('/').removePrefix("agent-").removeSuffix(".jsonl")
        return name.takeIf { isSafeId(it) }
    }

    /** What the listing shows for one sub-agent. */
    data class SubagentInfo(
        val agentType: String?,
        val description: String?,
        /** The sidecar's `finished` flag; absent means still (or unknown) running. */
        val finished: Boolean,
    )

    /**
     * A listing entry from a sidecar. A missing sidecar (or an unreadable
     * one) still lists the sub-agent, just without its type or task: the
     * trace is the evidence, the manifest only labels it.
     */
    fun metaFromJson(json: JSONObject?): SubagentInfo = SubagentInfo(
        agentType = json?.optString("agentType").takeIf { !it.isNullOrBlank() },
        description = json?.optString("description").takeIf { !it.isNullOrBlank() },
        finished = json?.optBoolean("finished", false) == true,
    )

    /**
     * Turn a trace file's lines into history events, oldest first. The line
     * shapes are the persisted form of the stream protocol: `assistant`
     * lines carry text/thinking/tool_use blocks, `user` lines carry the
     * initial prompt as a string or tool results as blocks. Streaming
     * snapshots can repeat a block under the same id, so duplicates keep
     * only their last (most complete) occurrence.
     */
    fun parse(text: String): List<AgentEvent> {
        val events = mutableListOf<AgentEvent>()
        var lineIndex = 0
        for (line in text.lineSequence()) {
            if (line.isBlank()) {
                lineIndex++
                continue
            }
            val entry = runCatching { JSONObject(line) }.getOrNull()
            if (entry != null) {
                when (entry.optString("type")) {
                    "assistant" -> events += assistantEvents(entry, lineIndex)
                    "user" -> events += userEvents(entry, lineIndex)
                    else -> Unit
                }
            }
            lineIndex++
        }
        return dedupe(events)
    }

    private fun assistantEvents(entry: JSONObject, lineIndex: Int): List<AgentEvent> {
        val entryBase = entry.optString("uuid").ifBlank { "assistant-$lineIndex" }
        val content = entry.optJSONObject("message")?.optJSONArray("content") ?: return emptyList()
        val events = mutableListOf<AgentEvent>()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            when (block.optString("type")) {
                "text" -> {
                    val text = block.optString("text")
                    if (text.isNotBlank()) {
                        // Real content blocks carry no `id`: fall back to
                        // uuid + block index, so a multi-block line keeps
                        // every block instead of deduping to the last one.
                        events += AgentEvent.AssistantMessage(
                            eventId = block.optString("id").takeIf { it.isNotBlank() }
                                ?: "$entryBase-$i",
                            text = text,
                            history = true,
                            fullHistory = true,
                        )
                    }
                }
                "thinking" -> {
                    val text = block.optString("thinking")
                    if (text.isNotBlank()) {
                        events += AgentEvent.ReasoningMessage(
                            eventId = block.optString("id").takeIf { it.isNotBlank() }
                                ?: "$entryBase-reasoning-$i",
                            text = text,
                            history = true,
                            fullHistory = true,
                        )
                    }
                }
                "tool_use" -> {
                    val id = block.optString("id").takeIf { it.isNotBlank() } ?: continue
                    events += AgentEvent.ToolStarted(
                        toolId = id,
                        name = block.optString("name").ifBlank { "Tool" },
                        input = jsonText(block.opt("input")),
                    )
                }
            }
        }
        return events
    }

    private fun userEvents(entry: JSONObject, lineIndex: Int): List<AgentEvent> {
        val content = entry.optJSONObject("message")?.opt("content")
        val base = entry.optString("uuid").ifBlank { "user-$lineIndex" }
        return when (content) {
            is String -> if (content.isNotBlank()) {
                listOf(
                    AgentEvent.UserMessage(
                        eventId = entry.optString("uuid").ifBlank { "user-prompt-$lineIndex" },
                        text = content,
                        history = true,
                        fullHistory = true,
                    )
                )
            } else emptyList()
            is org.json.JSONArray -> {
                val events = mutableListOf<AgentEvent>()
                val run = mutableListOf<String>()
                var runCount = 0
                fun flushTextRun() {
                    if (run.isEmpty()) return
                    runCount++
                    events += AgentEvent.UserMessage(
                        eventId = if (runCount == 1) "$base-text" else "$base-text-$runCount",
                        text = run.joinToString("\n\n"),
                        history = true,
                        fullHistory = true,
                    )
                    run.clear()
                }
                for (i in 0 until content.length()) {
                    val block = content.optJSONObject(i) ?: continue
                    when (block.optString("type")) {
                        "text" -> {
                            val text = block.optString("text")
                            if (text.isNotBlank()) run += text
                        }
                        "tool_result" -> {
                            flushTextRun()
                            val id = block.optString("tool_use_id").takeIf { it.isNotBlank() } ?: continue
                            val text = contentOf(block.opt("content"))
                            if (text.isNotBlank()) events += AgentEvent.ToolOutput(toolId = id, text = text)
                            events += AgentEvent.ToolFinished(
                                toolId = id,
                                status = if (block.optBoolean("is_error", false)) "failed" else "completed",
                            )
                        }
                    }
                }
                flushTextRun()
                events
            }
            else -> emptyList()
        }
    }

    /** Keep only the last occurrence of each identity, in its last position. */
    private fun dedupe(events: List<AgentEvent>): List<AgentEvent> {
        fun key(event: AgentEvent): String? = when (event) {
            is AgentEvent.UserMessage -> "user:${event.eventId}"
            is AgentEvent.AssistantMessage -> "assistant:${event.eventId}"
            is AgentEvent.ReasoningMessage -> "reasoning:${event.eventId}"
            is AgentEvent.ToolStarted -> "tool:${event.toolId}"
            is AgentEvent.ToolOutput -> "output:${event.toolId}"
            is AgentEvent.ToolFinished -> "finished:${event.toolId}"
            else -> null
        }
        val seen = mutableSetOf<String>()
        val kept = ArrayDeque<AgentEvent>()
        for (event in events.asReversed()) {
            val k = key(event)
            if (k != null && !seen.add(k)) continue
            kept.addFirst(event)
        }
        return kept
    }

}
