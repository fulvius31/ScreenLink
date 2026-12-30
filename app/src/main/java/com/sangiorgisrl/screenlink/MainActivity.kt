package com.sangiorgisrl.screenlink

import android.content.Intent
import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavType
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import androidx.navigation.navArgument
import com.sangiorgisrl.screenlink.session.LiveTerminalStore
import com.sangiorgisrl.screenlink.session.TerminalLauncher
import com.sangiorgisrl.screenlink.transfer.ShareInbox
import com.sangiorgisrl.screenlink.transfer.TransferDirection
import com.sangiorgisrl.screenlink.transfer.TransferQueueView
import com.sangiorgisrl.screenlink.transfer.transferDirectionOf
import com.sangiorgisrl.screenlink.i18n.AppLocale
import com.sangiorgisrl.screenlink.ui.AppBottomBar
import com.sangiorgisrl.screenlink.ui.AppDestination
import com.sangiorgisrl.screenlink.ui.BottomBarActivity
import com.sangiorgisrl.screenlink.ui.Routes
import com.sangiorgisrl.screenlink.ui.agentsAwaitingApproval
import com.sangiorgisrl.screenlink.ui.destinationForRoute
import com.sangiorgisrl.screenlink.ui.liveTerminalCount
import com.sangiorgisrl.screenlink.ui.workingAgentCount
import com.sangiorgisrl.screenlink.ui.screens.AboutScreen
import com.sangiorgisrl.screenlink.ui.screens.AgentChatScreen
import com.sangiorgisrl.screenlink.ui.screens.AgentsScreen
import com.sangiorgisrl.screenlink.ui.screens.NewAgentSessionScreen
import com.sangiorgisrl.screenlink.ui.screens.ConnectionFormScreen
import com.sangiorgisrl.screenlink.ui.screens.FilesScreen
import com.sangiorgisrl.screenlink.ui.screens.HostKeyTrustDialog
import com.sangiorgisrl.screenlink.ui.screens.HomeScreen
import com.sangiorgisrl.screenlink.ui.screens.KeyFormScreen
import com.sangiorgisrl.screenlink.ui.screens.KeysScreen
import com.sangiorgisrl.screenlink.ui.screens.SettingsScreen
import com.sangiorgisrl.screenlink.ui.screens.SubagentsScreen
import com.sangiorgisrl.screenlink.ui.screens.OverviewScreen
import com.sangiorgisrl.screenlink.ui.screens.TerminalScreen
import com.sangiorgisrl.screenlink.ui.screens.TransfersScreen
import com.sangiorgisrl.screenlink.ui.theme.ScreenLinkTheme
import com.sangiorgisrl.screenlink.ui.viewmodel.AgentChatViewModel
import com.sangiorgisrl.screenlink.ui.viewmodel.AgentsViewModel
import com.sangiorgisrl.screenlink.ui.viewmodel.ConnectionFormViewModel
import com.sangiorgisrl.screenlink.ui.viewmodel.FilesViewModel
import com.sangiorgisrl.screenlink.ui.viewmodel.HomeViewModel
import com.sangiorgisrl.screenlink.ui.viewmodel.KeyFormViewModel
import com.sangiorgisrl.screenlink.ui.viewmodel.KeysViewModel
import com.sangiorgisrl.screenlink.ui.viewmodel.SettingsViewModel
import com.sangiorgisrl.screenlink.ui.viewmodel.OverviewViewModel
import com.sangiorgisrl.screenlink.ui.viewmodel.TerminalViewModel
import com.sangiorgisrl.screenlink.ui.viewmodel.TransfersViewModel

class MainActivity : ComponentActivity() {

    companion object {
        /** Set on the launch intent (e.g. by the foreground-service notification) to
         *  open the tabbed terminal screen directly so sessions are reachable from
         *  the notification. */
        const val EXTRA_OPEN_TERMINAL = "open_terminal"

        /** Set on the launch intent (by the copy-queue notification) to land on the
         *  copy queue: the screen that holds the progress rows. It is a screen of its
         *  own now - the Files screen is a folder browser, and the rows the
         *  notification promised sat at the bottom of a listing that is routinely
         *  several pages long. */
        const val EXTRA_OPEN_TRANSFERS = "open_transfers"

        /** Set on the agent-notification launch intent to land on the agent list. */
        const val EXTRA_OPEN_AGENTS = "open_agents"

        /** Optional specific agent session to open from a notification/deep link. */
        const val EXTRA_AGENT_SESSION_ID = "agent_session_id"

        /** Set by the "New server" launcher shortcut to land straight on the form. */
        const val EXTRA_NEW_CONNECTION = "new_connection"
    }

    private val openTerminalRequests = MutableStateFlow(0)
    /** Bumped by the copy-queue notification ("tap to watch"). */
    private val openTransfersRequests = MutableStateFlow(0)
    /** Bumped by a share-sheet hand-off; the NavHost reacts by opening the Files screen. */
    private val shareRequests = MutableStateFlow(0)
    /** Bumped by the agent-notification tap; a specific session may ride along. */
    private val openAgentsRequests = MutableStateFlow(0)
    /** Bumped by the "New server" launcher shortcut. */
    private val newConnectionRequests = MutableStateFlow(0)
    private val pendingAgentSessionId = MutableStateFlow<String?>(null)

    /** The activity must draw in the app's language, not only the system one. */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val handled = super.dispatchKeyEvent(event)
        if (!handled && TerminalFocusHolder.terminalVisible) {
            // Guard against a device quirk where an UNHANDLED Enter could pop the
            // terminal screen. Compose gets first crack (super.dispatchKeyEvent): a
            // focused in-app key / tab chip / system control that consumes Enter (e.g.
            // TalkBack or a hardware keyboard activating a focused element) reports
            // handled=true and is left alone. TAB / DPAD_CENTER / arrows are NOT
            // swallowed so keyboard traversal and screen readers keep working on the
            // terminal screen.
            if (event.keyCode == android.view.KeyEvent.KEYCODE_ENTER ||
                event.keyCode == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER
            ) {
                return true
            }
        }
        return handled
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        handleLaunchIntent(intent)
        setContent {
            // The theme is a preference, not only a system setting: Settings can
            // pin light or dark, and the Activity observes the flow so the choice
            // takes effect without a restart.
            val app = LocalContext.current.applicationContext as ScreenLinkApp
            val themeMode by app.settings.themeModeFlow.collectAsStateWithLifecycle()
            ScreenLinkTheme(darkTheme = themeMode.isDark(isSystemInDarkTheme())) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val navController = rememberNavController()
                    // A notification tap ("open terminal") always lands on the tabbed
                    // terminal screen, wherever the app currently is.
                    val openCount by openTerminalRequests.collectAsState()
                    LaunchedEffect(openCount) {
                        if (openCount > 0) {
                            openTerminalRequests.value = 0
                            navController.navigate(Routes.terminal()) { launchSingleTop = true }
                        }
                    }
                    // Same for a running copy: the notification has to get the user
                    // back to the progress rows, from anywhere, without stacking a
                    // second queue screen on top of the one they are already reading.
                    val transfersCount by openTransfersRequests.collectAsState()
                    LaunchedEffect(transfersCount) {
                        if (transfersCount > 0) {
                            openTransfersRequests.value = 0
                            if (navController.currentDestination?.route != Routes.TRANSFERS) {
                                navController.navigate(Routes.TRANSFERS) { launchSingleTop = true }
                            }
                        }
                    }
                    // The agent notification lands on the running transcript when
                    // it names one session, otherwise on the hub.
                    val agentsCount by openAgentsRequests.collectAsState()
                    LaunchedEffect(agentsCount) {
                        if (agentsCount > 0) {
                            openAgentsRequests.value = 0
                            val sessionId = pendingAgentSessionId.value
                            pendingAgentSessionId.value = null
                            if (sessionId != null) {
                                navController.navigate(Routes.agentChat(sessionId)) {
                                    launchSingleTop = true
                                }
                            } else if (navController.currentDestination?.route != Routes.AGENTS) {
                                navController.navigate(Routes.AGENTS) { launchSingleTop = true }
                            }
                        }
                    }
                    // A shared file always lands on the Files screen, with the
                    // connection still to be chosen (the sender does not know it).
                    val shareCount by shareRequests.collectAsState()
                    LaunchedEffect(shareCount) {
                        if (shareCount > 0) {
                            shareRequests.value = 0
                            // Already on the Files screen? Then the list below already
                            // shows the shared file: pushing another copy of the screen
                            // would hide it behind a fresh, empty one.
                            if (navController.currentDestination?.route != Routes.FILES) {
                                navController.navigate(Routes.files()) { launchSingleTop = true }
                            }
                        }
                    }
                    // The "New server" launcher shortcut: the form is the only
                    // thing it asks for, so it goes there directly.
                    val newConnectionCount by newConnectionRequests.collectAsState()
                    LaunchedEffect(newConnectionCount) {
                        if (newConnectionCount > 0) {
                            newConnectionRequests.value = 0
                            if (navController.currentDestination?.route != Routes.FORM_NEW) {
                                navController.navigate(Routes.FORM_NEW) { launchSingleTop = true }
                            }
                        }
                    }
                    // The bar marks whichever of the four app-level screens is on
                    // screen. It is absent everywhere else on purpose: a transcript,
                    // a form or the share browser never asked for it, and adding it
                    // there would change insets those screens were not built for.
                    val backStackEntry by navController.currentBackStackEntryAsState()
                    val destination = destinationForRoute(backStackEntry?.destination?.route)
                    // The terminal draws its own keyboard at the bottom of the
                    // window. A bar under it would be pty rows the user cannot read,
                    // so while that keyboard is up the keyboard holds the bar's slot.
                    var terminalKeyboardUp by remember { mutableStateOf(false) }
                    val showBar = destination != null &&
                        !(destination == AppDestination.TERMINAL && terminalKeyboardUp)
                    // The Scaffold pads its content by these insets and its bar draws
                    // over them; the screens inside each have their own Scaffold, which
                    // would reserve the same bottom strip a second time. Consuming
                    // them here means every screen sees only what the outer layer has
                    // not already handled (IME included).
                    //
                    // System bars + display cutout, not the Scaffold default of system
                    // bars alone: a landscape notch or punch-hole is not covered by the
                    // system-bar insets, so without this the content runs underneath it
                    // on notched phones and foldables. Deliberately NOT safeDrawing:
                    // that also unions the IME, which would move keyboard handling from
                    // the inner screens' Scaffolds (they union WindowInsets.ime) to this
                    // layer and shift the terminal, whose own Scaffold takes no insets.
                    // On a device without a cutout the displayCutout inset is zero, so
                    // this is byte-identical to the default.
                    val contentInsets =
                        ScaffoldDefaults.contentWindowInsets.union(WindowInsets.displayCutout)
                    Scaffold(
                        bottomBar = {
                            if (destination != null && showBar) {
                                val agentSessions =
                                    app.agents.sessions.collectAsStateWithLifecycle().value
                                AppBottomBar(
                                    current = destination,
                                    activity = BottomBarActivity(
                                        liveTerminals = liveTerminalCount(
                                            LiveTerminalStore.tabs
                                                .collectAsStateWithLifecycle().value,
                                        ),
                                        transfers = TransferQueueView.badge(
                                            TransferQueueView.Summary.of(
                                                app.transfers.jobs
                                                    .collectAsStateWithLifecycle().value,
                                            ),
                                        ),
                                        workingAgents = workingAgentCount(agentSessions),
                                        agentsAwaitingApproval = agentsAwaitingApproval(agentSessions),
                                    ),
                                    onSelect = { item -> navController.navigateToTab(item) },
                                )
                            }
                        },
                        contentWindowInsets = contentInsets,
                    ) { innerPadding ->
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding)
                                .consumeWindowInsets(contentInsets),
                        ) {
                            ScreenLinkNavHost(
                                navController = navController,
                                onTerminalKeyboardVisibility = { visible ->
                                    terminalKeyboardUp = visible
                                },
                            )
                        }
                    }
                    // The first-contact host-key question, mounted above every screen:
                    // the connection that asks may be a terminal tab or a copy queue,
                    // and nothing is sent to that server until this is answered.
                    HostKeyTrustDialog(app.hostKeyTrustPrompt)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // The system does not update getIntent() on its own: without this, a later
        // read of getIntent() inside this instance would still see the Intent that
        // first created it, not the share or notification tap that just arrived.
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    /**
     * One place for the one question every Intent asks: which screen is this for?
     *
     * The rule is pure ([LaunchRequest]) and unit-tested, because the answer used to
     * be reached by elimination - "no files in this Intent, so a share must have
     * arrived empty" - and that turned every launcher tap into a share, opening the
     * Files screen as if it were the app's home screen.
     */
    private fun handleLaunchIntent(intent: Intent?) {
        when (
            LaunchRequest.classify(
                action = intent?.action,
                openTerminal = intent?.getBooleanExtra(EXTRA_OPEN_TERMINAL, false) == true,
                openTransfers = intent?.getBooleanExtra(EXTRA_OPEN_TRANSFERS, false) == true,
                openAgents = intent?.getBooleanExtra(EXTRA_OPEN_AGENTS, false) == true,
                newConnection = intent?.getBooleanExtra(EXTRA_NEW_CONNECTION, false) == true,
            )
        ) {
            LaunchRequest.Kind.Terminal -> openTerminalRequests.value++
            LaunchRequest.Kind.Transfers -> openTransfersRequests.value++
            LaunchRequest.Kind.Agents -> {
                pendingAgentSessionId.value = intent?.getStringExtra(EXTRA_AGENT_SESSION_ID)
                openAgentsRequests.value++
            }
            LaunchRequest.Kind.NewConnection -> newConnectionRequests.value++
            LaunchRequest.Kind.Share -> acceptSharedFiles(intent)
            // A launcher tap means "open the app". The NavHost's start destination
            // (Home) is already what is on screen, so nothing is navigated at all.
            LaunchRequest.Kind.Home -> Unit
        }
    }

    /**
     * Take files another app shared into ScreenLink (ACTION_SEND / SEND_MULTIPLE).
     *
     * Only ever called for a share action: an Intent that is not a share never
     * reaches this method, so "nothing arrived" stays what it means - a share that
     * carried nothing - rather than a verdict on every launcher tap.
     *
     * The URIs are staged into the app cache on the application scope (the grant
     * from the sending app is temporary, and a copy must outlive this Activity),
     * then the Files screen is opened so the user only has to pick the server and
     * the folder - see [ShareInbox]. A shared *text* becomes a `.txt` file, and a
     * share that carried neither says so on the Files screen instead of opening an
     * empty list.
     */
    private fun acceptSharedFiles(intent: Intent?) {
        val payload = ShareInbox.collect(intent)
        val app = application as ScreenLinkApp
        if (payload.uris.isEmpty() && payload.text == null) {
            // Nothing usable arrived (a shared folder, or an empty share). The
            // screen still opens - the user tapped "Share", so an answer has to
            // appear somewhere - and the Files screen explains what was refused.
            ShareInbox.reportNothingToStage()
            shareRequests.value++
            return
        }
        app.appScope.launch {
            if (payload.uris.isNotEmpty()) {
                ShareInbox.stage(applicationContext, app.localFiles, payload.uris)
            }
            payload.text?.let { ShareInbox.stageText(applicationContext, it, payload.title) }
        }
        shareRequests.value++
    }
}

/**
 * Move to one of the bar's destinations.
 *
 * The back stack is cut back to the start destination with its state saved, so
 * tapping between the four screens never stacks a second copy of a screen the
 * user is already looking at, and each screen comes back as they left it (a
 * half-typed search, an open tab strip).
 */
private fun NavHostController.navigateToTab(destination: AppDestination) {
    navigate(destination.route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

@androidx.compose.runtime.Composable
private fun ScreenLinkNavHost(
    navController: NavHostController,
    onTerminalKeyboardVisibility: (Boolean) -> Unit,
) {
    NavHost(navController = navController, startDestination = Routes.HOME) {

        composable(Routes.HOME) {
            val context = LocalContext.current
            val vm: HomeViewModel = viewModel(factory = homeVmFactory)
            HomeScreen(
                viewModel = vm,
                onOpenConnection = { id -> navController.navigate(Routes.overview(id)) },
                onNewConnection = { navController.navigate(Routes.FORM_NEW) },
                onEditConnection = { id -> navController.navigate(Routes.formEdit(id)) },
                onManageKeys = { navController.navigate(Routes.KEYS) },
                onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                onOpenTerminal = {
                    // The tab is the terminal's own destination: it keeps the tabs that
                    // are already running and offers a new session from there.
                    navController.navigate(Routes.terminal()) { launchSingleTop = true }
                },
                onOpenTransfers = { navController.navigate(Routes.TRANSFERS) { launchSingleTop = true } },
            )
        }

        composable(Routes.SETTINGS) {
            val vm: SettingsViewModel = viewModel(factory = settingsVmFactory)
            SettingsScreen(
                viewModel = vm,
                onBack = { navController.popBackStack() },
                onOpenAbout = { navController.navigate(Routes.ABOUT) },
            )
        }

        composable(Routes.ABOUT) {
            AboutScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.AGENTS) {
            val vm: AgentsViewModel = viewModel(
                key = "agents-screen",
                factory = agentsVmFactory(-1L),
            )
            AgentsScreen(
                viewModel = vm,
                onAddConnection = { navController.navigate(Routes.FORM_NEW) },
                onOpenSession = { sessionId ->
                    navController.navigate(Routes.agentChat(sessionId))
                },
                onNewSession = { navController.navigate(Routes.agentNew()) },
            )
        }

        composable(
            route = Routes.AGENT_NEW,
            arguments = listOf(
                navArgument("connectionId") { type = NavType.LongType; defaultValue = -1L },
            ),
        ) { backStackEntry ->
            val connectionId = backStackEntry.arguments?.getLong("connectionId") ?: -1L
            val vm: AgentsViewModel = viewModel(
                key = "agent-new-$connectionId",
                factory = agentsVmFactory(connectionId),
            )
            NewAgentSessionScreen(
                viewModel = vm,
                onBack = { navController.popBackStack() },
                onAddConnection = { navController.navigate(Routes.FORM_NEW) },
                onStarted = { sessionId ->
                    // The setup screen has done its job: leaving it on the stack would
                    // put a fresh empty form behind the transcript's Back button. The
                    // popUpTo alone does not cover arriving here from a connection,
                    // where the tab is not on the stack at all, so the form is also
                    // popped by name after the transcript is on top.
                    navController.navigate(Routes.agentChat(sessionId)) {
                        popUpTo(Routes.AGENTS)
                    }
                    navController.popBackStack(Routes.AGENT_NEW, inclusive = true)
                },
            )
        }

        composable(
            route = Routes.AGENT_CHAT,
            arguments = listOf(navArgument("sessionId") { type = NavType.StringType }),
        ) { backStackEntry ->
            val sessionId = backStackEntry.arguments?.getString("sessionId").orEmpty()
            val vm: AgentChatViewModel = viewModel(
                key = "agent-chat-$sessionId",
                factory = agentChatVmFactory(sessionId),
            )
            AgentChatScreen(
                viewModel = vm,
                onBack = { navController.popBackStack() },
                onDeleted = { navController.popBackStack() },
                onOpenSession = { childId ->
                    navController.navigate(Routes.agentChat(childId))
                },
                onShowSubagents = { sessionId ->
                    navController.navigate(Routes.agentSubagents(sessionId))
                },
            )
        }

        composable(
            route = Routes.AGENT_SUBAGENTS,
            arguments = listOf(navArgument("sessionId") { type = NavType.StringType }),
        ) { backStackEntry ->
            val sessionId = backStackEntry.arguments?.getString("sessionId").orEmpty()
            val vm: AgentChatViewModel = viewModel(
                key = "agent-subagents-$sessionId",
                factory = agentChatVmFactory(sessionId),
            )
            SubagentsScreen(
                viewModel = vm,
                onBack = { navController.popBackStack() },
                onOpenSession = { childId ->
                    navController.navigate(Routes.agentChat(childId))
                },
            )
        }

        composable(Routes.KEYS) {
            val vm: KeysViewModel = viewModel(factory = keysVmFactory)
            KeysScreen(
                viewModel = vm,
                onBack = { navController.popBackStack() },
                onAddKey = { navController.navigate(Routes.KEY_ADD) },
            )
        }

        composable(Routes.KEY_ADD) {
            val vm: KeyFormViewModel = viewModel(factory = keyFormVmFactory)
            KeyFormScreen(
                viewModel = vm,
                onBack = { navController.popBackStack() },
                onSaved = {
                    navController.popBackStack() // -> keys list
                },
            )
        }

        composable(Routes.FORM_NEW) {
            val vm: ConnectionFormViewModel = viewModel(factory = formVmFactory(0L))
            ConnectionFormScreen(
                viewModel = vm,
                onBack = { navController.popBackStack() },
                onSaved = { navController.popBackStack() },
                onDeleted = { navController.popBackStack() },
            )
        }

        composable(
            route = Routes.FORM_EDIT,
            arguments = listOf(navArgument("id") { type = NavType.LongType }),
        ) { backStackEntry ->
            val id = backStackEntry.arguments?.getLong("id") ?: 0L
            val vm: ConnectionFormViewModel = viewModel(
                key = "edit-$id",
                factory = formVmFactory(id),
            )
            ConnectionFormScreen(
                viewModel = vm,
                onBack = { navController.popBackStack() },
                onSaved = { navController.popBackStack() },
                onDeleted = { navController.popBackStack() },
            )
        }

        composable(
            route = Routes.OVERVIEW,
            arguments = listOf(navArgument("id") { type = NavType.LongType }),
        ) { backStackEntry ->
            val id = backStackEntry.arguments?.getLong("id") ?: 0L
            val context = LocalContext.current
            val vm: OverviewViewModel = viewModel(
                key = "overview-$id",
                factory = overviewVmFactory(id),
            )
            OverviewScreen(
                viewModel = vm,
                onBack = { navController.popBackStack() },
                onOpenTerminal = { mode, session ->
                    // Add the session as a NEW tab (multiple terminal sessions can run
                    // at once) and go to the shared tabbed terminal screen.
                    TerminalLauncher.open(context.applicationContext, id, mode, session)
                    navController.navigate(Routes.terminal()) { launchSingleTop = true }
                },
                onEdit = { navController.navigate(Routes.formEdit(id)) },
                onOpenFiles = { navController.navigate(Routes.files(id)) },
                // A connection asking for agents wants a session on *that* server,
                // so it lands in the setup screen with the server already chosen; the tab's
                // list has no server of its own to show.
                onOpenAgents = { navController.navigate(Routes.agentNew(id)) },
            )
        }

        composable(
            route = Routes.FILES,
            arguments = listOf(
                navArgument("connectionId") { type = NavType.LongType; defaultValue = -1L },
                navArgument("mode") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { backStackEntry ->
            val id = backStackEntry.arguments?.getLong("connectionId") ?: -1L
            val mode = transferDirectionOf(backStackEntry.arguments?.getString("mode"))
            val vm: FilesViewModel = viewModel(
                // The mode is part of the key on purpose: arriving from the queue
                // with "copy from server" has to land on Download even when a view
                // model for this connection is already alive in Upload mode.
                key = "files-$id-${mode?.name ?: "default"}",
                factory = filesVmFactory(id, mode),
            )
            FilesScreen(
                viewModel = vm,
                onBack = { navController.popBackStack() },
                onAddConnection = { navController.navigate(Routes.FORM_NEW) },
                onOpenTransfers = { navController.navigate(Routes.TRANSFERS) { launchSingleTop = true } },
            )
        }

        composable(Routes.TRANSFERS) {
            val vm: TransfersViewModel = viewModel(
                key = "transfers-screen",
                factory = transfersVmFactory,
            )
            TransfersScreen(
                jobs = vm.jobs.collectAsStateWithLifecycle().value,
                messages = vm.messages,
                onCancel = vm::cancel,
                onRetry = vm::retry,
                onOpen = vm::openCopiedFile,
                onCancelAll = vm::cancelAll,
                onClearFinished = vm::clearFinished,
                onStartCopy = { direction, connectionId ->
                    // The copy itself is started on the Files screen: that is where
                    // the document picker, the persistable grant, the folder choice
                    // and the queue-start rules live. The queue screen hands over the
                    // intent rather than growing a second path that could disagree
                    // with those rules about a file that half-copied. The server comes
                    // along: the queue already worked on it.
                    navController.navigate(Routes.files(id = connectionId, mode = direction))
                },
            )
        }

        composable(
            route = Routes.TERMINAL,
            arguments = listOf(
                navArgument("connectionId") { type = NavType.LongType; defaultValue = -1L },
            ),
        ) { backStackEntry ->
            val id = backStackEntry.arguments?.getLong("connectionId") ?: -1L
            val vm: TerminalViewModel = viewModel(
                // The id is part of the key: a connection that opens its terminal wants the
                // launcher to start on THAT server, and an already-alive view model sitting
                // on another one must not be reused for it.
                key = "terminal-screen-$id",
                factory = terminalVmFactory(id),
            )
            TerminalScreen(
                viewModel = vm,
                probeFactory = ::overviewVmFactory,
                onAddConnection = { navController.navigate(Routes.FORM_NEW) },
                onKeyboardVisibility = onTerminalKeyboardVisibility,
            )
        }
    }
}

// --- factories ---------------------------------------------------------------

private val homeVmFactory = viewModelFactory {
    initializer { HomeViewModel(this[androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY]!!) }
}

private fun formVmFactory(id: Long) = viewModelFactory {
    initializer {
        ConnectionFormViewModel(
            this[androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY]!!,
            id,
        )
    }
}

private val settingsVmFactory = viewModelFactory {
    initializer { SettingsViewModel(this[androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY]!!) }
}

private val keysVmFactory = viewModelFactory {
    initializer { KeysViewModel(this[androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY]!!) }
}

private val keyFormVmFactory = viewModelFactory {
    initializer { KeyFormViewModel(this[androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY]!!) }
}

private fun overviewVmFactory(id: Long) = viewModelFactory {
    initializer {
        OverviewViewModel(
            this[androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY]!!,
            id,
        )
    }
}

private fun filesVmFactory(id: Long, mode: TransferDirection? = null) = viewModelFactory {
    initializer {
        FilesViewModel(
            this[androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY]!!,
            id,
            mode,
        )
    }
}

private fun terminalVmFactory(id: Long) = viewModelFactory {
    initializer {
        TerminalViewModel(
            this[androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY]!!,
            initialConnectionId = id,
        )
    }
}

private val transfersVmFactory = viewModelFactory {
    initializer {
        TransfersViewModel(
            this[androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY]!!,
        )
    }
}

private fun agentsVmFactory(connectionId: Long) = viewModelFactory {
    initializer {
        AgentsViewModel(
            this[androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY]!!,
            connectionId,
        )
    }
}

private fun agentChatVmFactory(sessionId: String) = viewModelFactory {
    initializer {
        AgentChatViewModel(
            this[androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY]!!,
            sessionId,
        )
    }
}
