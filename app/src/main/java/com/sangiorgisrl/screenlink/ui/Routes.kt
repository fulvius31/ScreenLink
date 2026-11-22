package com.sangiorgisrl.screenlink.ui

object Routes {
    const val HOME = "home"
    const val KEYS = "keys"
    const val KEY_ADD = "keys/add"
    const val FORM_NEW = "connection/new"
    const val FORM_EDIT = "connection/{id}/edit"
    const val OVERVIEW = "connection/{id}"
    // One shared, tabbed terminal screen. Sessions are opened into the app-scoped
    // LiveTerminalStore by TerminalLauncher, then this screen renders them as tabs.
    const val TERMINAL = "terminal"
    // File transfer ("scp"). The connection id is optional: -1 means the user picks
    // the connection inside the screen, which is what a share-sheet hand-off needs
    // (the shared file does not know which server it is meant for).
    const val FILES = "files?connectionId={connectionId}"
    // The copy queue on a screen of its own. It is app-wide (the queue lives in the
    // application), so it takes no connection id and is reachable from the Files
    // screen's top bar, from Home and from the copy notification.
    const val TRANSFERS = "transfers"
    // Native AI-agent hub. The connection id is optional for the same reason as
    // Files: Home can open the hub before a server has been chosen, while the
    // connection overview opens it pre-set to that server.
    const val AGENTS = "agents?connectionId={connectionId}"
    // One persisted agent transcript. Kept under a distinct prefix so it cannot
    // collide with the hub's optional-argument route.
    const val AGENT_CHAT = "agents/session/{sessionId}"

    fun formEdit(id: Long): String = "connection/$id/edit"

    fun overview(id: Long): String = "connection/$id"

    fun files(id: Long = -1L): String = "files?connectionId=$id"

    fun agents(id: Long = -1L): String = "agents?connectionId=$id"

    fun agentChat(sessionId: String): String = "agents/session/$sessionId"
}
