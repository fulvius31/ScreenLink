package com.sangiorgisrl.screenlink.agent

import androidx.annotation.StringRes
import com.sangiorgisrl.screenlink.R
import java.util.UUID

/**
 * The coding-agent CLIs ScreenLink can drive over an SSH exec channel.
 *
 * Each one is integrated through its own machine-readable protocol, not by
 * scraping a terminal: Codex app-server (JSON-RPC/JSONL), Claude Code print mode
 * (stream-json), and OpenCode's headless server (HTTP + SSE). The enum is the
 * stable tag persisted in session metadata; resource ids are only for display.
 */
enum class AgentHarness(
    val id: String,
    val binary: String,
    @StringRes val labelRes: Int,
    @StringRes val descriptionRes: Int,
) {
    CODEX(
        id = "codex",
        binary = "codex",
        labelRes = R.string.agent_codex,
        descriptionRes = R.string.agent_codex_desc,
    ),
    CLAUDE(
        id = "claude",
        binary = "claude",
        labelRes = R.string.agent_claude,
        descriptionRes = R.string.agent_claude_desc,
    ),
    OPENCODE(
        id = "opencode",
        binary = "opencode",
        labelRes = R.string.agent_opencode,
        descriptionRes = R.string.agent_opencode_desc,
    ),
    ANTIGRAVITY(
        id = "antigravity",
        binary = "agy",
        labelRes = R.string.agent_antigravity,
        descriptionRes = R.string.agent_antigravity_desc,
    );

    companion object {
        fun fromId(id: String): AgentHarness? = entries.firstOrNull { it.id == id }
    }
}

/** How much the remote agent is allowed to do without asking the user. */
enum class AgentPermissionMode(
    val id: String,
    @StringRes val labelRes: Int,
    @StringRes val helpRes: Int,
) {
    /** Ask before commands/file changes; the app renders the approval card. */
    ASK(
        id = "ask",
        labelRes = R.string.agent_permission_ask,
        helpRes = R.string.agent_permission_ask_help,
    ),
    /** Read-only planning mode where the harness supports it. */
    PLAN(
        id = "plan",
        labelRes = R.string.agent_permission_plan,
        helpRes = R.string.agent_permission_plan_help,
    ),
    /** Auto-accept edits, but still surface commands the harness asks about. */
    ACCEPT_EDITS(
        id = "acceptEdits",
        labelRes = R.string.agent_permission_accept_edits,
        helpRes = R.string.agent_permission_accept_edits_help,
    );

    companion object {
        fun fromId(id: String): AgentPermissionMode =
            entries.firstOrNull { it.id == id } ?: ASK
    }
}

/**
 * How much internal reasoning a harness is asked to do before it answers.
 *
 * The ladder is the common one across Codex, Claude Code and OpenCode. The
 * harness decides which levels its current model actually advertises: an
 * unsupported level is clamped or rejected by the harness, never guessed here.
 * [DEFAULT] sends nothing, so the model keeps its own setting.
 */
enum class AgentThinkingEffort(
    val id: String,
    @StringRes val labelRes: Int,
) {
    DEFAULT("default", R.string.agent_effort_default),
    LOW("low", R.string.agent_effort_low),
    MEDIUM("medium", R.string.agent_effort_medium),
    HIGH("high", R.string.agent_effort_high),
    XHIGH("xhigh", R.string.agent_effort_xhigh),
    MAX("max", R.string.agent_effort_max);

    /** The value a harness expects; null leaves the choice to the harness. */
    val wire: String? get() = if (this == DEFAULT) null else id

    companion object {
        /** Levels a picker offers, in increasing order; [DEFAULT] is the "no choice" row. */
        val offered: List<AgentThinkingEffort>
            get() = entries.filter { it != DEFAULT }

        fun fromId(id: String?): AgentThinkingEffort =
            entries.firstOrNull { it.id == id?.trim()?.lowercase() } ?: DEFAULT

        /** A non-default level, or null for blank/unknown values. */
        fun wireOrNull(value: String?): AgentThinkingEffort? =
            entries.firstOrNull {
                it != DEFAULT && it.id == value?.trim()?.lowercase()
            }
    }
}

/** Lifecycle of one app-side agent session. */
enum class AgentSessionStatus(
    val id: String,
    @StringRes val labelRes: Int,
) {
    CONNECTING("connecting", R.string.agent_status_connecting),
    CONNECTED("connected", R.string.agent_status_connected),
    RUNNING("running", R.string.agent_status_running),
    WAITING_APPROVAL("waiting_approval", R.string.agent_status_waiting),
    IDLE("idle", R.string.agent_status_idle),
    DISCONNECTED("disconnected", R.string.agent_status_disconnected),
    ERROR("error", R.string.agent_status_error),
    STOPPED("stopped", R.string.agent_status_stopped);

    val isLive: Boolean
        get() = this == CONNECTING || this == CONNECTED || this == RUNNING ||
            this == WAITING_APPROVAL || this == IDLE

    /**
     * Work is happening, or is about to: what a badge may honestly call "running".
     * A harness that is merely attached ([CONNECTED], [IDLE]) is reachable but doing
     * nothing, and counting it would make the bar report work that is not there.
     */
    val isWorking: Boolean
        get() = this == CONNECTING || this == RUNNING || this == WAITING_APPROVAL

    companion object {
        fun fromId(id: String): AgentSessionStatus =
            entries.firstOrNull { it.id == id } ?: DISCONNECTED
    }
}

/** A remote harness probe: installed/version/auth/server capability. */
data class AgentAvailability(
    val harness: AgentHarness,
    val installed: Boolean,
    val version: String? = null,
    /** true = logged in, false = not logged in, null = could not determine. */
    val authenticated: Boolean? = null,
    /** OpenCode only: whether the headless server command is available. */
    val serverSupported: Boolean = false,
    val detail: String? = null,
) {
    val usable: Boolean get() = installed
}

/**
 * Persistent session metadata. The remote process is not persisted here - only
 * the identity needed to reconnect/resume it.
 */
data class AgentSession(
    val id: String,
    val connectionId: Long,
    val connectionName: String,
    val harness: AgentHarness,
    val workspace: String,
    val model: String?,
    val permissionMode: AgentPermissionMode,
    val remoteSessionId: String?,
    val title: String,
    val status: AgentSessionStatus,
    val createdAt: Long,
    val updatedAt: Long,
    val lastError: String? = null,
    val version: String? = null,
    /**
     * Codex config profile (`$CODEX_HOME/<name>.config.toml`). Only Codex uses
     * it; it is applied at launch as `-c` overrides because `codex app-server`
     * has no `--profile` flag.
     */
    val profile: String? = null,
    /**
     * The reasoning depth this session asks for. [AgentThinkingEffort.DEFAULT]
     * sends nothing, so the harness keeps its own setting; every other level is
     * forwarded to the harness at launch and on the mid-session switch.
     */
    val thinkingEffort: AgentThinkingEffort = AgentThinkingEffort.DEFAULT,
    /**
     * The local id of the parent session this one was spawned from, when it is
     * a sub-agent's child session (OpenCode child sessions today). Null for a
     * session the user started directly. The child is a full session of its own:
     * it attaches to the same harness with its own remote id and transcript.
     */
    val parentSessionId: String? = null,
    /**
     * The parent session's *remote* (harness-side) id, when the parent had
     * one. Claude sub-agent transcripts live under a directory named by the
     * parent's remote id, so a child needs it to find its file without
     * scanning every project on the host.
     */
    val parentRemoteSessionId: String? = null,
    /**
     * A session whose transcript can be read but never written: a Claude
     * sub-agent, which exists only as a JSONL file on the host and has no
     * resumable live process. The chat renders its history and nothing else.
     */
    val readOnly: Boolean = false,
    /**
     * Remote loopback port of an already-running OpenCode server this session
     * attaches to (discovered via SSH), instead of starting its own server.
     * Null for sessions that start their own server. The password is never
     * stored here: app-owned servers re-read it from their screen directory,
     * and external servers are expected to be passwordless.
     */
    val externalServerPort: Int? = null,
    /** Local id of the app-owned session whose screen runs [externalServerPort]. */
    val externalServerOwnerId: String? = null,
) {
    val isLive: Boolean get() = status.isLive
    val isWorking: Boolean get() = status.isWorking
    val isSubagent: Boolean get() = parentSessionId != null
}

/** Whether a server request is a permission decision, a structured question, or an OpenCode form. */
enum class AgentApprovalKind {
    PERMISSION,
    USER_INPUT,
    FORM,
}

/** One selectable option on a structured user-input question. */
data class AgentQuestionOption(
    val label: String,
    val description: String? = null,
)

/**
 * One entry of a `/models` catalogue. [id] is the machine value the harness
 * expects (`provider/model` for OpenCode, an alias for Claude, a model id for
 * Codex); [label] and [description] are what the row shows.
 */
data class AgentModelChoice(
    val id: String,
    val label: String? = null,
    val description: String? = null,
)

/**
 * One background job of a session, as OpenCode's `job.list` reports it
 * (`{id, sessionID, status, title?, time:{started, completed?}, kind}` plus the
 * kind-specific fields).
 *
 * [kind] is kept as the server's word (`shell`, `subagent`, `codemode`, `image`,
 * `video`, or anything a newer server adds) rather than an enum: dropping a kind
 * the app does not know would hide work that is running on the user's box.
 */
data class AgentBackgroundJob(
    val id: String,
    val kind: String,
    val status: String,
    val title: String? = null,
    /** The command of a shell job, or the agent of a subagent job. */
    val detail: String? = null,
    /** A subagent job runs in a child session; this is that session's id. */
    val childSessionId: String? = null,
    val startedAt: Long? = null,
    val completedAt: Long? = null,
    /**
     * False for rows built from the session list rather than the job list:
     * their [id] is a child session id, and there is no background job to
     * cancel. The UI must not offer Cancel for them.
     */
    val cancellable: Boolean = true,
) {
    /** Still going, so the row gets a spinner and a Cancel action. */
    val isRunning: Boolean get() = status == "running"

    /** True when this job's work can be opened as its own session. */
    val opensChildSession: Boolean get() = kind == "subagent" && !childSessionId.isNullOrBlank()

    /**
     * The kind as a word the user knows. Unknown kinds keep the generic label
     * rather than the server's raw token: the job is still listed, but a made-up
     * word in the middle of a translated UI helps nobody.
     */
    @get:StringRes
    val kindLabelRes: Int
        get() = when (kind) {
            "shell" -> R.string.agent_job_kind_shell
            "subagent" -> R.string.agent_job_kind_subagent
            "image" -> R.string.agent_job_kind_image
            "video" -> R.string.agent_job_kind_video
            "codemode" -> R.string.agent_job_kind_codemode
            else -> R.string.agent_job_kind_unknown
        }

    /** Same rule for the state word; the raw value stays available in details. */
    @get:StringRes
    val statusLabelRes: Int
        get() = when (status) {
            "running" -> R.string.agent_job_status_running
            "completed" -> R.string.agent_job_status_completed
            "error" -> R.string.agent_job_status_error
            "cancelled" -> R.string.agent_job_status_cancelled
            else -> R.string.agent_job_status_unknown
        }
}

/**
 * A Codex request_user_input question. Codex supports one to three questions per
 * request, each answered with one or more strings. Options are suggestions; when
 * [isOther] is true (or there are no options) the host also offers free text.
 */
data class AgentQuestion(
    val id: String,
    val header: String = "",
    val question: String,
    val options: List<AgentQuestionOption> = emptyList(),
    val isOther: Boolean = false,
    val isSecret: Boolean = false,
    /** Claude's AskUserQuestion can ask for more than one selected option. */
    val multiSelect: Boolean = false,
)

/** One OpenCode form option. The wire value may differ from its display label. */
data class AgentFormOption(
    val value: String,
    val label: String,
    val description: String? = null,
)

enum class AgentFormFieldType {
    STRING,
    NUMBER,
    INTEGER,
    BOOLEAN,
    MULTISELECT,
    EXTERNAL,
}

enum class AgentFormConditionOp {
    EQ,
    NEQ,
}

/** A typed value in an OpenCode form answer, condition, or default. */
sealed interface AgentFormValue {
    data class Text(val value: String) : AgentFormValue
    data class NumberValue(val value: Double) : AgentFormValue
    data class BooleanValue(val value: Boolean) : AgentFormValue
    data class Selections(val values: List<String>) : AgentFormValue
}

data class AgentFormCondition(
    val key: String,
    val op: AgentFormConditionOp,
    val value: AgentFormValue,
)

/**
 * One OpenCode v2 form field. OpenCode forms are a superset of the simple
 * question forms used by Codex and Claude: they can carry booleans, numbers,
 * multiselects, conditional visibility, and an external authentication link.
 */
data class AgentFormField(
    val key: String,
    val type: AgentFormFieldType,
    val title: String = "",
    val description: String? = null,
    val required: Boolean = false,
    val hidden: Boolean = false,
    val options: List<AgentFormOption> = emptyList(),
    val custom: Boolean = false,
    val defaultValue: AgentFormValue? = null,
    val minLength: Int? = null,
    val maxLength: Int? = null,
    val minimum: Double? = null,
    val maximum: Double? = null,
    val minItems: Int? = null,
    val maxItems: Int? = null,
    val format: String? = null,
    val placeholder: String? = null,
    val pattern: String? = null,
    val url: String? = null,
    val conditions: List<AgentFormCondition> = emptyList(),
)

/** The complete form attached to an [AgentApprovalKind.FORM] request. */
data class AgentForm(
    val id: String,
    val title: String,
    val message: String? = null,
    val fields: List<AgentFormField> = emptyList(),
)

/** One server request that needs a user answer. */
data class AgentApproval(
    val id: String,
    val title: String,
    val description: String? = null,
    val toolName: String? = null,
    val command: String? = null,
    val input: String? = null,
    val suggestions: List<String> = emptyList(),
    val kind: AgentApprovalKind = AgentApprovalKind.PERMISSION,
    val questions: List<AgentQuestion> = emptyList(),
    /** Present when [kind] is [AgentApprovalKind.FORM]. */
    val form: AgentForm? = null,
    /**
     * False when the harness cannot implement "allow for session" for this
     * request. Claude Code only supports it when it supplied permission
     * suggestions, so the UI must not promise a session-wide grant otherwise.
     */
    val allowSession: Boolean = true,
)

enum class ApprovalDecision(val wire: String) {
    ALLOW_ONCE("allow_once"),
    DENY("deny"),
    ALLOW_SESSION("allow_session");

    companion object {
        fun fromId(id: String): ApprovalDecision =
            entries.firstOrNull { it.id == id } ?: DENY
    }

    val id: String get() = wire
}

/**
 * Stable, localizable status notices. The raw [AgentEvent.Status.text] is kept
 * for persistence/debugging and for older logs; the UI uses the kind when known.
 */
enum class AgentStatusKind(@StringRes val textRes: Int) {
    CODEX_TURN_STARTED(R.string.agent_status_codex_turn_started),
    CODEX_THREAD_STATUS(R.string.agent_status_codex_thread),
    CODEX_COMPACTED(R.string.agent_status_codex_compacted),
    CODEX_RETRY(R.string.agent_status_codex_retry),
    CODEX_ELICITATION_DECLINED(R.string.agent_status_codex_elicitation_declined),
    CODEX_USER_INPUT_UNSUPPORTED(R.string.agent_status_codex_user_input_unsupported),
    CLAUDE_INIT_FALLBACK(R.string.agent_status_claude_init_fallback),
    CLAUDE_API_RETRY(R.string.agent_status_claude_retry),
    CLAUDE_COMPACTED(R.string.agent_status_claude_compacted),
    CLAUDE_STATUS(R.string.agent_status_claude_status),
    CLAUDE_RESPONDING(R.string.agent_status_claude_responding),
    CLAUDE_ELICITATION_DECLINED(R.string.agent_status_claude_elicitation_declined),
    CLAUDE_INTERACTION_UNSUPPORTED(R.string.agent_status_claude_interaction_unsupported),
    CLAUDE_DIALOG_UNSUPPORTED(R.string.agent_status_claude_dialog_unsupported),
    OPENCODE_CONNECTED(R.string.agent_status_opencode_connected),
    OPENCODE_RUNNING(R.string.agent_status_opencode_running),
    OPENCODE_RETRY(R.string.agent_status_opencode_retry),
    OPENCODE_COMPACTING(R.string.agent_status_opencode_compacting),
    OPENCODE_COMPACTED(R.string.agent_status_opencode_compacted),
    OPENCODE_SERVER_ATTEMPT(R.string.agent_status_opencode_server_attempt),
    OPENCODE_MODEL_DEFAULT(R.string.agent_status_opencode_model_default),
    OPENCODE_MODEL_SWITCH_FAILED(R.string.agent_status_opencode_model_switch_failed),
    OPENCODE_PREVIOUS_SESSION_MISSING(R.string.agent_status_opencode_previous_missing),
    OPENCODE_V1_PLAN(R.string.agent_status_opencode_v1_plan),
    OPENCODE_V1_EDIT(R.string.agent_status_opencode_v1_edit),
    OPENCODE_FORM_UNSUPPORTED(R.string.agent_status_opencode_form_unsupported),
    /** Background work finished and is queued for the agent to read. */
    OPENCODE_INBOX_QUEUED(R.string.agent_status_opencode_inbox_queued),
    /** The queued background result was handed to the agent as a new turn input. */
    OPENCODE_INBOX_DELIVERED(R.string.agent_status_opencode_inbox_delivered),
    /** A queued background report was dropped before the agent read it. */
    OPENCODE_INBOX_CANCELLED(R.string.agent_status_opencode_inbox_cancelled),
    /** This server has no job list, so /jobs and the panel have nothing to show. */
    OPENCODE_JOBS_UNSUPPORTED(R.string.agent_status_opencode_jobs_unsupported),
    /** /jobs asked, and the harness answered "nothing is running". */
    SLASH_JOBS_NONE(R.string.agent_slash_jobs_none),
    /** /subagents asked, and the harness answered "no child sessions". */
    SLASH_SUBAGENTS_NONE(R.string.agent_slash_subagents_none),
    /** /subagents asked, and the harness answered with this many child sessions. */
    SLASH_SUBAGENTS_COUNT(R.string.agent_slash_subagents_count),
    APPROVAL_RESOLVED(R.string.agent_approval_resolved),
    APPROVAL_CLEARED(R.string.agent_approval_cleared),
    PROCESS_ENDED(R.string.agent_status_process_ended),
    SLASH_UNKNOWN(R.string.agent_slash_unknown),
    SLASH_UNSUPPORTED(R.string.agent_slash_unsupported),
    SLASH_MODEL_SWITCHED(R.string.agent_slash_model_switched),
    SLASH_EFFORT_SWITCHED(R.string.agent_slash_effort_switched),
    SLASH_CLEARED(R.string.agent_slash_cleared),
    SLASH_MODE_SWITCHED(R.string.agent_slash_mode_switched),
    SLASH_SHARE_LINK(R.string.agent_slash_share_link),
    SLASH_DIFF_COUNT(R.string.agent_slash_diff_count),
    SLASH_DIFF_NONE(R.string.agent_slash_diff_none),
    SLASH_REATTACHED(R.string.agent_slash_reattached),
}

data class AgentUsage(
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    /**
     * Reasoning (thinking) tokens the harness reports as a count separate from
     * [outputTokens]. OpenCode splits them: its `tokens.output` is the visible
     * answer while `tokens.reasoning` is the model's hidden thinking, and the
     * two are summed apart. Null means the harness folds thinking into
     * [outputTokens] (or reports no split at all), so nothing extra is added.
     */
    val reasoningTokens: Long? = null,
    val costUsd: Double? = null,
    /**
     * How many tokens the model's context held on its last call, as the harness
     * reports it. Each harness counts this its own way (Codex: the last call's
     * total; Anthropic-shaped APIs: input plus both cache buckets) - the field
     * only ever carries what was measured, never an estimate.
     */
    val contextTokens: Long? = null,
    /**
     * The model's context window in tokens, when the harness or its model
     * catalogue reports one. Null means "not reported", which is different
     * from zero: the percentage must not be invented for it.
     */
    val contextWindow: Long? = null,
) {
    /**
     * The tokens this turn generated: the completion count plus the reasoning
     * count when the harness reports the two apart. This is the numerator the
     * tok/s rate divides by the writing window, and it has to match what that
     * window spans - the window covers the answer rows and the reasoning rows
     * alike, so a harness that splits reasoning out has to have it counted
     * here or every thinking turn is silently reported as slower than it was.
     * Null exactly when [outputTokens] is null: a rate with no tokens to divide.
     */
    val generationTokens: Long?
        get() {
            val out = outputTokens ?: return null
            return if (reasoningTokens != null) out + reasoningTokens else out
        }
}

/**
 * The normalized event stream every adapter produces. UI and persistence know
 * only this type, so adding a harness does not add branches to the timeline.
 */
sealed interface AgentEvent {
    val eventId: String
    val at: Long

    data class UserMessage(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val text: String,
        /**
         * True when this prompt came from the harness's history read rather
         * than from the composer: a child session's past prompts are recovered
         * this way, and a re-read must not append the same prompt twice.
         */
        val history: Boolean = false,
        /**
         * True when [history] comes from a full historical replay (a child
         * transcript or a paginated log replay) rather than a single reconnect
         * snapshot. Full-history rows dedupe only by event id, never by text, so
         * two distinct repeated answers are both kept.
         */
        val fullHistory: Boolean = false,
    ) : AgentEvent

    data class AssistantDelta(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val text: String,
    ) : AgentEvent

    data class AssistantMessage(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val text: String,
        /**
         * True when this is a snapshot of a message the server is still writing.
         * The normal final envelope leaves this false; the reconnect history
         * reader sets it when the server has not reported the message completed,
         * so the partial answer does not look settled.
         */
        val streaming: Boolean = false,
        /**
         * True when this event came from the reconnect history read rather than
         * the live stream. The timeline uses it to ignore an answer that belongs
         * to a turn before the user's newest local prompt (for example a send
         * that failed while the connection was down).
         */
        val history: Boolean = false,
        /** See [UserMessage.fullHistory]. */
        val fullHistory: Boolean = false,
    ) : AgentEvent

    data class ReasoningDelta(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val text: String,
    ) : AgentEvent

    data class ReasoningMessage(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val text: String,
        /** True when this reasoning row came from a full historical replay. */
        val history: Boolean = false,
        /** See [UserMessage.fullHistory]. */
        val fullHistory: Boolean = false,
    ) : AgentEvent

    data class ToolStarted(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val toolId: String,
        val name: String,
        val input: String? = null,
    ) : AgentEvent

    data class ToolInputDelta(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val toolId: String,
        val text: String,
    ) : AgentEvent

    data class ToolOutput(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val toolId: String,
        val text: String,
        /**
         * A full/final output replaces what has been shown so far; a streaming
         * chunk appends. Harnesses differ here (Codex sends deltas and then an
         * aggregated value), so the distinction belongs on the event, not in the
         * reducer's guesses.
         */
        val replace: Boolean = false,
    ) : AgentEvent

    data class ToolFinished(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val toolId: String,
        val status: String,
        val exitCode: Int? = null,
    ) : AgentEvent

    data class Diff(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val path: String?,
        val patch: String,
    ) : AgentEvent

    data class ApprovalRequest(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val approval: AgentApproval,
    ) : AgentEvent

    data class ApprovalResolved(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val approvalId: String,
        /** null means the server cleared the request without reporting a decision. */
        val decision: ApprovalDecision? = null,
        /** True when this app sent the answer, false when the server cleared it. */
        val byUser: Boolean = false,
        /** True when this app cancelled a form instead of answering it. */
        val cancelled: Boolean = false,
    ) : AgentEvent

    /**
     * A `/models` catalogue as a tappable picker. The transcript must not ask the
     * user to copy an id out of a text blob and paste it back: every entry is a
     * choice the composer can send, exactly like a question option.
     */
    data class ModelChoices(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val models: List<AgentModelChoice>,
        /** The model the harness reports as active, when it reports one. */
        val current: String? = null,
    ) : AgentEvent

    /**
     * The session's background jobs, read from the harness when the transcript needs
     * to say what is still running. It is a snapshot row, not a turn: by default it
     * replaces the previous one instead of appending, and it must not move the
     * session status. A command the user just asked (`/subagents`) passes
     * `replace = false` so its answer lands under the command instead of
     * silently rewriting a card from earlier in the transcript.
     */
    data class BackgroundJobs(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val jobs: List<AgentBackgroundJob>,
        val replace: Boolean = true,
    ) : AgentEvent

    /**
     * A side question answered with `/btw`. The harness answers from the session's
     * context **without adding the exchange to the conversation**, so the answer is
     * not an assistant message: showing it as one would claim a turn that never
     * happened, and the model never saw the question either.
     */
    data class Aside(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val question: String,
        val text: String,
    ) : AgentEvent

    data class Status(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val text: String,
        /** Optional stable code so the UI can localize protocol progress text. */
        val kind: AgentStatusKind? = null,
        val arg1: String? = null,
        val arg2: String? = null,
    ) : AgentEvent

    data class Error(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val message: String,
        /**
         * False for a harness-reported error that does not end the session (for
         * example a denied tool call that the turn continues past). The row is
         * still rendered, but the session status stays live.
         */
        val terminal: Boolean = true,
    ) : AgentEvent

    data class TurnFinished(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val status: String,
        val usage: AgentUsage? = null,
    ) : AgentEvent

    data class SessionStarted(
        override val eventId: String = newId(),
        override val at: Long = System.currentTimeMillis(),
        val remoteSessionId: String,
        val model: String? = null,
    ) : AgentEvent
}

internal fun newId(): String = UUID.randomUUID().toString()
