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
) {
    val isLive: Boolean get() = status.isLive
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
    APPROVAL_RESOLVED(R.string.agent_approval_resolved),
    APPROVAL_CLEARED(R.string.agent_approval_cleared),
    PROCESS_ENDED(R.string.agent_status_process_ended),
    SLASH_UNKNOWN(R.string.agent_slash_unknown),
    SLASH_UNSUPPORTED(R.string.agent_slash_unsupported),
    SLASH_MODEL_SWITCHED(R.string.agent_slash_model_switched),
    SLASH_MODE_SWITCHED(R.string.agent_slash_mode_switched),
    SLASH_SHARE_LINK(R.string.agent_slash_share_link),
    SLASH_DIFF_COUNT(R.string.agent_slash_diff_count),
    SLASH_DIFF_NONE(R.string.agent_slash_diff_none),
    SLASH_REATTACHED(R.string.agent_slash_reattached),
}

data class AgentUsage(
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val costUsd: Double? = null,
)

/** Tool-call presentation metadata. */
data class AgentToolInfo(
    val id: String,
    val name: String,
    val input: String? = null,
    val output: String? = null,
    val status: String = "running",
    val exitCode: Int? = null,
)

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
