package com.sangiorgisrl.screenlink.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.ScreenLinkApp
import com.sangiorgisrl.screenlink.agent.AgentEvent
import com.sangiorgisrl.screenlink.agent.AgentFormValue
import com.sangiorgisrl.screenlink.agent.AgentSession
import com.sangiorgisrl.screenlink.agent.AgentSessionStatus
import com.sangiorgisrl.screenlink.agent.AgentSanitizer
import com.sangiorgisrl.screenlink.agent.AgentTimeline
import com.sangiorgisrl.screenlink.agent.ApprovalDecision
import com.sangiorgisrl.screenlink.agent.SlashCommands
import com.sangiorgisrl.screenlink.agent.SlashOutcome
import com.sangiorgisrl.screenlink.i18n.UiText
import com.sangiorgisrl.screenlink.i18n.uiArg
import com.sangiorgisrl.screenlink.session.AgentSessionService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Drives one native agent transcript. All session state is application-scoped;
 * this view model only observes it and forwards user actions.
 */
class AgentChatViewModel(
    application: Application,
    private val sessionId: String,
) : AndroidViewModel(application) {

    private val app = application as ScreenLinkApp
    private val appContext: Application = application
    private val store = app.agents

    val session: StateFlow<AgentSession?> = store.sessions
        .map { list -> list.firstOrNull { it.id == sessionId } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), store.session(sessionId))

    val timeline: StateFlow<AgentTimeline> = store.timelines
        .map { map -> map[sessionId] ?: AgentTimeline() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), store.timeline(sessionId))

    private val _messages = Channel<UiText>(Channel.BUFFERED)
    val messages: Channel<UiText> = _messages

    private val _sending = MutableStateFlow(false)
    val sending: StateFlow<Boolean> = _sending.asStateFlow()

    /** Approval ids whose answer is in flight; their buttons stay disabled. */
    private val _approvalsInFlight = MutableStateFlow<Set<String>>(emptySet())
    val approvalsInFlight: StateFlow<Set<String>> = _approvalsInFlight.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            store.ensureTimeline(sessionId)
        }
    }

    fun send(text: String) {
        val prompt = text.trim()
        if (prompt.isEmpty()) return
        if (prompt.length > AgentSanitizer.MAX_TEXT_CHARS) {
            _messages.trySend(
                UiText.Resource(
                    R.string.agent_error_prompt_too_long,
                    uiArg(AgentSanitizer.MAX_TEXT_CHARS.toString()),
                )
            )
            return
        }
        if (_sending.value) return
        val status = store.session(sessionId)?.status
        if (status == AgentSessionStatus.CONNECTING) {
            _messages.trySend(UiText.Resource(R.string.agent_error_connecting))
            return
        }
        if (status?.isLive != true) {
            _messages.trySend(UiText.Resource(R.string.agent_error_no_live))
            return
        }
        // A `/command` line is dispatched through the harness-aware registry;
        // only ordinary prompts reach the model directly.
        if (SlashCommands.parse(prompt) != null) {
            _sending.value = true
            viewModelScope.launch {
                try {
                    val outcome = store.runSlashCommand(sessionId, prompt)
                    if (outcome == SlashOutcome.DISCONNECT_REQUESTED) disconnect()
                } catch (e: Exception) {
                    val detail = e.message ?: appContext.getString(R.string.agent_error_unknown)
                    store.appendEvent(sessionId, AgentEvent.Error(message = detail))
                    _messages.trySend(
                        UiText.Resource(R.string.agent_error_send, uiArg(detail))
                    )
                } finally {
                    _sending.value = false
                }
            }
            return
        }
        _sending.value = true
        viewModelScope.launch {
            try {
                store.sendPrompt(sessionId, prompt)
            } catch (e: Exception) {
                val detail = e.message ?: appContext.getString(R.string.agent_error_unknown)
                store.appendEvent(sessionId, AgentEvent.Error(message = detail))
                _messages.trySend(
                    UiText.Resource(R.string.agent_error_send, uiArg(detail))
                )
            } finally {
                _sending.value = false
            }
        }
    }

    fun respondApproval(approvalId: String, decision: ApprovalDecision) {
        if (approvalId in _approvalsInFlight.value) return
        _approvalsInFlight.value = _approvalsInFlight.value + approvalId
        viewModelScope.launch {
            try {
                store.respondApproval(sessionId, approvalId, decision)
            } catch (e: Exception) {
                _messages.trySend(
                    UiText.Resource(
                        R.string.agent_error_approval,
                        uiArg(e.message ?: appContext.getString(R.string.agent_error_unknown)),
                    )
                )
            } finally {
                _approvalsInFlight.value = _approvalsInFlight.value - approvalId
            }
        }
    }

    fun respondUserInput(approvalId: String, answers: Map<String, List<String>>) {
        if (approvalId in _approvalsInFlight.value) return
        _approvalsInFlight.value = _approvalsInFlight.value + approvalId
        viewModelScope.launch {
            try {
                store.respondUserInput(sessionId, approvalId, answers)
            } catch (e: Exception) {
                _messages.trySend(
                    UiText.Resource(
                        R.string.agent_error_user_input,
                        uiArg(e.message ?: appContext.getString(R.string.agent_error_unknown)),
                    )
                )
            } finally {
                _approvalsInFlight.value = _approvalsInFlight.value - approvalId
            }
        }
    }

    fun respondForm(approvalId: String, answers: Map<String, AgentFormValue>) {
        if (approvalId in _approvalsInFlight.value) return
        _approvalsInFlight.value = _approvalsInFlight.value + approvalId
        viewModelScope.launch {
            try {
                store.respondForm(sessionId, approvalId, answers)
            } catch (e: Exception) {
                _messages.trySend(
                    UiText.Resource(
                        R.string.agent_error_user_input,
                        uiArg(e.message ?: appContext.getString(R.string.agent_error_unknown)),
                    )
                )
            } finally {
                _approvalsInFlight.value = _approvalsInFlight.value - approvalId
            }
        }
    }

    fun cancelForm(approvalId: String) {
        if (approvalId in _approvalsInFlight.value) return
        _approvalsInFlight.value = _approvalsInFlight.value + approvalId
        viewModelScope.launch {
            try {
                store.cancelForm(sessionId, approvalId)
            } catch (e: Exception) {
                _messages.trySend(
                    UiText.Resource(
                        R.string.agent_error_user_input,
                        uiArg(e.message ?: appContext.getString(R.string.agent_error_unknown)),
                    )
                )
            } finally {
                _approvalsInFlight.value = _approvalsInFlight.value - approvalId
            }
        }
    }

    /** Interrupt the current turn but keep the session alive for follow-ups. */
    fun stop() {
        viewModelScope.launch {
            try {
                store.interrupt(sessionId)
            } catch (e: Exception) {
                _messages.trySend(
                    UiText.Resource(
                        R.string.agent_error_stop,
                        uiArg(e.message ?: appContext.getString(R.string.agent_error_unknown)),
                    )
                )
            }
        }
    }

    /** Close the live transport; the transcript remains available for reconnect. */
    fun disconnect() {
        try {
            AgentSessionService.stop(appContext, sessionId)
        } catch (e: Exception) {
            _messages.trySend(
                UiText.Resource(
                    R.string.agent_error_stop,
                    uiArg(e.message ?: appContext.getString(R.string.agent_error_unknown)),
                )
            )
        }
    }

    fun reconnect() {
        val session = store.session(sessionId) ?: return
        try {
            AgentSessionService.start(appContext, session.id)
        } catch (e: Exception) {
            _messages.trySend(
                UiText.Resource(
                    R.string.agent_error_reconnect,
                    uiArg(e.message ?: appContext.getString(R.string.agent_error_unknown)),
                )
            )
        }
    }

    fun delete(onDeleted: () -> Unit) {
        viewModelScope.launch {
            try {
                runCatching {
                    AgentSessionService.stop(appContext, sessionId, terminateRemote = true)
                }
                store.delete(sessionId)
                onDeleted()
            } catch (e: Exception) {
                _messages.trySend(
                    UiText.Resource(
                        R.string.agent_error_delete,
                        uiArg(e.message ?: appContext.getString(R.string.agent_error_unknown)),
                    )
                )
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        // The transcript is on disk; dropping the in-memory reduction and the
        // open log writer keeps a long session list from growing for the life of
        // the process. A live session is left alone (the service still reduces
        // its events against it).
        app.appScope.launch { store.releaseTimeline(sessionId) }
    }
}
