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
import com.sangiorgisrl.screenlink.agent.AgentStreamDeath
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

    /**
     * The sentence for a failed action. The adapter's tunnel-death literal is the
     * one message that must be localized here: it is composed without a Resources
     * handle, and showing it in English on an Italian or Spanish screen is exactly
     * the sort of implementation detail the app avoids.
     */
    private fun errorDetail(e: Exception): String =
        if (e.message == AgentStreamDeath.BROKE_MESSAGE) {
            appContext.getString(R.string.agent_stream_dead)
        } else {
            e.message ?: appContext.getString(R.string.agent_error_unknown)
        }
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
    /** Background-job cancel requests the harness has not answered yet. */
    private val _jobsInFlight = MutableStateFlow<Set<String>>(emptySet())
    val jobsInFlight: StateFlow<Set<String>> = _jobsInFlight.asStateFlow()
    /** A job-list read the harness has not answered yet: the card's spinner. */
    private val _jobsRefreshing = MutableStateFlow(false)
    val jobsRefreshing: StateFlow<Boolean> = _jobsRefreshing.asStateFlow()
    /**
     * Slash commands this server has already refused for want of a route. Measured
     * on the request, so the composer stops offering a command that can only fail
     * here while the typed one still answers with the explanation.
     */
    private val _slashUnavailable = MutableStateFlow(emptySet<String>())
    val slashUnavailable: StateFlow<Set<String>> = _slashUnavailable.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            store.ensureTimeline(sessionId)
            // Opening a transcript on an already-live session is not a reconnect,
            // but the turn may have finished while the screen was away. Ask the
            // harness for its newest answer so the partial row can be repaired.
            if (store.session(sessionId)?.isLive == true) {
                runCatching { store.refreshHistory(sessionId) }
            }
            refreshSlashAvailability()
        }
    }

    /**
     * Re-read what this server has refused. Cheap (a set in memory), and the moment
     * it changes is the moment a command just failed, which is also when the composer
     * recomposes.
     */
    private fun refreshSlashAvailability() {
        _slashUnavailable.value = store.unavailableSlashCommands(sessionId)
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
        val invocation = SlashCommands.parse(prompt)
        if (invocation != null) {
            // `/jobs` answers with a snapshot row that replaces the old one, so the
            // wait between the tap and the answer is invisible unless the card says
            // something: the spinner lives here, where the request is known.
            if (invocation.name == "jobs") _jobsRefreshing.value = true
            _sending.value = true
            viewModelScope.launch {
                try {
                    val outcome = store.runSlashCommand(sessionId, prompt)
                    if (outcome == SlashOutcome.DISCONNECT_REQUESTED) disconnect()
                } catch (e: Exception) {
                    val detail = errorDetail(e)
                    // A command the server refused on a transport that is still
                    // open is not a dead session. Marking it terminal would park
                    // the row in ERROR while the runner is still alive, and the
                    // service then (rightly) refuses to replace a working
                    // transport - leaving a Reconnect button that does nothing.
                    store.appendEvent(
                        sessionId,
                        AgentEvent.Error(message = detail, terminal = !store.transportIsLive(sessionId)),
                    )
                    _messages.trySend(
                        UiText.Resource(R.string.agent_error_send, uiArg(detail))
                    )
                } finally {
                    _sending.value = false
                    _jobsRefreshing.value = false
                    // A command that failed because the route does not exist is measured
                    // by the adapter; the composer stops offering it. Read here, where the
                    // failure has just happened, rather than guessed from a version.
                    refreshSlashAvailability()
                }
            }
            return
        }
        _sending.value = true
        viewModelScope.launch {
            try {
                store.sendPrompt(sessionId, prompt)
            } catch (e: Exception) {
                val detail = errorDetail(e)
                // Same rule as the command path: only a transport that stopped
                // existing ends the session.
                store.appendEvent(
                    sessionId,
                    AgentEvent.Error(message = detail, terminal = !store.transportIsLive(sessionId)),
                )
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
                withdrawAskNotification()
            } catch (e: Exception) {
                _messages.trySend(
                    UiText.Resource(
                        R.string.agent_error_approval,
                        uiArg(errorDetail(e)),
                    )
                )
            } finally {
                _approvalsInFlight.value = _approvalsInFlight.value - approvalId
            }
        }
    }

    /**
     * Cancel one background job. The row itself is not removed here: the harness
     * reports the job as cancelled over its event stream, and the snapshot row is
     * rebuilt from that answer, so the transcript stays what the server says
     * rather than what the tap hoped for.
     */
    fun cancelBackgroundJob(jobId: String) {
        if (jobId in _jobsInFlight.value) return
        _jobsInFlight.value = _jobsInFlight.value + jobId
        viewModelScope.launch {
            try {
                store.cancelBackgroundJob(sessionId, jobId)
            } catch (e: Exception) {
                _messages.trySend(
                    UiText.Resource(
                        R.string.agent_error_job_cancel,
                        uiArg(errorDetail(e)),
                    )
                )
            } finally {
                _jobsInFlight.value = _jobsInFlight.value - jobId
            }
        }
    }

    fun respondUserInput(approvalId: String, answers: Map<String, List<String>>) {
        if (approvalId in _approvalsInFlight.value) return
        _approvalsInFlight.value = _approvalsInFlight.value + approvalId
        viewModelScope.launch {
            try {
                store.respondUserInput(sessionId, approvalId, answers)
                withdrawAskNotification()
            } catch (e: Exception) {
                _messages.trySend(
                    UiText.Resource(
                        R.string.agent_error_user_input,
                        uiArg(errorDetail(e)),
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
                withdrawAskNotification()
            } catch (e: Exception) {
                _messages.trySend(
                    UiText.Resource(
                        R.string.agent_error_user_input,
                        uiArg(errorDetail(e)),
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
                withdrawAskNotification()
            } catch (e: Exception) {
                _messages.trySend(
                    UiText.Resource(
                        R.string.agent_error_user_input,
                        uiArg(errorDetail(e)),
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
                        uiArg(errorDetail(e)),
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
                    uiArg(errorDetail(e)),
                )
            )
        }
    }

    /**
     * Whether this session's chat is on screen. The screen reports on resume and on
     * pause, so a turn that ends while the user is reading stays silent, and leaving
     * the app starts notifying again.
     */
    fun setViewed(viewed: Boolean) {
        if (viewed) {
            store.markViewed(sessionId)
            // Reading the transcript answers the notification that pointed at it - both
            // the finished-turn one and the one that said an answer was owed.
            AgentSessionService.cancelTurnAlert(appContext, sessionId)
            AgentSessionService.cancelAskAlert(appContext, sessionId)
        } else {
            store.clearViewed(sessionId)
        }
    }

    /**
     * Take back the notification that asked for this answer.
     *
     * The runner also withdraws it when the harness reports the request resolved, but a
     * harness that answers without echoing - or an answer sent while the transport is
     * being replaced - would otherwise leave a line standing over a question that has
     * been answered. Only after the send worked: a failed answer means the harness really
     * is still waiting.
     */
    private fun withdrawAskNotification() {
        AgentSessionService.cancelAskAlert(appContext, sessionId)
    }

    fun reconnect() {
        val session = store.session(sessionId) ?: return
        try {
            AgentSessionService.start(appContext, session.id)
        } catch (e: Exception) {
            _messages.trySend(
                UiText.Resource(
                    R.string.agent_error_reconnect,
                    uiArg(errorDetail(e)),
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
                        uiArg(errorDetail(e)),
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
