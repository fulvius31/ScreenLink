package com.sangiorgisrl.screenlink.agent

import androidx.annotation.StringRes
import com.sangiorgisrl.screenlink.R

/**
 * A parsed `/command [args]` line. [name] is lower-case without the leading
 * slash; [args] is the remainder with surrounding whitespace removed.
 */
data class SlashInvocation(val name: String, val args: String)

/**
 * How ScreenLink executes one command for one harness.
 *
 * - LOCAL: ScreenLink answers it from session state; nothing crosses SSH.
 * - REMOTE: the adapter performs a real protocol call (JSON-RPC, control
 *   request or HTTP route). If the harness cannot do it, the adapter reports
 *   the harness's own error rather than ScreenLink inventing an answer.
 * - FORWARD: the harness's own command processor receives the raw line
 *   (Claude's stream-json input handles built-in slash commands itself).
 * - UNSUPPORTED: the harness CLI has this command, but its machine protocol
 *   cannot express it. The transcript says so instead of wasting a model turn.
 */
enum class SlashAction {
    LOCAL,
    REMOTE,
    FORWARD,
    UNSUPPORTED,
}

/** One recognized slash command as offered by one harness. */
data class SlashCommand(
    val name: String,
    val aliases: Set<String>,
    val action: SlashAction,
    @StringRes val descriptionRes: Int,
    /** True when selecting the command in the UI should leave the caret after a space. */
    val takesArgs: Boolean = false,
)

/**
 * The slash-command registry. It is deliberately data-driven and free of
 * Android state so the command set, the per-harness support matrix and the
 * parser are all JVM-testable, and so the autocomplete list, the `/help`
 * output and the dispatcher can never disagree.
 */
object SlashCommands {

    private const val MAX_COMMAND_CHARS = 64

    /**
     * Measured sizes: the OpenCode set ScreenLink can run is 17 commands, Codex's
     * is 10, so 17 keeps a bare `/` complete for every harness here while still
     * bounding what one keystroke can render.
     */
    private const val MAX_AUTOCOMPLETE = 17

    private data class Spec(
        val name: String,
        val aliases: Set<String>,
        @StringRes val descriptionRes: Int,
        val takesArgs: Boolean = false,
        val actions: Map<AgentHarness, SlashAction>,
    )

    private fun all(action: SlashAction): Map<AgentHarness, SlashAction> =
        AgentHarness.entries.associateWith { action }

    /**
     * The union of the Codex CLI, Claude Code and OpenCode slash commands.
     * A harness entry is present only when that CLI knows the command; the
     * action says whether ScreenLink can actually carry it out over the
     * machine protocol. Commands no CLI here knows are not listed at all and
     * are rejected as unknown.
     */
    private val SPECS: List<Spec> = listOf(
        Spec(
            name = "help",
            aliases = setOf("commands"),
            descriptionRes = R.string.agent_cmd_help,
            actions = all(SlashAction.LOCAL),
        ),
        Spec(
            name = "status",
            aliases = emptySet(),
            descriptionRes = R.string.agent_cmd_status,
            actions = all(SlashAction.LOCAL),
        ),
        Spec(
            name = "usage",
            aliases = setOf("cost"),
            descriptionRes = R.string.agent_cmd_usage,
            actions = all(SlashAction.LOCAL),
        ),
        Spec(
            name = "models",
            aliases = emptySet(),
            descriptionRes = R.string.agent_cmd_models,
            actions = mapOf(
                AgentHarness.CODEX to SlashAction.REMOTE,
                // Measured against Claude Code 2.1.289: the control subtype
                // `list_models` answers with the account's catalogue, so this is a
                // real protocol call rather than a local guess.
                AgentHarness.CLAUDE to SlashAction.REMOTE,
                AgentHarness.OPENCODE to SlashAction.REMOTE,
                // `agy models` prints the catalogue; a one-shot SSH exec reads it.
                AgentHarness.ANTIGRAVITY to SlashAction.REMOTE,
            ),
        ),
        Spec(
            name = "model",
            aliases = emptySet(),
            descriptionRes = R.string.agent_cmd_model,
            takesArgs = true,
            actions = mapOf(
                AgentHarness.CODEX to SlashAction.REMOTE,
                AgentHarness.CLAUDE to SlashAction.REMOTE,
                AgentHarness.OPENCODE to SlashAction.REMOTE,
                // --model is a launch flag: the adapter restarts the
                // process on the same conversation id with the new flag.
                AgentHarness.ANTIGRAVITY to SlashAction.REMOTE,
            ),
        ),
        Spec(
            name = "effort",
            aliases = emptySet(),
            descriptionRes = R.string.agent_cmd_effort,
            takesArgs = true,
            actions = mapOf(
                // The v2 turn/start schema carries an `effort` override, and the
                // launch takes `-c model_reasoning_effort`, so this is a real
                // protocol value rather than a local guess.
                AgentHarness.CODEX to SlashAction.REMOTE,
                // Claude Code implements /effort in its own input processor, the
                // way it does /compact; its control protocol has no measured
                // effort subtype, so the CLI answers in its own words.
                AgentHarness.CLAUDE to SlashAction.FORWARD,
                // Measured on `opencode v2.4.2`: the catalogue carries
                // `variants: [{id, settings:{reasoningEffort}}]` per model and
                // the session's model ref carries the chosen variant, so the
                // level is a real protocol value. The server validates nothing,
                // so the app checks the level against the model's own variants
                // and refuses (never routeMisses) what the catalogue lacks.
                AgentHarness.OPENCODE to SlashAction.REMOTE,
                // --effort is a launch flag too; the adapter restarts the
                // conversation with the new level.
                AgentHarness.ANTIGRAVITY to SlashAction.REMOTE,
            ),
        ),
        Spec(
            name = "compact",
            aliases = setOf("summarize"),
            descriptionRes = R.string.agent_cmd_compact,
            actions = mapOf(
                AgentHarness.CODEX to SlashAction.REMOTE,
                // Claude's own input processor implements /compact and emits
                // the compact_boundary event the protocol parser already shows.
                AgentHarness.CLAUDE to SlashAction.FORWARD,
                AgentHarness.OPENCODE to SlashAction.REMOTE,
                AgentHarness.ANTIGRAVITY to SlashAction.UNSUPPORTED,
            ),
        ),
        Spec(
            name = "btw",
            aliases = emptySet(),
            descriptionRes = R.string.agent_cmd_btw,
            takesArgs = true,
            actions = mapOf(
                // Measured, per harness. Claude Code 2.1.289 knows `/btw` itself
                // ("Ask a quick side question without interrupting the main
                // conversation"), so its own input processor answers it. OpenCode
                // implements the command in its client over the v2 `session.generate`
                // route, which ScreenLink calls the same way. codex-cli 0.173.0 has
                // no `/btw`: sending the word to the model would only make it guess.
                AgentHarness.CLAUDE to SlashAction.FORWARD,
                AgentHarness.OPENCODE to SlashAction.REMOTE,
                AgentHarness.CODEX to SlashAction.UNSUPPORTED,
                AgentHarness.ANTIGRAVITY to SlashAction.UNSUPPORTED,
            ),
        ),
        Spec(
            name = "stop",
            aliases = setOf("interrupt", "cancel"),
            descriptionRes = R.string.agent_cmd_stop,
            actions = all(SlashAction.LOCAL),
        ),
        Spec(
            name = "exit",
            aliases = setOf("quit", "disconnect"),
            descriptionRes = R.string.agent_cmd_exit,
            actions = all(SlashAction.LOCAL),
        ),
        Spec(
            name = "permissions",
            aliases = setOf("approvals"),
            descriptionRes = R.string.agent_cmd_permissions,
            takesArgs = true,
            actions = mapOf(
                // Only Claude's control protocol can change the mode of a
                // live session; Codex fixes it at thread start and OpenCode
                // at session creation.
                AgentHarness.CLAUDE to SlashAction.REMOTE,
                AgentHarness.CODEX to SlashAction.UNSUPPORTED,
                AgentHarness.ANTIGRAVITY to SlashAction.UNSUPPORTED,
            ),
        ),
        Spec(
            name = "review",
            aliases = emptySet(),
            descriptionRes = R.string.agent_cmd_review,
            takesArgs = true,
            actions = mapOf(AgentHarness.CODEX to SlashAction.REMOTE),
        ),
        Spec(
            name = "diff",
            aliases = emptySet(),
            descriptionRes = R.string.agent_cmd_diff,
            actions = mapOf(
                AgentHarness.OPENCODE to SlashAction.REMOTE,
                AgentHarness.CODEX to SlashAction.UNSUPPORTED,
                AgentHarness.ANTIGRAVITY to SlashAction.UNSUPPORTED,
            ),
        ),
        Spec(
            name = "share",
            aliases = emptySet(),
            descriptionRes = R.string.agent_cmd_share,
            actions = mapOf(AgentHarness.OPENCODE to SlashAction.REMOTE),
        ),
        Spec(
            name = "unshare",
            aliases = emptySet(),
            descriptionRes = R.string.agent_cmd_unshare,
            actions = mapOf(AgentHarness.OPENCODE to SlashAction.REMOTE),
        ),
        Spec(
            // ScreenLink's own verb over the harness's job list, like /share is
            // its own verb over the share route: the OpenCode TUI has no /jobs.
            // Measured on opencode v2.4.2: GET /api/experimental/job answers
            // {data:[...]} with 200; a v1 server has no such route.
            name = "jobs",
            aliases = setOf("backgrounds"),
            descriptionRes = R.string.agent_cmd_jobs,
            actions = mapOf(AgentHarness.OPENCODE to SlashAction.REMOTE),
        ),
        Spec(
            // The child sessions this parent spawned, on demand instead of
            // waiting for the background card. OpenCode walks the session list
            // by parentID (descendants included), Codex lists descendant threads, and
            // Claude enumerates the subagent transcripts on the host; every
            // row is openable as its own session (read-only for Claude).
            name = "subagents",
            aliases = setOf("children"),
            descriptionRes = R.string.agent_cmd_subagents,
            actions = mapOf(
                AgentHarness.OPENCODE to SlashAction.REMOTE,
                AgentHarness.CODEX to SlashAction.REMOTE,
                AgentHarness.CLAUDE to SlashAction.REMOTE,
                AgentHarness.ANTIGRAVITY to SlashAction.UNSUPPORTED,
            ),
        ),
        Spec(
            // Measured: POST /api/session/:id/background answers 204 with no body
            // and is a no-op while the session is idle. Claude Code does know
            // /background, but its own command "sends this session to the
            // background and frees the terminal" - a headless ScreenLink session
            // has no terminal to free, so the harness command cannot do anything.
            name = "background",
            aliases = setOf("bg"),
            descriptionRes = R.string.agent_cmd_background,
            actions = mapOf(
                AgentHarness.OPENCODE to SlashAction.REMOTE,
                AgentHarness.CLAUDE to SlashAction.UNSUPPORTED,
                AgentHarness.ANTIGRAVITY to SlashAction.UNSUPPORTED,
            ),
        ),
        Spec(
            name = "init",
            aliases = emptySet(),
            descriptionRes = R.string.agent_cmd_init,
            actions = mapOf(
                AgentHarness.CLAUDE to SlashAction.FORWARD,
                AgentHarness.OPENCODE to SlashAction.UNSUPPORTED,
            ),
        ),
        Spec(
            name = "clear",
            aliases = emptySet(),
            descriptionRes = R.string.agent_cmd_clear,
            actions = mapOf(
                // Codex app-server: thread/start accepts `sessionStartSource:
                // "clear"` for exactly this case, and the replacement thread
                // starts with empty history.
                AgentHarness.CODEX to SlashAction.REMOTE,
                // Claude's own input processor implements /clear in stream-json
                // mode (v2.1.117+): it resets the conversation and starts a new
                // session id, which the protocol parser already reports.
                AgentHarness.CLAUDE to SlashAction.FORWARD,
                // OpenCode's TUI makes /clear an alias of /new; the v2 server
                // creates the replacement session through POST /api/session.
                AgentHarness.OPENCODE to SlashAction.REMOTE,
                AgentHarness.ANTIGRAVITY to SlashAction.UNSUPPORTED,
            ),
        ),
        Spec(
            name = "new",
            aliases = setOf("reset"),
            descriptionRes = R.string.agent_cmd_new,
            actions = all(SlashAction.UNSUPPORTED),
        ),
        Spec(
            name = "undo",
            aliases = emptySet(),
            descriptionRes = R.string.agent_cmd_undo,
            actions = mapOf(
                AgentHarness.CLAUDE to SlashAction.UNSUPPORTED,
                AgentHarness.OPENCODE to SlashAction.UNSUPPORTED,
            ),
        ),
        Spec(
            name = "mcp",
            aliases = emptySet(),
            descriptionRes = R.string.agent_cmd_mcp,
            actions = all(SlashAction.UNSUPPORTED),
        ),
    )

    /**
     * Parse a chat line as a slash command. Returns null when the text is an
     * ordinary prompt (it does not start with `/`). A `/...` line whose first
     * token is not a plausible command name also returns null so a message
     * that merely starts with a path-like token is not swallowed.
     */
    fun parse(text: String): SlashInvocation? {
        val trimmed = text.trim()
        if (!trimmed.startsWith("/")) return null
        val body = trimmed.substring(1)
        val nameEnd = body.indexOfFirst { it.isWhitespace() }
        val name = (if (nameEnd < 0) body else body.substring(0, nameEnd)).lowercase()
        val args = if (nameEnd < 0) "" else body.substring(nameEnd + 1).trim()
        if (name.isEmpty() || name.length > MAX_COMMAND_CHARS) return null
        if (!name.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
        return SlashInvocation(name = name, args = args)
    }

    /** Every command this harness's CLI knows, with what ScreenLink can do with it. */
    fun forHarness(harness: AgentHarness): List<SlashCommand> =
        SPECS.mapNotNull { spec ->
            spec.actions[harness]?.let { action ->
                SlashCommand(
                    name = spec.name,
                    aliases = spec.aliases,
                    action = action,
                    descriptionRes = spec.descriptionRes,
                    takesArgs = spec.takesArgs,
                )
            }
        }.sortedBy { it.name }

    /** Resolve a command name or alias for this harness. */
    fun resolve(harness: AgentHarness, name: String): SlashCommand? =
        forHarness(harness).firstOrNull { it.name == name || name in it.aliases }

    /**
     * The commands the composer may offer while the user types. Known-but-
     * unsupported commands are excluded: the autocomplete should not advertise
     * a command that can only fail, but typing it still resolves to an
     * explicit "not available" notice instead of "unknown command".
     *
     * [unavailable] carries what this **server** has already refused (a route it
     * does not have). Measured rather than version-guessed, and treated the same way
     * as a harness-level gap: the suggestion is hidden, the typed command still
     * answers with the sentence that explains it.
     *
     * The list is bounded, but the bound has to stay above the size of a
     * harness's own supported set: the entries are alphabetical, so a cap below
     * that set silently hides the tail of it (a bare `/` is a "show me what this
     * session can do" gesture, and half an answer is a wrong answer).
     */
    fun autocomplete(
        harness: AgentHarness,
        prompt: String,
        unavailable: Set<String> = emptySet(),
    ): List<SlashCommand> {
        val trimmed = prompt.trimStart()
        if (!trimmed.startsWith("/")) return emptyList()
        val body = trimmed.substring(1)
        // Once the user has moved past the command token into arguments, the
        // popup would only get in the way.
        if (body.any { it.isWhitespace() }) return emptyList()
        val prefix = body.lowercase()
        return forHarness(harness)
            .filter { it.action != SlashAction.UNSUPPORTED }
            .filter { command ->
                command.name !in unavailable &&
                    command.aliases.none { it in unavailable }
            }
            .filter { it.name.startsWith(prefix) || it.aliases.any { alias -> alias.startsWith(prefix) } }
            .take(MAX_AUTOCOMPLETE)
    }

    /**
     * Model ids, permission modes and similar machine values are sent to the
     * harness verbatim, so they must be free of control characters and
     * whitespace and bounded. They are not shell-interpreted (launches use
     * fixed, quoted commands), but a hostile value must not reach a JSON-RPC
     * or HTTP payload unbounded.
     */
    fun isSafeMachineValue(value: String): Boolean =
        value.isNotBlank() &&
            value.length <= 256 &&
            !value.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }
}
