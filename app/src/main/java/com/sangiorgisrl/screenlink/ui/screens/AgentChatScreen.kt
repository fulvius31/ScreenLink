package com.sangiorgisrl.screenlink.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.union
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.agent.AgentApproval
import com.sangiorgisrl.screenlink.agent.AgentApprovalKind
import com.sangiorgisrl.screenlink.agent.AgentForm
import com.sangiorgisrl.screenlink.agent.AgentFormError
import com.sangiorgisrl.screenlink.agent.AgentFormField
import com.sangiorgisrl.screenlink.agent.AgentFormFieldType
import com.sangiorgisrl.screenlink.agent.AgentBackgroundJob
import com.sangiorgisrl.screenlink.agent.AgentFormValue
import com.sangiorgisrl.screenlink.agent.AgentFormValidation
import com.sangiorgisrl.screenlink.agent.AgentHarness
import com.sangiorgisrl.screenlink.agent.AgentModelChoice
import com.sangiorgisrl.screenlink.agent.AgentSanitizer
import com.sangiorgisrl.screenlink.agent.AgentSession
import com.sangiorgisrl.screenlink.agent.AgentSessionStatus
import com.sangiorgisrl.screenlink.agent.AgentSessionTitles
import com.sangiorgisrl.screenlink.agent.AgentTimeline
import com.sangiorgisrl.screenlink.agent.AgentTimelineEntry
import com.sangiorgisrl.screenlink.agent.AgentThroughput
import com.sangiorgisrl.screenlink.agent.AgentThinkingEffort
import com.sangiorgisrl.screenlink.agent.AgentTokenFormat
import com.sangiorgisrl.screenlink.agent.AgentTranscriptExport
import com.sangiorgisrl.screenlink.agent.ApprovalDecision
import com.sangiorgisrl.screenlink.agent.SlashCommand
import com.sangiorgisrl.screenlink.agent.SlashCommands
import com.sangiorgisrl.screenlink.i18n.resolve
import com.sangiorgisrl.screenlink.ui.RequestNotificationsForSession
import com.sangiorgisrl.screenlink.ui.adaptive.AdaptiveContent
import com.sangiorgisrl.screenlink.ui.markdown.MarkdownContent
import com.sangiorgisrl.screenlink.ui.theme.Emphasis
import com.sangiorgisrl.screenlink.ui.theme.agentStatusColor
import com.sangiorgisrl.screenlink.ui.theme.statusColors
import com.sangiorgisrl.screenlink.ui.viewmodel.AgentChatViewModel
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Roughly how many autocomplete rows fit in the composer's bounded suggestion
 * height below. Used only to decide when to explain that the list scrolls: the
 * list itself is bounded by height, not by row count, because the command
 * registry's own cap (16) is deliberately high enough to show a harness's whole
 * supported set, and hiding the tail of an alphabetical list is worse than a
 * scroll.
 */
private const val VISIBLE_SUGGESTIONS = 4

// The floating quick scroll buttons occupy a strip at the bottom-right of the
// transcript: two 48dp icon buttons with 8dp between, 12dp above the composer
// edge. The list reserves that strip plus 12dp of clearance, so the newest
// message is never permanently covered by a control.
private val QUICK_SCROLL_RESERVE = 128.dp

// The share sheet receives an intent's extras through a Binder transaction that
// is capped near 1 MB; an intent too big to parcel makes startActivity throw, and
// a transcript with heavy tool evidence can reach that size (the session log alone
// is allowed up to 8 MB). Text at or below this limit rides inline; anything larger
// is staged as a plain-text file and shared through the FileProvider instead.
private const val SHARE_INLINE_TEXT_LIMIT_BYTES = 500 * 1024

private const val TAG = "AgentChat"

private val StringMapSaver = listSaver<Map<String, String>, String>(
    save = { map -> map.entries.flatMap { listOf(it.key, it.value) } },
    restore = { values -> values.chunked(2).filter { it.size == 2 }.associate { it[0] to it[1] } },
)

private val StringListMapSaver = listSaver<Map<String, List<String>>, String>(
    save = { map -> map.entries.flatMap { (key, values) ->
        listOf(key, values.size.toString()) + values
    } },
    restore = { values ->
        buildMap {
            var i = 0
            while (i + 1 < values.size) {
                val key = values[i]
                val count = values[i + 1].toIntOrNull()?.coerceAtLeast(0) ?: 0
                i += 2
                val items = (0 until count).mapNotNull { values.getOrNull(i + it) }
                i += count
                put(key, items)
            }
        }
    },
)

/**
 * Keep ordinary question drafts across rotation, but never persist secret answers
 * into saved instance state.
 */
@Composable
private fun rememberAnswerMap(
    key: String,
    persist: Boolean,
    initial: Map<String, String> = emptyMap(),
): MutableState<Map<String, String>> =
    if (persist) {
        rememberSaveable(key, stateSaver = StringMapSaver) { mutableStateOf(initial) }
    } else {
        remember(key) { mutableStateOf(initial) }
    }

@Composable
private fun rememberSelectedOptions(
    key: String,
    persist: Boolean,
    initial: Map<String, List<String>> = emptyMap(),
): MutableState<Map<String, List<String>>> =
    if (persist) {
        rememberSaveable(key, stateSaver = StringListMapSaver) { mutableStateOf(initial) }
    } else {
        remember(key) { mutableStateOf(initial) }
    }

private val BooleanMapSaver = listSaver<Map<String, Boolean>, String>(
    save = { map -> map.entries.flatMap { listOf(it.key, it.value.toString()) } },
    restore = { values ->
        values.chunked(2)
            .filter { it.size == 2 }
            .associate { it[0] to it[1].toBoolean() }
    },
)

@Composable
private fun rememberBooleanMap(
    key: String,
    persist: Boolean,
    initial: Map<String, Boolean> = emptyMap(),
): MutableState<Map<String, Boolean>> =
    if (persist) {
        rememberSaveable(key, stateSaver = BooleanMapSaver) { mutableStateOf(initial) }
    } else {
        remember(key) { mutableStateOf(initial) }
    }

/** Initial free-text/number/custom values for an OpenCode form. */
internal fun initialFormText(
    form: AgentForm,
    defaults: Map<String, AgentFormValue>,
): Map<String, String> = buildMap {
    for (field in form.fields) {
        val value = defaults[field.key]
        when (field.type) {
            AgentFormFieldType.STRING -> {
                val text = (value as? AgentFormValue.Text)?.value ?: continue
                when {
                    field.options.isEmpty() -> put(field.key, text)
                    field.custom && field.options.none { it.value == text } ->
                        put(field.key, text)
                }
            }
            AgentFormFieldType.NUMBER,
            AgentFormFieldType.INTEGER -> {
                val number = (value as? AgentFormValue.NumberValue)?.value ?: continue
                val formatted = formatFormNumber(number)
                if (formatted.isNotEmpty()) put(field.key, formatted)
            }
            AgentFormFieldType.MULTISELECT -> {
                val selections = (value as? AgentFormValue.Selections)?.values ?: continue
                if (!field.custom) continue
                val allowed = field.options.map { it.value }.toSet()
                selections.firstOrNull { it !in allowed }?.let { put(field.key, it) }
            }
            AgentFormFieldType.BOOLEAN,
            AgentFormFieldType.EXTERNAL -> Unit
        }
    }
}

/** Initial selected option values (including multiselect custom values). */
internal fun initialFormSelections(
    form: AgentForm,
    defaults: Map<String, AgentFormValue>,
): Map<String, List<String>> = buildMap {
    for (field in form.fields) {
        val value = defaults[field.key]
        when (field.type) {
            AgentFormFieldType.STRING -> {
                val text = (value as? AgentFormValue.Text)?.value ?: continue
                if (field.options.any { it.value == text }) put(field.key, listOf(text))
            }
            AgentFormFieldType.MULTISELECT -> {
                val values = (value as? AgentFormValue.Selections)?.values ?: continue
                if (values.isNotEmpty()) put(field.key, values)
            }
            AgentFormFieldType.NUMBER,
            AgentFormFieldType.INTEGER,
            AgentFormFieldType.BOOLEAN,
            AgentFormFieldType.EXTERNAL -> Unit
        }
    }
}

internal fun initialFormBooleans(
    form: AgentForm,
    defaults: Map<String, AgentFormValue>,
): Map<String, Boolean> = buildMap {
    for (field in form.fields) {
        if (field.type != AgentFormFieldType.BOOLEAN) continue
        val value = (defaults[field.key] as? AgentFormValue.BooleanValue)?.value ?: continue
        put(field.key, value)
    }
}

/**
 * Turn the UI's draft state into typed values. Missing optional fields are
 * omitted; a required empty multiselect is kept as an empty selection so the
 * user sees an inline error instead of a silently disabled button.
 */
internal fun formAnswers(
    form: AgentForm,
    textValues: Map<String, String>,
    selectedOptions: Map<String, List<String>>,
    booleans: Map<String, Boolean>,
): Map<String, AgentFormValue> = buildMap {
    for (field in form.fields) {
        when (field.type) {
            AgentFormFieldType.STRING -> {
                val selected = selectedOptions[field.key]?.firstOrNull()
                val typed = textValues[field.key]
                // A present-but-empty text value means the user explicitly
                // cleared the field; it must not fall back to a default.
                val value = when {
                    field.options.isEmpty() -> typed?.let { AgentFormValue.Text(it) }
                    field.custom && typed != null -> AgentFormValue.Text(typed)
                    selected != null -> AgentFormValue.Text(selected)
                    else -> null
                }
                value?.let { put(field.key, it) }
            }
            AgentFormFieldType.NUMBER,
            AgentFormFieldType.INTEGER -> {
                parseFormNumber(textValues[field.key].orEmpty())
                    ?.let { put(field.key, AgentFormValue.NumberValue(it)) }
            }
            AgentFormFieldType.BOOLEAN ->
                booleans[field.key]?.let { put(field.key, AgentFormValue.BooleanValue(it)) }
            AgentFormFieldType.MULTISELECT -> {
                val values = selectedOptions[field.key].orEmpty()
                    .filter { it.isNotBlank() }
                    .distinct()
                if (values.isNotEmpty() || field.required) {
                    put(field.key, AgentFormValue.Selections(values))
                }
            }
            AgentFormFieldType.EXTERNAL ->
                if (booleans[field.key] == true) {
                    put(field.key, AgentFormValue.BooleanValue(true))
                }
        }
    }
}

/** Numbers that cannot be parsed are UI errors, not missing answers. */
internal fun formParseErrors(
    form: AgentForm,
    textValues: Map<String, String>,
): Map<String, AgentFormError> = buildMap {
    for (field in form.fields) {
        if (field.type != AgentFormFieldType.NUMBER &&
            field.type != AgentFormFieldType.INTEGER
        ) {
            continue
        }
        val raw = textValues[field.key]?.trim().orEmpty()
        if (raw.isNotEmpty() && parseFormNumber(raw) == null) {
            put(field.key, AgentFormError.INVALID_NUMBER)
        }
    }
}

/** Accept both "1.5" and the comma decimal separator some IMEs offer. */
internal fun parseFormNumber(raw: String): Double? {
    val value = raw.trim()
    if (value.isEmpty()) return null
    value.toDoubleOrNull()?.let { return it }
    return if (value.count { it == ',' } == 1 && !value.contains('.')) {
        value.replace(',', '.').toDoubleOrNull()
    } else {
        null
    }
}

internal fun formatFormNumber(value: Double): String {
    if (!value.isFinite()) return ""
    if (value == Math.rint(value) && Math.abs(value) < 1e15) {
        return value.toLong().toString()
    }
    return value.toString()
}

/**
 * Native transcript for one agent session. There is no terminal emulator here:
 * the normalized event stream is rendered as messages, tool cards, diffs and
 * approval cards. Input goes back over the same structured protocol.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentChatScreen(
    viewModel: AgentChatViewModel,
    onBack: () -> Unit,
    onDeleted: () -> Unit,
    onOpenSession: (String) -> Unit = {},
    onShowSubagents: (String) -> Unit = {},
) {
    val session by viewModel.session.collectAsStateWithLifecycle()
    val timeline by viewModel.timeline.collectAsStateWithLifecycle()
    val olderEntries by viewModel.olderEntries.collectAsStateWithLifecycle()
    val loadingOlder by viewModel.loadingOlder.collectAsStateWithLifecycle()
    val hasOlder by viewModel.hasOlder.collectAsStateWithLifecycle()
    val sending by viewModel.sending.collectAsStateWithLifecycle()
    val approvalsInFlight by viewModel.approvalsInFlight.collectAsStateWithLifecycle()
    val jobsInFlight by viewModel.jobsInFlight.collectAsStateWithLifecycle()
    val jobsRefreshing by viewModel.jobsRefreshing.collectAsStateWithLifecycle()
    val slashUnavailable by viewModel.slashUnavailable.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    // Same rule as the terminal: ask for notifications once a live agent session
    // exists, because that is the session the notification is about.
    if (session?.isLive == true) RequestNotificationsForSession()
    val resources = LocalResources.current
    val locale: Locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val context = LocalContext.current
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    val copyScope = rememberCoroutineScope()
    var prompt by rememberSaveable { mutableStateOf("") }
    var showDetails by rememberSaveable { mutableStateOf(false) }
    var showDelete by rememberSaveable { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    var autoScroll by rememberSaveable { mutableStateOf(true) }
    // Older pages are outside the bounded live timeline; keep their order and
    // avoid duplicate keys if a live trim later drops rows a loaded page has.
    val displayEntries = remember(olderEntries, timeline.entries) {
        val liveIds = timeline.entries.mapTo(HashSet()) { it.id }
        olderEntries.filterNot { it.id in liveIds } + timeline.entries
    }
    val olderHeaderCount = if (hasOlder && displayEntries.isNotEmpty()) 1 else 0

    // A turn that finishes while this chat is on screen needs no notification; one
    // that finishes after the user left does. Watching the lifecycle rather than
    // composition covers the app being backgrounded over an open chat, where
    // composition never ends.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> viewModel.setViewed(true)
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> viewModel.setViewed(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.setViewed(false)
        }
    }

    LaunchedEffect(Unit) {
        for (message in viewModel.messages) {
            snackbarHostState.showSnackbar(message.resolve(resources))
        }
    }

    // Follow the newest item while the user is at the bottom; the moment they
    // scroll up to read history, streaming tokens must not drag them back.
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }
            .collect { (scrolling, canScrollForward) ->
                if (scrolling) autoScroll = !canScrollForward
            }
    }
    val lastEntry = timeline.entries.lastOrNull()
    val lastTextLength = when (lastEntry) {
        is AgentTimelineEntry.AssistantMessage -> lastEntry.text.length
        is AgentTimelineEntry.ReasoningMessage -> lastEntry.text.length
        is AgentTimelineEntry.ToolCall ->
            (lastEntry.input?.length ?: 0) + (lastEntry.output?.length ?: 0)
        is AgentTimelineEntry.Diff -> lastEntry.patch.length
        else -> 0
    }
    LaunchedEffect(timeline.entries.size, lastTextLength, olderHeaderCount) {
        if (autoScroll && displayEntries.isNotEmpty()) {
            listState.scrollToItem(displayEntries.lastIndex + olderHeaderCount)
        }
    }

    val status = statusColors()
    val statusColor = session?.let { agentStatusColor(it.status) } ?: MaterialTheme.colorScheme.error
    // The last model used, shown with the name in the header (display only: the
    // stored title is what the rename dialog edits).
    val title = session?.let { AgentSessionTitles.withModel(it.title, it.model) }
        ?: stringResource(R.string.agent_title)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = title,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = session?.let {
                                "${stringResource(it.harness.labelRes)} · ${it.connectionName}"
                            } ?: stringResource(R.string.agent_error_session_missing),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
                actions = {
                    if (session?.status == AgentSessionStatus.RUNNING ||
                        session?.status == AgentSessionStatus.WAITING_APPROVAL
                    ) {
                        IconButton(onClick = viewModel::stop) {
                            Icon(
                                Icons.Outlined.Stop,
                                contentDescription = stringResource(R.string.agent_stop),
                            )
                        }
                    }
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(
                                Icons.Outlined.MoreVert,
                                contentDescription = stringResource(R.string.action_more_actions),
                            )
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.agent_details)) },
                                leadingIcon = { Icon(Icons.Outlined.Info, contentDescription = null) },
                                onClick = {
                                    menuOpen = false
                                    showDetails = true
                                },
                            )
                            // A transcript is evidence: let the user take it out of
                            // the app as plain text, without the Markdown/card shape.
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.agent_share_transcript)) },
                                leadingIcon = { Icon(Icons.Outlined.Share, contentDescription = null) },
                                onClick = {
                                    menuOpen = false
                                    val current = session
                                    if (current != null) {
                                        runCatching {
                                            shareTranscript(
                                                context = context,
                                                session = current,
                                                text = AgentTranscriptExport.text(current, timeline),
                                                chooserTitle = context.getString(
                                                    R.string.agent_share_chooser,
                                                ),
                                            )
                                        }.onFailure { failure ->
                                            // A silent tap is indistinguishable from a dead
                                            // control, so the failure is shown and logged
                                            // rather than swallowed.
                                            Log.w(TAG, "Transcript share could not be launched", failure)
                                            copyScope.launch {
                                                snackbarHostState.showSnackbar(
                                                    resources.getString(R.string.agent_share_failed),
                                                )
                                            }
                                        }
                                    }
                                },
                            )
                            if (session?.isLive == true) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.agent_disconnect)) },
                                    leadingIcon = { Icon(Icons.Outlined.LinkOff, contentDescription = null) },
                                    onClick = {
                                        menuOpen = false
                                        viewModel.disconnect()
                                    },
                                )
                            } else {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.agent_reconnect)) },
                                    leadingIcon = { Icon(Icons.Outlined.Refresh, contentDescription = null) },
                                    onClick = {
                                        menuOpen = false
                                        viewModel.reconnect()
                                    },
                                )
                            }
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = stringResource(R.string.agent_delete),
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        Icons.Outlined.Delete,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                    )
                                },
                                onClick = {
                                    menuOpen = false
                                    showDelete = true
                                },
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.union(WindowInsets.ime),
    ) { padding ->
        if (session == null) {
            Box(
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        Icons.Outlined.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(56.dp),
                    )
                    Spacer(Modifier.height(16.dp))
                    Text(
                        text = stringResource(R.string.agent_error_session_missing),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onBack) {
                        Text(stringResource(R.string.action_back))
                    }
                }
            }
            return@Scaffold
        }

        AdaptiveContent(modifier = Modifier.padding(padding)) { _, contentModifier ->
            Column(modifier = contentModifier) {
                SessionHeader(
                    session = session!!,
                    timeline = timeline,
                    statusColor = statusColor,
                    locale = locale,
                )
                Box(modifier = contentModifier.weight(1f)) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .semantics { paneTitle = title },
                        contentPadding = PaddingValues(
                            start = 20.dp,
                            end = 20.dp,
                            top = 12.dp,
                            bottom = QUICK_SCROLL_RESERVE,
                        ),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (hasOlder && displayEntries.isNotEmpty()) {
                            item(key = "load-older") {
                                Box(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (loadingOlder) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(18.dp),
                                                strokeWidth = 2.dp,
                                            )
                                            Text(
                                                text = stringResource(R.string.agent_loading_older),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    } else {
                                        TextButton(onClick = viewModel::loadOlder) {
                                            Text(stringResource(R.string.agent_load_older))
                                        }
                                    }
                                }
                            }
                        }
                        if (displayEntries.isEmpty() && !hasOlder) {
                            item(key = "empty") {
                                EmptyTranscriptCard()
                            }
                        }
                        items(displayEntries, key = { timelineKey(it) }) { entry ->
                            TimelineEntry(
                                entry = entry,
                                session = session!!,
                                approvalsInFlight = approvalsInFlight,
                                jobsInFlight = jobsInFlight,
                                jobsRefreshing = jobsRefreshing,
                                onApproval = viewModel::respondApproval,
                                onUserInput = viewModel::respondUserInput,
                                onForm = viewModel::respondForm,
                                onCancelForm = viewModel::cancelForm,
                                onCopy = { text ->
                                    clipboard?.setPrimaryClip(ClipData.newPlainText("ScreenLink", text))
                                    copyScope.launch {
                                        snackbarHostState.showSnackbar(
                                            resources.getString(R.string.agent_copied)
                                        )
                                    }
                                },
                                // A tapped model goes through the same slash dispatch as
                                // a typed command, so validation and the harness-specific
                                // action stay in one place.
                                onCommand = { text -> viewModel.send(text) },
                                onCancelJob = viewModel::cancelBackgroundJob,
                                onOpenSubagent = { job ->
                                    viewModel.openSubagent(job, onOpenSession)
                                },
                            )
                        }
                    }
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 12.dp, bottom = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        QuickScrollButton(
                            icon = Icons.Outlined.ArrowUpward,
                            contentDescription = stringResource(R.string.agent_previous_message),
                            enabled = listState.canScrollBackward,
                            onClick = {
                                // Leaving the bottom on purpose: streaming must
                                // not drag the reader back down.
                                autoScroll = false
                                val firstEntry = (listState.firstVisibleItemIndex - olderHeaderCount)
                                    .coerceAtLeast(0)
                                val target = previousUserMessageIndex(
                                    displayEntries,
                                    firstEntry,
                                ) ?: 0
                                copyScope.launch {
                                    listState.scrollToItem(target + olderHeaderCount)
                                }
                            },
                        )
                        QuickScrollButton(
                            icon = Icons.Outlined.ArrowDownward,
                            contentDescription = stringResource(R.string.agent_next_message),
                            enabled = listState.canScrollForward,
                            onClick = {
                                val firstEntry = (listState.firstVisibleItemIndex - olderHeaderCount)
                                    .coerceAtLeast(0)
                                val target = nextUserMessageIndex(
                                    displayEntries,
                                    firstEntry,
                                ) ?: displayEntries.lastIndex
                                copyScope.launch {
                                    listState.scrollToItem(target + olderHeaderCount)
                                    // Arriving at the bottom by tap re-arms
                                    // follow-the-newest, exactly as scrolling
                                    // there with a finger does.
                                    if (!listState.canScrollForward) autoScroll = true
                                }
                            },
                        )
                    }
                }
                Composer(
                    prompt = prompt,
                    onPrompt = { prompt = it },
                    sending = sending,
                    live = session!!.isLive &&
                        session!!.status != AgentSessionStatus.CONNECTING,
                    connecting = session!!.status == AgentSessionStatus.CONNECTING,
                    harness = session!!.harness,
                    // What this server has already 404'd, so a command that can only
                    // fail here is not offered any more. Typed, it still explains itself.
                    unavailableCommands = slashUnavailable,
                    readOnly = session!!.readOnly,
                    onSend = {
                        val text = prompt
                        prompt = ""
                        viewModel.send(text)
                    },
                    onReconnect = viewModel::reconnect,
                )
            }
        }
    }

    if (showDetails && session != null) {
        SessionDetailsDialog(
            session = session!!,
            timeline = timeline,
            locale = locale,
            onShowSubagents = { onShowSubagents(session!!.id) },
            onDismiss = { showDetails = false },
        )
    }

    if (showDelete && session != null) {
        AlertDialog(
            onDismissRequest = { showDelete = false },
            icon = { Icon(Icons.Outlined.Delete, contentDescription = null) },
            title = { Text(stringResource(R.string.agent_delete_title)) },
            text = { Text(stringResource(R.string.agent_delete_body, session!!.title)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDelete = false
                        viewModel.delete(onDeleted)
                    },
                ) {
                    Text(
                        text = stringResource(R.string.agent_delete_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showDelete = false }) {
                    Text(stringResource(R.string.agent_cancel))
                }
            },
        )
    }
}

@Composable
private fun SessionHeader(
    session: AgentSession,
    timeline: AgentTimeline,
    statusColor: Color,
    locale: Locale,
) {
    val status = statusColors()
    // Message times are formatted in the app's current locale, the same way
    // SessionDetailsDialog formats the session's own Created/Updated times.
    val dateFormat = remember(locale) {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale)
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 10.dp),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Outlined.SmartToy,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(session.harness.labelRes),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = session.workspace,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    modifier = Modifier
                        .clip(MaterialTheme.shapes.small)
                        .background(statusColor.copy(alpha = 0.12f))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(statusColor),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(session.status.labelRes),
                        style = MaterialTheme.typography.labelMedium,
                        color = statusColor,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            if (session.isSubagent) {
                // A child session is one its parent spawned: say so up front,
                // before the transcript, so its prompts are not read as the
                // user's own conversation with the parent.
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.agent_subagent),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // The times of the last messages the user and the agent sent. Both are
            // this device's clock readings, not the harness host's: prompts are
            // stamped when sent and answers when observed here. Shown inline so the
            // last exchange stays identifiable without opening session details.
            timeline.lastUserMessageAt?.let { at ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(
                        R.string.agent_last_user_message,
                        dateFormat.format(Date(at)),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            timeline.lastAssistantMessageAt?.let { at ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(
                        R.string.agent_last_agent_message,
                        dateFormat.format(Date(at)),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // The context indicator: what the newest turn measured against the
            // model's window, kept between turns the way a terminal status line
            // is. It appears only once a turn reported both numbers, so a
            // harness that never names its window never shows a percentage,
            // and a completed compaction retires the reading until the next
            // turn measures the smaller context.
            timeline.latestContextUsage?.let { usage ->
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.agent_context_label),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(
                            R.string.agent_context_value,
                            AgentTokenFormat.count(usage.contextTokens ?: 0L),
                            AgentTokenFormat.count(usage.contextWindow ?: 0L),
                            AgentTokenFormat.percent(
                                usage.contextTokens ?: 0L,
                                usage.contextWindow ?: 0L,
                            ),
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            if (timeline.isStreaming && session.isLive) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.agent_streaming),
                        style = MaterialTheme.typography.labelMedium,
                        color = status.connecting,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    // How fast the answer is arriving. Estimated while the turn
                    // streams (only characters cross the wire), exact once the
                    // harness reports its token counts on the turn's own row.
                    streamingRate(timeline)?.let { rate ->
                        Text(
                            text = stringResource(R.string.agent_streaming_rate, rate),
                            style = MaterialTheme.typography.labelMedium,
                            color = status.connecting,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
            } else if (session.status == AgentSessionStatus.WAITING_APPROVAL) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        tint = status.connecting,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.agent_approval_pending),
                        style = MaterialTheme.typography.labelMedium,
                        color = status.connecting,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            session.lastError?.let { error ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun EmptyTranscriptCard() {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                Icons.Outlined.SmartToy,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(40.dp),
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.agent_empty_transcript),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * LazyColumn keys must be unique across entry kinds. Harness tool ids and
 * permission ids come from different namespaces and could theoretically
 * collide, so namespace them here without changing the wire id used for
 * approval responses.
 */
private fun timelineKey(entry: AgentTimelineEntry): String = when (entry) {
    is AgentTimelineEntry.UserMessage -> "user:${entry.id}"
    is AgentTimelineEntry.AssistantMessage -> "assistant:${entry.id}"
    is AgentTimelineEntry.ReasoningMessage -> "reasoning:${entry.id}"
    is AgentTimelineEntry.ToolCall -> "tool:${entry.id}"
    is AgentTimelineEntry.Diff -> "diff:${entry.id}"
    is AgentTimelineEntry.Approval -> "approval:${entry.id}"
    is AgentTimelineEntry.Notice -> "notice:${entry.id}"
    is AgentTimelineEntry.ModelChoices -> "models:${entry.id}"
    is AgentTimelineEntry.BackgroundJobs -> "jobs:${entry.id}"
    is AgentTimelineEntry.Aside -> "aside:${entry.id}"
    is AgentTimelineEntry.Error -> "error:${entry.id}"
    is AgentTimelineEntry.TurnBoundary -> "turn:${entry.id}"
}

@Composable
private fun TimelineEntry(
    entry: AgentTimelineEntry,
    session: AgentSession,
    approvalsInFlight: Set<String>,
    jobsInFlight: Set<String>,
    jobsRefreshing: Boolean,
    onApproval: (String, ApprovalDecision) -> Unit,
    onUserInput: (String, Map<String, List<String>>) -> Unit,
    onForm: (String, Map<String, AgentFormValue>) -> Unit,
    onCancelForm: (String) -> Unit,
    onCopy: (String) -> Unit,
    onCommand: (String) -> Unit,
    onCancelJob: (String) -> Unit,
    onOpenSubagent: (AgentBackgroundJob) -> Unit,
) {
    when (entry) {
        is AgentTimelineEntry.UserMessage -> UserMessageCard(entry)
        is AgentTimelineEntry.AssistantMessage -> AssistantMessageCard(entry, onCopy)
        is AgentTimelineEntry.ReasoningMessage -> ReasoningMessageCard(entry, onCopy)
        is AgentTimelineEntry.ToolCall -> ToolCallCard(entry, onCopy)
        is AgentTimelineEntry.Diff -> DiffCard(entry, onCopy)
        is AgentTimelineEntry.Approval -> ApprovalCard(
            entry = entry,
            live = session.isLive &&
                session.status != AgentSessionStatus.CONNECTING,
            inFlight = entry.id in approvalsInFlight,
            onDecision = onApproval,
            onUserInput = onUserInput,
            onForm = onForm,
            onCancelForm = onCancelForm,
        )
        is AgentTimelineEntry.Notice -> NoticeRow(entry)
        is AgentTimelineEntry.ModelChoices -> ModelChoicesCard(
            entry = entry,
            live = session.isLive &&
                session.status != AgentSessionStatus.CONNECTING,
            liveModel = session.model,
            onPick = onCommand,
        )
        is AgentTimelineEntry.Aside -> AsideCard(entry, onCopy)
        is AgentTimelineEntry.BackgroundJobs -> BackgroundJobsCard(
            entry = entry,
            live = session.isLive &&
                session.status != AgentSessionStatus.CONNECTING,
            inFlight = jobsInFlight,
            refreshing = jobsRefreshing,
            onCommand = onCommand,
            onCancelJob = onCancelJob,
            onOpenSubagent = onOpenSubagent,
        )
        is AgentTimelineEntry.Error -> ErrorRow(entry)
        is AgentTimelineEntry.TurnBoundary -> TurnBoundaryRow(entry)
    }
}

/**
 * A `/btw` side answer. It is drawn apart from the exchange on purpose: the
 * harness answered from the session's context and neither the question nor the
 * answer became part of it, so a normal assistant card would claim a turn that
 * never happened.
 */
@Composable
private fun AsideCard(
    entry: AgentTimelineEntry.Aside,
    onCopy: (String) -> Unit,
) {
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    Icons.Outlined.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = stringResource(R.string.agent_aside_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = entry.question,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SelectionContainer {
                MarkdownContent(
                    text = entry.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            if (entry.text.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                CopyButton(text = entry.text, onCopy = onCopy)
            }
        }
    }
}

/**
 * The session's background work: shells, subagents and code-mode jobs the harness
 * keeps running after the turn that started them. The row is a snapshot of what
 * the server reported, so it refreshes in place instead of stacking copies, and
 * it can only be acted on while the transport is live.
 */
@Composable
private fun BackgroundJobsCard(
    entry: AgentTimelineEntry.BackgroundJobs,
    live: Boolean,
    inFlight: Set<String>,
    refreshing: Boolean,
    onCommand: (String) -> Unit,
    onCancelJob: (String) -> Unit,
    onOpenSubagent: (AgentBackgroundJob) -> Unit,
) {
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    Icons.Outlined.CloudQueue,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.agent_jobs_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = { onCommand("/jobs") },
                    // The request has no visible answer until the server replies, so
                    // the button carries the wait: an enabled button that does nothing
                    // for two seconds reads as a dead control, and repeated taps pay for
                    // repeated reads of the same list.
                    enabled = live && !refreshing,
                ) {
                    if (refreshing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Icon(
                            Icons.Outlined.Refresh,
                            contentDescription = stringResource(R.string.agent_jobs_refresh),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (entry.jobs.isEmpty()) {
                Text(
                    text = stringResource(R.string.agent_jobs_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                // The harness caps this list at MAX_BACKGROUND_JOBS, and a row per job
                // inside a single LazyColumn item would otherwise make the transcript one
                // enormous row: the auto-scroll to the last item lands inside it and the
                // rest of the conversation goes off screen. The list gets its own bounded,
                // scrollable height instead.
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    entry.jobs.forEach { job ->
                        // The command or agent is what tells two running jobs apart;
                        // without it the rows are indistinguishable - to the eye and to
                        // TalkBack, which would otherwise read "Cancel, Cancel, Cancel".
                        val detail = job.title ?: job.detail
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = buildString {
                                        append(stringResource(job.kindLabelRes))
                                        append(" · ")
                                        append(stringResource(job.statusLabelRes))
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                if (!detail.isNullOrBlank()) {
                                    Text(
                                        text = detail,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (job.isRunning && live && job.cancellable) {
                                // Read outside the semantics lambda: stringResource is a
                                // @Composable call and the modifier's lambda is not one.
                                val cancelDescription = stringResource(
                                    R.string.agent_job_cancel_desc,
                                    detail?.take(60) ?: stringResource(job.kindLabelRes),
                                )
                                TextButton(
                                    onClick = { onCancelJob(job.id) },
                                    enabled = job.id !in inFlight,
                                    modifier = Modifier.semantics {
                                        contentDescription = cancelDescription
                                    },
                                ) {
                                    Text(stringResource(R.string.action_cancel))
                                }
                            }
                            if (job.opensChildSession) {
                                // The child session is a conversation of its own:
                                // open it rather than showing its text merged into
                                // this one, where it would read as the parent's.
                                OutlinedButton(
                                    onClick = { onOpenSubagent(job) },
                                ) {
                                    Text(stringResource(R.string.agent_open_subagent))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UserMessageCard(entry: AgentTimelineEntry.UserMessage) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        SelectionContainer {
            Text(
                text = entry.text,
                modifier = Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

@Composable
private fun AssistantMessageCard(
    entry: AgentTimelineEntry.AssistantMessage,
    onCopy: (String) -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            MarkdownContent(
                text = entry.text,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (entry.streaming) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.agent_streaming),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (entry.text.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                CopyButton(text = entry.text, onCopy = onCopy)
            }
        }
    }
}

/**
 * A `/models` catalogue the user answers by tapping. A row sends the same
 * `/model <id>` line the composer would, so there is exactly one path that
 * changes the model and it is the path the slash registry already validates.
 */
@Composable
private fun ModelChoicesCard(
    entry: AgentTimelineEntry.ModelChoices,
    live: Boolean,
    liveModel: String?,
    onPick: (String) -> Unit,
) {
    // The catalogue is a snapshot, but the selection is not: `/model` persists the
    // choice on the session, so the check mark follows the live model and moves
    // when the user taps another row.
    val currentId = liveModel.takeIf { model -> entry.models.any { it.id == model } }
        ?: entry.current
    var query by rememberSaveable(entry.id) { mutableStateOf("") }
    val visible = remember(entry.models, query) {
        val needle = query.trim()
        if (needle.isEmpty()) {
            entry.models
        } else {
            entry.models.filter { model ->
                model.id.contains(needle, ignoreCase = true) ||
                    model.label?.contains(needle, ignoreCase = true) == true
            }
        }
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Outlined.Tune,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.agent_models_title),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = stringResource(R.string.agent_models_count, entry.models.size),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(
                    if (live) R.string.agent_models_hint else R.string.agent_models_offline,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (entry.models.size > 6) {
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.agent_models_filter)) },
                    singleLine = true,
                    shape = MaterialTheme.shapes.medium,
                )
            }
            Spacer(Modifier.height(6.dp))
            // The transcript is already a LazyColumn, and a second lazy list inside
            // one of its items steals scroll gestures, so this is a plain bounded
            // column. The catalogue is capped, so it stays cheap.
            Column(
                modifier = Modifier
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                visible.forEach { model ->
                    ModelChoiceRow(
                        model = model,
                        isCurrent = model.id == currentId,
                        enabled = live,
                        onPick = { onPick("/model ${model.id}") },
                    )
                }
                if (visible.isEmpty()) {
                    Text(
                        text = stringResource(R.string.agent_models_none),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** One tappable row of a `/models` picker. */
@Composable
private fun ModelChoiceRow(
    model: AgentModelChoice,
    isCurrent: Boolean,
    enabled: Boolean,
    onPick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(enabled = enabled, onClick = onPick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (model.label.isNullOrBlank()) {
                    // The id is a machine value kept verbatim for the command; the
                    // copy shown here crosses the sanitizer like any remote text.
                    AgentSanitizer.clean(model.id, 200)
                } else {
                    "${AgentSanitizer.clean(model.id, 200)} \u2014 ${model.label}"
                },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                modifier = Modifier.weight(1f),
            )
            if (isCurrent) {
                Icon(
                    Icons.Outlined.CheckCircle,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.agent_models_current),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        model.description?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ReasoningMessageCard(
    entry: AgentTimelineEntry.ReasoningMessage,
    onCopy: (String) -> Unit,
) {
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Outlined.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.agent_reasoning),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (entry.streaming) {
                    Text(
                        text = stringResource(R.string.agent_streaming),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = { expanded = !expanded }) {
                    Icon(
                        if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        contentDescription = stringResource(
                            if (expanded) R.string.agent_show_less else R.string.agent_show_more
                        ),
                    )
                }
            }
            if (expanded) {
                Spacer(Modifier.height(8.dp))
                SelectionContainer {
                    Text(
                        text = entry.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(6.dp))
                CopyButton(text = entry.text, onCopy = onCopy)
            }
        }
    }
}

@Composable
private fun ToolCallCard(
    entry: AgentTimelineEntry.ToolCall,
    onCopy: (String) -> Unit,
) {
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    val failed = entry.status.contains("fail", ignoreCase = true) ||
        entry.status.contains("declin", ignoreCase = true) ||
        entry.status.contains("error", ignoreCase = true)
    val done = !failed && (
        entry.status.contains("complete", ignoreCase = true) ||
            entry.status.contains("done", ignoreCase = true) ||
            entry.status.contains("success", ignoreCase = true) ||
            entry.status.contains("succeed", ignoreCase = true)
        )
    val statusColor = when {
        failed -> MaterialTheme.colorScheme.error
        done -> statusColors().active
        else -> statusColors().connecting
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Outlined.SmartToy,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entry.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = when {
                            failed -> stringResource(R.string.agent_tool_failed)
                            done -> stringResource(R.string.agent_tool_done)
                            else -> stringResource(R.string.agent_tool_running)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor,
                    )
                }
                entry.exitCode?.let {
                    Text(
                        text = stringResource(R.string.agent_exit_code, it),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(8.dp))
                }
                IconButton(onClick = { expanded = !expanded }) {
                    Icon(
                        if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        contentDescription = stringResource(
                            if (expanded) R.string.agent_hide_details else R.string.agent_show_details
                        ),
                    )
                }
            }
            if (expanded) {
                entry.input?.takeIf { it.isNotBlank() }?.let { input ->
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = stringResource(R.string.agent_tool_input),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    SelectionContainer {
                        Text(
                            text = input,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                        )
                    }
                    CopyButton(text = input, onCopy = onCopy)
                }
                entry.output?.takeIf { it.isNotBlank() }?.let { output ->
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = stringResource(R.string.agent_tool_output),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    SelectionContainer {
                        Text(
                            text = output,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                        )
                    }
                    CopyButton(text = output, onCopy = onCopy)
                }
                if (entry.input.isNullOrBlank() && entry.output.isNullOrBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.agent_no_output),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun DiffCard(
    entry: AgentTimelineEntry.Diff,
    onCopy: (String) -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = entry.path ?: stringResource(R.string.agent_diff),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))
            SelectionContainer {
                Text(
                    text = entry.patch,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                )
            }
            Spacer(Modifier.height(6.dp))
            CopyButton(text = entry.patch, onCopy = onCopy)
        }
    }
}

@Composable
private fun ApprovalCard(
    entry: AgentTimelineEntry.Approval,
    live: Boolean,
    inFlight: Boolean,
    onDecision: (String, ApprovalDecision) -> Unit,
    onUserInput: (String, Map<String, List<String>>) -> Unit,
    onForm: (String, Map<String, AgentFormValue>) -> Unit,
    onCancelForm: (String) -> Unit,
) {
    val approval = entry.approval
    val pending = !entry.resolved
    val container = if (pending) {
        MaterialTheme.colorScheme.tertiaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val onContainer = if (pending) {
        MaterialTheme.colorScheme.onTertiaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = container),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (pending) Icons.Outlined.WarningAmber else Icons.Outlined.CheckCircle,
                    contentDescription = null,
                    tint = if (pending) onContainer else statusColors().active,
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = approval.title.ifBlank {
                            when (approval.kind) {
                                AgentApprovalKind.USER_INPUT ->
                                    stringResource(R.string.agent_question_title)
                                AgentApprovalKind.FORM ->
                                    approval.form?.title?.takeIf { it.isNotBlank() }
                                        ?: stringResource(R.string.agent_form_title)
                                AgentApprovalKind.PERMISSION ->
                                    approval.toolName?.let {
                                        stringResource(R.string.agent_approval_tool_wants, it)
                                    } ?: stringResource(R.string.agent_approval_required)
                            }
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = onContainer,
                    )
                    if (pending) {
                        Text(
                            text = stringResource(R.string.agent_approval_pending),
                            style = MaterialTheme.typography.labelSmall,
                            color = onContainer.copy(alpha = Emphasis.MEDIUM_ALPHA),
                        )
                    }
                }
            }
            approval.toolName?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelMedium,
                    color = onContainer,
                )
            }
            approval.description?.takeIf { it.isNotBlank() }?.let { description ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.agent_approval_description),
                    style = MaterialTheme.typography.labelSmall,
                    color = onContainer.copy(alpha = Emphasis.MEDIUM_ALPHA),
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = onContainer,
                )
            }
            approval.command?.takeIf { it.isNotBlank() }?.let { command ->
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.agent_approval_command),
                    style = MaterialTheme.typography.labelSmall,
                    color = onContainer.copy(alpha = Emphasis.MEDIUM_ALPHA),
                )
                Spacer(Modifier.height(4.dp))
                SelectionContainer {
                    Text(
                        text = command,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = onContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                    )
                }
            }
            approval.input?.takeIf { it.isNotBlank() }?.let { input ->
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.agent_approval_input),
                    style = MaterialTheme.typography.labelSmall,
                    color = onContainer.copy(alpha = Emphasis.MEDIUM_ALPHA),
                )
                Spacer(Modifier.height(4.dp))
                SelectionContainer {
                    Text(
                        text = input,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = onContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                    )
                }
            }
            if (approval.suggestions.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.agent_approval_suggestions),
                    style = MaterialTheme.typography.labelSmall,
                    color = onContainer.copy(alpha = Emphasis.MEDIUM_ALPHA),
                )
                approval.suggestions.forEach { suggestion ->
                    Text(
                        text = "• $suggestion",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = onContainer,
                    )
                }
            }
            if (pending) {
                Spacer(Modifier.height(14.dp))
                if (!live) {
                    Text(
                        text = stringResource(R.string.agent_error_no_live),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else if (approval.kind == AgentApprovalKind.USER_INPUT) {
                    UserInputAnswerForm(
                        approval = approval,
                        entryId = entry.id,
                        inFlight = inFlight,
                        onUserInput = onUserInput,
                        onContainer = onContainer,
                    )
                } else if (approval.kind == AgentApprovalKind.FORM) {
                    FormAnswerForm(
                        approval = approval,
                        entryId = entry.id,
                        inFlight = inFlight,
                        onForm = onForm,
                        onCancelForm = onCancelForm,
                        onContainer = onContainer,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = { onDecision(entry.id, ApprovalDecision.ALLOW_ONCE) },
                            enabled = !inFlight,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.agent_approval_allow_once))
                        }
                        if (approval.allowSession) {
                            OutlinedButton(
                                onClick = { onDecision(entry.id, ApprovalDecision.ALLOW_SESSION) },
                                enabled = !inFlight,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.agent_approval_allow_session))
                            }
                        }
                        TextButton(
                            onClick = { onDecision(entry.id, ApprovalDecision.DENY) },
                            enabled = !inFlight,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(R.string.agent_approval_deny),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (inFlight) {
                            ApprovalProgress(onContainer)
                        }
                    }
                }
            } else {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = entry.decision?.let {
                        when (it) {
                            ApprovalDecision.ALLOW_ONCE ->
                                stringResource(R.string.agent_approval_allow_once)
                            ApprovalDecision.ALLOW_SESSION ->
                                stringResource(R.string.agent_approval_allow_session)
                            ApprovalDecision.DENY -> stringResource(R.string.agent_approval_deny)
                        }
                    } ?: when {
                        approval.kind == AgentApprovalKind.USER_INPUT && entry.resolvedByUser ->
                            stringResource(R.string.agent_question_answered)
                        approval.kind == AgentApprovalKind.FORM && entry.cancelledByUser ->
                            stringResource(R.string.agent_form_cancelled)
                        approval.kind == AgentApprovalKind.FORM && entry.resolvedByUser ->
                            stringResource(R.string.agent_form_answered)
                        !entry.resolvedByUser -> stringResource(R.string.agent_approval_cleared)
                        else -> stringResource(R.string.agent_approval_resolved)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = onContainer,
                )
            }
        }
    }
}

@Composable
private fun UserInputAnswerForm(
    approval: com.sangiorgisrl.screenlink.agent.AgentApproval,
    entryId: String,
    inFlight: Boolean,
    onUserInput: (String, Map<String, List<String>>) -> Unit,
    onContainer: Color,
) {
    val persistAnswers = approval.questions.none { it.isSecret }
    var selectedOptions by rememberSelectedOptions("$entryId-options", persistAnswers)
    var freeText by rememberAnswerMap("$entryId-text", persistAnswers)
    val answers = approval.questions.mapNotNull { question ->
        val selected = selectedOptions[question.id].orEmpty()
        val typed = freeText[question.id]?.trim().orEmpty()
        val values = if (question.multiSelect) {
            (selected + typed.takeIf { it.isNotBlank() }.orEmpty())
                .filter { it.isNotBlank() }
                .distinct()
        } else {
            listOfNotNull(typed.takeIf { it.isNotBlank() } ?: selected.firstOrNull())
        }
        if (values.isEmpty()) null else question.id to values
    }.toMap()
    val complete = approval.questions.isNotEmpty() && answers.size == approval.questions.size

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (approval.questions.isEmpty()) {
            Text(
                text = stringResource(R.string.agent_question_unsupported),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
        approval.questions.forEach { question ->
            Text(
                text = question.header.ifBlank {
                    stringResource(R.string.agent_question_header)
                },
                style = MaterialTheme.typography.labelMedium,
                color = onContainer.copy(alpha = Emphasis.MEDIUM_ALPHA),
            )
            Text(
                text = question.question.ifBlank {
                    stringResource(R.string.agent_question_title)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = onContainer,
            )
            question.options.forEach { option ->
                val current = selectedOptions[question.id].orEmpty()
                FilterChip(
                    selected = option.label in current,
                    onClick = {
                        if (question.multiSelect) {
                            selectedOptions = selectedOptions + (question.id to
                                if (option.label in current) current - option.label
                                else current + option.label)
                        } else {
                            selectedOptions = selectedOptions + (question.id to listOf(option.label))
                            freeText = freeText - question.id
                        }
                    },
                    enabled = !inFlight,
                    modifier = Modifier.fillMaxWidth(),
                    label = {
                        Column {
                            Text(option.label)
                            option.description?.takeIf { it.isNotBlank() }?.let {
                                Text(
                                    text = it,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = onContainer.copy(alpha = Emphasis.MEDIUM_ALPHA),
                                )
                            }
                        }
                    },
                )
            }
            if (question.options.isEmpty() || question.isOther) {
                OutlinedTextField(
                    value = freeText[question.id].orEmpty(),
                    onValueChange = { value ->
                        freeText = freeText + (question.id to value)
                        if (!question.multiSelect) selectedOptions = selectedOptions - question.id
                    },
                    enabled = !inFlight,
                    modifier = Modifier.fillMaxWidth(),
                    label = {
                        Text(
                            stringResource(
                                if (question.isOther) {
                                    R.string.agent_question_other
                                } else {
                                    R.string.agent_question_answer
                                }
                            )
                        )
                    },
                    singleLine = true,
                    visualTransformation = if (question.isSecret) {
                        PasswordVisualTransformation()
                    } else {
                        VisualTransformation.None
                    },
                )
            }
        }
        if (approval.questions.isNotEmpty() && !complete) {
            Text(
                text = stringResource(R.string.agent_question_required),
                style = MaterialTheme.typography.bodySmall,
                color = onContainer.copy(alpha = Emphasis.MEDIUM_ALPHA),
            )
        }
        if (approval.questions.isNotEmpty()) {
            FilledTonalButton(
                onClick = { onUserInput(entryId, answers) },
                enabled = complete && !inFlight,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.agent_question_send))
            }
        }
        if (inFlight) {
            ApprovalProgress(onContainer)
        }
    }
}

@Composable
private fun FormAnswerForm(
    approval: AgentApproval,
    entryId: String,
    inFlight: Boolean,
    onForm: (String, Map<String, AgentFormValue>) -> Unit,
    onCancelForm: (String) -> Unit,
    onContainer: Color,
) {
    val form = approval.form
    if (form == null || form.fields.isEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = stringResource(R.string.agent_form_unsupported),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            OutlinedButton(
                onClick = { onCancelForm(entryId) },
                enabled = !inFlight,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.agent_form_cancel))
            }
            if (inFlight) ApprovalProgress(onContainer)
        }
        return
    }

    // OpenCode forms carry no secret marker. Keep free-text/number answers out
    // of saved instance state so a credential cannot be written to disk;
    // choice-only forms can still survive rotation.
    val persistAnswers = form.fields.none { field ->
        field.type == AgentFormFieldType.NUMBER ||
            field.type == AgentFormFieldType.INTEGER ||
            (field.type == AgentFormFieldType.STRING &&
                (field.options.isEmpty() || field.custom)) ||
            (field.type == AgentFormFieldType.MULTISELECT && field.custom)
    }
    val defaults = remember(form.id) { AgentFormValidation.initialAnswers(form) }
    var textValues by rememberAnswerMap(
        "$entryId-form-text",
        persistAnswers,
        remember(form.id) { initialFormText(form, defaults) },
    )
    var selectedOptions by rememberSelectedOptions(
        "$entryId-form-options",
        persistAnswers,
        remember(form.id) { initialFormSelections(form, defaults) },
    )
    // Booleans and "link opened" flags carry no free text, so they are safe to
    // keep across rotation even when the form also has a credential-like field.
    var booleans by rememberBooleanMap(
        key = "$entryId-form-booleans",
        persist = true,
        initial = remember(form.id) { initialFormBooleans(form, defaults) },
    )
    var openedLinks by rememberBooleanMap(key = "$entryId-form-links", persist = true)
    var linkError by remember { mutableStateOf<String?>(null) }
    var copiedLink by remember { mutableStateOf<String?>(null) }
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)

    val answers = formAnswers(form, textValues, selectedOptions, booleans)
    val active = AgentFormValidation.activeFields(form, answers)
    val activeKeys = active.map { it.key }.toSet()
    val visible = AgentFormValidation.visibleFields(form, answers)
    val complete = AgentFormValidation.completeAnswers(form, answers)
    val parseErrors = formParseErrors(form, textValues).filterKeys { it in activeKeys }
    val fieldErrors = buildMap {
        for (field in visible) {
            if (parseErrors.containsKey(field.key)) {
                put(field.key, parseErrors.getValue(field.key))
                continue
            }
            AgentFormValidation.errorFor(field, complete)?.let { put(field.key, it) }
        }
    }
    val ready = parseErrors.isEmpty() &&
        fieldErrors.isEmpty() &&
        AgentFormValidation.validate(form, complete) == null

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // The approval card already renders `approval.description`, which is
        // the form message for OpenCode. Only render it here when a restored
        // event did not carry the description.
        form.message?.takeIf { it.isNotBlank() && it != approval.description }?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = onContainer,
            )
        }
        visible.forEach { field ->
            when (field.type) {
                AgentFormFieldType.STRING -> {
                    FormFieldHeader(field, onContainer)
                    if (field.options.isNotEmpty()) {
                        field.options.forEach { option ->
                            FilterChip(
                                selected = selectedOptions[field.key]
                                    ?.firstOrNull() == option.value,
                                onClick = {
                                    selectedOptions = selectedOptions +
                                        (field.key to listOf(option.value))
                                    textValues = textValues - field.key
                                },
                                enabled = !inFlight,
                                modifier = Modifier.fillMaxWidth(),
                                label = {
                                    Column {
                                        Text(option.label)
                                        option.description?.takeIf { it.isNotBlank() }?.let {
                                            Text(
                                                text = it,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = onContainer.copy(
                                                    alpha = Emphasis.MEDIUM_ALPHA
                                                ),
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    }
                    if (field.options.isEmpty() || field.custom) {
                        OutlinedTextField(
                            value = textValues[field.key].orEmpty(),
                            onValueChange = { value ->
                                textValues = textValues + (field.key to value)
                                if (field.options.isNotEmpty()) {
                                    selectedOptions = selectedOptions - field.key
                                }
                            },
                            enabled = !inFlight,
                            modifier = Modifier.fillMaxWidth(),
                            label = {
                                Text(
                                    stringResource(
                                        if (field.options.isEmpty()) {
                                            R.string.agent_question_answer
                                        } else {
                                            R.string.agent_form_custom
                                        }
                                    )
                                )
                            },
                            placeholder = field.placeholder?.let { hint ->
                                { Text(hint) }
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        )
                    }
                }

                AgentFormFieldType.NUMBER,
                AgentFormFieldType.INTEGER -> {
                    FormFieldHeader(field, onContainer)
                    OutlinedTextField(
                        value = textValues[field.key].orEmpty(),
                        onValueChange = { value ->
                            textValues = textValues + (field.key to value)
                        },
                        enabled = !inFlight,
                        modifier = Modifier.fillMaxWidth(),
                        label = {
                            Text(
                                stringResource(
                                    if (field.type == AgentFormFieldType.INTEGER) {
                                        R.string.agent_form_integer
                                    } else {
                                        R.string.agent_form_number
                                    }
                                )
                            )
                        },
                        placeholder = field.placeholder?.let { hint ->
                            { Text(hint) }
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = if (field.type == AgentFormFieldType.INTEGER) {
                                KeyboardType.Number
                            } else {
                                KeyboardType.Decimal
                            },
                            imeAction = ImeAction.Next,
                        ),
                    )
                }

                AgentFormFieldType.BOOLEAN -> {
                    FormFieldHeader(field, onContainer)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = booleans[field.key] == true,
                            onClick = { booleans = booleans + (field.key to true) },
                            enabled = !inFlight,
                            label = { Text(stringResource(R.string.agent_form_boolean_yes)) },
                        )
                        FilterChip(
                            selected = booleans[field.key] == false,
                            onClick = { booleans = booleans + (field.key to false) },
                            enabled = !inFlight,
                            label = { Text(stringResource(R.string.agent_form_boolean_no)) },
                        )
                    }
                }

                AgentFormFieldType.MULTISELECT -> {
                    FormFieldHeader(field, onContainer)
                    val current = selectedOptions[field.key].orEmpty()
                    field.options.forEach { option ->
                        FilterChip(
                            selected = option.value in current,
                            onClick = {
                                val next = if (option.value in current) {
                                    current - option.value
                                } else {
                                    current + option.value
                                }
                                selectedOptions = selectedOptions + (field.key to next)
                            },
                            enabled = !inFlight,
                            modifier = Modifier.fillMaxWidth(),
                            label = {
                                Column {
                                    Text(option.label)
                                    option.description?.takeIf { it.isNotBlank() }?.let {
                                        Text(
                                            text = it,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = onContainer.copy(
                                                alpha = Emphasis.MEDIUM_ALPHA
                                            ),
                                        )
                                    }
                                }
                            },
                        )
                    }
                    if (field.custom) {
                        val allowed = field.options.map { it.value }.toSet()
                        OutlinedTextField(
                            value = textValues[field.key].orEmpty(),
                            onValueChange = { value ->
                                textValues = textValues + (field.key to value)
                                val base = current.filter { it in allowed }
                                val next = if (value.isBlank()) {
                                    base
                                } else {
                                    (base + value).distinct()
                                }
                                selectedOptions = selectedOptions + (field.key to next)
                            },
                            enabled = !inFlight,
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.agent_form_custom_multiselect)) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        )
                    }
                }

                AgentFormFieldType.EXTERNAL -> {
                    FormFieldHeader(field, onContainer)
                    val url = field.url.orEmpty()
                    Text(
                        text = url,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace
                        ),
                        color = onContainer,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = stringResource(R.string.agent_form_external_help),
                        style = MaterialTheme.typography.bodySmall,
                        color = onContainer.copy(alpha = Emphasis.MEDIUM_ALPHA),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                linkError = null
                                copiedLink = null
                                runCatching { uriHandler.openUri(url) }
                                    .onSuccess {
                                        openedLinks = openedLinks + (field.key to true)
                                    }
                                    .onFailure {
                                        linkError = field.key
                                    }
                            },
                            enabled = !inFlight &&
                                AgentFormValidation.isSafeExternalUrl(url),
                        ) {
                            Text(stringResource(R.string.agent_form_open_link))
                        }
                        TextButton(
                            onClick = {
                                linkError = null
                                clipboard?.setPrimaryClip(
                                    ClipData.newPlainText("ScreenLink", url)
                                )
                                openedLinks = openedLinks + (field.key to true)
                                copiedLink = field.key
                            },
                            enabled = !inFlight && url.isNotBlank(),
                        ) {
                            Text(stringResource(R.string.agent_form_copy_link))
                        }
                    }
                    if (linkError == field.key) {
                        Text(
                            text = stringResource(R.string.agent_form_link_unavailable),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else if (copiedLink == field.key) {
                        Text(
                            text = stringResource(R.string.agent_form_link_copied),
                            style = MaterialTheme.typography.bodySmall,
                            color = onContainer.copy(alpha = Emphasis.MEDIUM_ALPHA),
                        )
                    }
                    FilterChip(
                        selected = booleans[field.key] == true,
                        onClick = { booleans = booleans + (field.key to true) },
                        enabled = !inFlight &&
                            (openedLinks[field.key] == true || booleans[field.key] == true),
                        label = { Text(stringResource(R.string.agent_form_external_confirm)) },
                    )
                }
            }
            fieldErrors[field.key]?.let { error ->
                Text(
                    text = stringResource(error.textRes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        if (fieldErrors.isNotEmpty()) {
            Text(
                text = stringResource(R.string.agent_form_required_hint),
                style = MaterialTheme.typography.bodySmall,
                color = onContainer.copy(alpha = Emphasis.MEDIUM_ALPHA),
            )
        }
        if (inFlight) ApprovalProgress(onContainer)
        FilledTonalButton(
            onClick = { onForm(entryId, complete) },
            enabled = ready && !inFlight,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.agent_form_submit))
        }
        OutlinedButton(
            onClick = { onCancelForm(entryId) },
            enabled = !inFlight,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.agent_form_cancel))
        }
    }
}

@Composable
private fun FormFieldHeader(field: AgentFormField, onContainer: Color) {
    Text(
        text = field.title.ifBlank { field.key },
        style = MaterialTheme.typography.labelMedium,
        color = onContainer.copy(alpha = Emphasis.MEDIUM_ALPHA),
    )
    field.description?.takeIf { it.isNotBlank() }?.let { description ->
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = onContainer,
        )
    }
}

@Composable
private fun ApprovalProgress(onContainer: Color) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(18.dp),
            strokeWidth = 2.dp,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.agent_approval_pending),
            style = MaterialTheme.typography.labelSmall,
            color = onContainer,
        )
    }
}

@Composable
private fun NoticeRow(entry: AgentTimelineEntry.Notice) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Outlined.Info,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = entry.kind?.let { kind ->
                stringResource(kind.textRes, entry.arg1.orEmpty(), entry.arg2.orEmpty())
            } ?: entry.text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ErrorRow(entry: AgentTimelineEntry.Error) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                Icons.Outlined.ErrorOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
            )
            Spacer(Modifier.width(10.dp))
            SelectionContainer {
                Text(
                    text = entry.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

@Composable
private fun TurnBoundaryRow(entry: AgentTimelineEntry.TurnBoundary) {
    Column(modifier = Modifier.fillMaxWidth()) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = when {
                    entry.status == "completed" || entry.status == "success" ||
                        entry.status == "succeeded" -> stringResource(R.string.agent_turn_done)
                    entry.status == "idle" -> stringResource(R.string.agent_turn_idle)
                    entry.status == "interrupted" -> stringResource(R.string.agent_turn_interrupted)
                    entry.status.contains("fail", ignoreCase = true) ||
                        entry.status.contains("error", ignoreCase = true) ->
                        stringResource(R.string.agent_turn_failed)
                    else -> stringResource(R.string.agent_turn_status, entry.status)
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            entry.usage?.let { usage ->
                val input = usage.inputTokens
                val output = usage.outputTokens
                // The exact speed of the turn, once the harness has reported its
                // own token counts over the window the model was writing. The
                // numerator is every token the turn generated - the answer and,
                // when the harness reports it apart, the reasoning - because the
                // window spans the answer rows and the reasoning rows alike.
                // Dividing answer-only tokens by a window that also covers
                // thinking would report every thinking turn as slower than it was.
                val rate = AgentThroughput.exact(usage.generationTokens, entry.generationMs)
                val head = if (input != null && output != null) {
                    stringResource(R.string.agent_usage, input, output)
                } else if (usage.costUsd != null) {
                    "\$${String.format(Locale.US, "%.4f", usage.costUsd)}"
                } else {
                    null
                }
                val text = listOfNotNull(
                    head,
                    rate?.let { stringResource(R.string.agent_turn_rate, it) },
                    // The context this turn left the model holding, against
                    // the window the harness reported for it. Null whenever
                    // either number is missing, so no estimate is ever shown.
                    usage.contextTokens?.let { ctx ->
                        usage.contextWindow?.let { window ->
                            stringResource(
                                R.string.agent_turn_context,
                                AgentTokenFormat.count(ctx),
                                AgentTokenFormat.count(window),
                                AgentTokenFormat.percent(ctx, window),
                            )
                        }
                    },
                ).joinToString(" \u00b7 ")
                if (text.isNotBlank()) {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * The live tokens-per-second of the turn that is streaming, refreshed about once
 * a second. It is an estimate (see [AgentThroughput]): a streaming turn only ever
 * sends characters, so the number is a reading of how fast the answer is coming,
 * not a token count. Returns null until there is a window worth averaging.
 */
@Composable
private fun streamingRate(timeline: AgentTimeline): Long? {
    val startedAt = timeline.turnContentStartedAt ?: return null
    var now by remember(startedAt) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(startedAt) {
        while (true) {
            delay(1_000L)
            now = System.currentTimeMillis()
        }
    }
    return AgentThroughput.estimate(timeline.streamingChars, now - startedAt)
}

@Composable
private fun CopyButton(text: String, onCopy: (String) -> Unit) {
    TextButton(onClick = { onCopy(text) }) {
        Icon(
            Icons.Outlined.ContentCopy,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(stringResource(R.string.agent_copy))
    }
}

/**
 * One of the two floating quick scroll buttons over the transcript. Tonal and
 * round, and visibly dimmed when the transcript cannot move that way, so the
 * control never promises a scroll it cannot perform.
 */
@Composable
private fun QuickScrollButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    FilledIconButton(
        onClick = onClick,
        enabled = enabled,
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Icon(icon, contentDescription = contentDescription)
    }
}

/**
 * Index of the most recent user message strictly above [from], or null when no
 * user message sits above it. The up button jumps there — or to the transcript
 * top when this returns null.
 */
private fun previousUserMessageIndex(
    entries: List<AgentTimelineEntry>,
    from: Int,
): Int? = entries.indices.lastOrNull {
    it < from && entries[it] is AgentTimelineEntry.UserMessage
}

/**
 * Index of the next user message strictly below [from], or null when the
 * transcript ends before another one. The down button jumps there — or to the
 * transcript bottom when this returns null.
 */
private fun nextUserMessageIndex(
    entries: List<AgentTimelineEntry>,
    from: Int,
): Int? = entries.indices.firstOrNull {
    it > from && entries[it] is AgentTimelineEntry.UserMessage
}

/**
 * Hands a rendered transcript to the share sheet. Small transcripts ride as
 * inline text, which is paste-friendly; anything past the Binder transaction's
 * comfort limit is staged as a plain-text file and shared through the
 * FileProvider, so a transcript with heavy tool evidence is never silently
 * dropped. Throws when the share sheet cannot be launched; the caller decides
 * how to surface that.
 */
private fun shareTranscript(
    context: Context,
    session: AgentSession,
    text: String,
    chooserTitle: String,
) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, session.title)
        if (text.toByteArray(Charsets.UTF_8).size <= SHARE_INLINE_TEXT_LIMIT_BYTES) {
            putExtra(Intent.EXTRA_TEXT, text)
        } else {
            putExtra(Intent.EXTRA_STREAM, stageTranscriptFile(context, session, text))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    context.startActivity(Intent.createChooser(intent, chooserTitle))
}

/** Writes the transcript to the app cache and returns a FileProvider Uri for it. */
private fun stageTranscriptFile(context: Context, session: AgentSession, text: String): Uri {
    val dir = File(context.cacheDir, "transcripts")
    // The cache is not a source of truth and may be evicted at any time, so a
    // fresh, empty directory per share keeps at most one transcript staged.
    dir.deleteRecursively()
    dir.mkdirs()
    val slug = session.title.lowercase()
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')
        .take(40)
    val file = File(dir, if (slug.isEmpty()) "transcript.txt" else "transcript-$slug.txt")
    file.writeText(text)
    return FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        file,
    )
}

@Composable
private fun Composer(
    prompt: String,
    onPrompt: (String) -> Unit,
    sending: Boolean,
    live: Boolean,
    connecting: Boolean,
    harness: AgentHarness,
    unavailableCommands: Set<String>,
    readOnly: Boolean = false,
    onSend: () -> Unit,
    onReconnect: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 12.dp),
    ) {
        if (readOnly) {
            // A Claude sub-agent exists only as a recorded transcript: there
            // is no process to prompt, so the composer is replaced by the
            // fact, not by a disabled input pretending it can send.
            Text(
                text = stringResource(R.string.agent_readonly_notice),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!live && !connecting) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onReconnect,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.agent_reconnect))
                }
            }
            return@Column
        }
        if (connecting) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = stringResource(R.string.agent_status_connecting),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.agent_error_connecting),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (!live) {
            OutlinedButton(
                onClick = onReconnect,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Outlined.Refresh, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.agent_reconnect))
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.agent_error_no_live),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            // Slash-command autocomplete: while the user is typing a command
            // token, offer the commands this harness actually supports, minus the
            // ones this server has already refused for want of a route.
            val suggestions = remember(prompt, harness, unavailableCommands) {
                SlashCommands.autocomplete(harness, prompt, unavailableCommands)
            }
            if (suggestions.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 168.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        suggestions.forEach { command ->
                            SlashCommandSuggestion(
                                command = command,
                                onPick = {
                                    onPrompt("/${command.name}" + if (command.takesArgs) " " else "")
                                },
                            )
                        }
                    }
                    // Only when the list cannot all fit: it says why the list is
                    // scrollable, and that typing is the cheaper way to reach a command.
                    if (suggestions.size > VISIBLE_SUGGESTIONS) {
                        Text(
                            text = stringResource(R.string.agent_slash_more),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = prompt,
                    onValueChange = onPrompt,
                    modifier = Modifier.weight(1f),
                    placeholder = { Text(stringResource(R.string.agent_prompt_hint)) },
                    enabled = !sending,
                    maxLines = 5,
                    shape = MaterialTheme.shapes.large,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            if (prompt.isNotBlank() && !sending) onSend()
                        },
                    ),
                )
                FilledIconButton(
                    onClick = {
                        if (prompt.isNotBlank() && !sending) onSend()
                    },
                    enabled = prompt.isNotBlank() && !sending,
                    modifier = Modifier.size(52.dp),
                ) {
                    if (sending) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(
                            Icons.Outlined.ArrowUpward,
                            contentDescription = stringResource(R.string.agent_send),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SlashCommandSuggestion(command: SlashCommand, onPick: () -> Unit) {
    TextButton(
        onClick = onPick,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "/${command.name}",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = stringResource(command.descriptionRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
}

@Composable
private fun SessionDetailsDialog(
    session: AgentSession,
    timeline: AgentTimeline,
    locale: Locale,
    onShowSubagents: () -> Unit,
    onDismiss: () -> Unit,
) {
    val dateFormat = remember(locale) {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.agent_session_details)) },
        text = {
            // No horizontal scroll and no fixed width: values wrap inside the
            // dialog instead of clipping at its right edge.
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DetailRow(stringResource(R.string.agent_harness), stringResource(session.harness.labelRes))
                DetailRow(stringResource(R.string.agent_connection_label), session.connectionName)
                DetailRow(stringResource(R.string.agent_workspace_label), session.workspace)
                DetailRow(
                    stringResource(R.string.agent_model_label),
                    session.model ?: stringResource(R.string.agent_error_no_model),
                )
                session.profile?.let { DetailRow(stringResource(R.string.agent_profile), it) }
                DetailRow(
                    stringResource(R.string.agent_permission_mode),
                    stringResource(session.permissionMode.labelRes),
                )
                if (session.thinkingEffort != AgentThinkingEffort.DEFAULT) {
                    DetailRow(
                        stringResource(R.string.agent_effort_label),
                        stringResource(session.thinkingEffort.labelRes),
                    )
                }
                timeline.latestContextUsage?.let { usage ->
                    DetailRow(
                        stringResource(R.string.agent_context_label),
                        stringResource(
                            R.string.agent_context_value,
                            AgentTokenFormat.count(usage.contextTokens ?: 0L),
                            AgentTokenFormat.count(usage.contextWindow ?: 0L),
                            AgentTokenFormat.percent(
                                usage.contextTokens ?: 0L,
                                usage.contextWindow ?: 0L,
                            ),
                        ),
                    )
                }
                DetailRow(stringResource(R.string.agent_status), stringResource(session.status.labelRes))
                session.version?.let { DetailRow(stringResource(R.string.agent_version), it) }
                session.remoteSessionId?.let {
                    DetailRow(stringResource(R.string.agent_remote_session), it)
                }
                // The child sessions live on their own screen: a list this
                // long does not belong inside a dialog.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onShowSubagents)
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.agent_subagents_title),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        Icons.AutoMirrored.Outlined.ArrowForward,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DetailRow(
                    stringResource(R.string.agent_created),
                    dateFormat.format(Date(session.createdAt)),
                )
                DetailRow(
                    stringResource(R.string.agent_updated),
                    dateFormat.format(Date(session.updatedAt)),
                )
                session.lastError?.let { DetailRow(stringResource(R.string.agent_last_error), it) }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.agent_close))
            }
        },
    )
}

@Composable
private fun DetailRow(label: String, value: String) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
