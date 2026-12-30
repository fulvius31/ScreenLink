package com.sangiorgisrl.screenlink.ui

import com.sangiorgisrl.screenlink.transfer.TransferDirection

object Routes {
    const val HOME = "home"
    const val SETTINGS = "settings"
    const val ABOUT = "about"
    const val KEYS = "keys"
    const val KEY_ADD = "keys/add"
    const val FORM_NEW = "connection/new"
    const val FORM_EDIT = "connection/{id}/edit"
    const val OVERVIEW = "connection/{id}"
    // One shared, tabbed terminal screen. Sessions are opened into the app-scoped
    // LiveTerminalStore by TerminalLauncher, then this screen renders them as tabs.
    //
    // The connection id is optional and always spelled: a connection's Overview opens
    // the launcher on THAT server, while the bottom bar arrives with -1 and asks in
    // place. Same rule as [files] and [agentNew], so nothing depends on how the
    // navigator treats an optional argument it was not given.
    const val TERMINAL_BASE = "terminal"
    const val TERMINAL = "$TERMINAL_BASE?connectionId={connectionId}"
    // File transfer ("scp"). The connection id is optional: -1 means the user picks
    // the connection inside the screen, which is what a share-sheet hand-off needs
    // (the shared file does not know which server it is meant for).
    //
    // `mode` is optional too: the copy-queue screen can start a copy, and it says
    // which direction the user asked for so the browser opens on the right half
    // instead of making them switch it by hand.
    const val FILES_BASE = "files"
    const val FILES = "$FILES_BASE?connectionId={connectionId}&mode={mode}"
    // The copy queue on a screen of its own. It is app-wide (the queue lives in the
    // application), so it takes no connection id and is reachable from the Files
    // screen's top bar, from Home and from the copy notification.
    const val TRANSFERS = "transfers"
    // Native AI-agent hub. The connection id is optional for the same reason as
    // Files: Home can open the hub before a server has been chosen, while the
    // connection overview opens it pre-set to that server.
    //
    // The base is spelled once, here, because the bottom bar decides which item
    // is current from the first segment of a resolved route: a second literal
    // "agents" could drift and silently un-highlight the hub.
    const val AGENTS_BASE = "agents"
    const val AGENTS = AGENTS_BASE
    // Starting a session is a screen of its own now that the tab is the history:
    // the server choice, the harness availability and the workspace browse need
    // room, and the on-server folder browser opens a dialog a sheet cannot host.
    const val AGENT_NEW = "$AGENTS_BASE/new?connectionId={connectionId}"
    // One persisted agent transcript. Kept under a distinct prefix so it cannot
    // collide with the hub's optional-argument route.
    const val AGENT_CHAT = "$AGENTS_BASE/session/{sessionId}"
    // The sub-agents a session spawned, on a screen of its own: the list is
    // long enough that a dialog clipped it, and each child opens as its own
    // transcript from here.
    const val AGENT_SUBAGENTS = "$AGENTS_BASE/session/{sessionId}/subagents"

    fun formEdit(id: Long): String = "connection/$id/edit"

    fun overview(id: Long): String = "connection/$id"

    /**
     * Both arguments are always spelled, empty when there is no preference. The app
     * deliberately never hands the navigator a URL that leaves a declared optional
     * argument out: that behaviour is not something this code has measured, and a
     * dropped argument here would decide the direction of a file copy.
     */
    fun files(id: Long = -1L, mode: TransferDirection? = null): String =
        "$FILES_BASE?connectionId=$id&mode=${mode?.name?.lowercase() ?: ""}"

    /**
     * Starting a session, optionally already on this server (a connection's
     * **Open AI agents**). The argument is always spelled, empty meaning "choose
     * one in the screen" - the same rule as [files], so no URL depends on how the
     * navigator treats an optional argument it was not given.
     */
    fun agentNew(id: Long = -1L): String = "$AGENTS_BASE/new?connectionId=$id"

    fun agentChat(sessionId: String): String = "$AGENTS_BASE/session/$sessionId"

    fun agentSubagents(sessionId: String): String = "$AGENTS_BASE/session/$sessionId/subagents"

    /**
     * The terminal screen, optionally opening its launcher on this server (a
     * connection's Overview). -1 means "no preference": the launcher asks.
     */
    fun terminal(id: Long = -1L): String = "$TERMINAL_BASE?connectionId=$id"
}
