package com.sangiorgisrl.screenlink.session

import androidx.annotation.StringRes
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.ssh.ScreenCommands

/**
 * The decisions behind the terminal screen's launcher, as data.
 *
 * The launcher has two halves (plain shell / GNU Screen) and three things it can ask the
 * server for, and the same choices are needed from three places: the panel the user
 * taps, the recent-session rows, and the probe that decides whether to open a tunnel at
 * all. Written once here, they cannot drift - and they are the part of this screen a JVM
 * test can actually check, because none of it needs a device.
 *
 * The mode strings are the ones [LiveTerminalStore.TabRequest] carries ("shell" /
 * "attach" / "create"), which is also what [RecentSessions] persists, so a row stored by
 * one release replays correctly in the next.
 */
object TerminalLaunchRules {

    const val MODE_SHELL = "shell"
    const val MODE_ATTACH = "attach"
    const val MODE_CREATE = "create"

    /** The two halves of the launcher. */
    enum class Half { Shell, Screen }

    /** A (mode, session name) pair ready to hand to [TerminalLauncher.open]. */
    data class OpenArgs(val mode: String, val sessionName: String?)

    /**
     * Which half of the launcher a session belongs to.
     *
     * The two modes that name a Screen session ("attach", "create" - the second may or may
     * not exist on the server yet, which is why it is the half that shows the list) are the
     * only ones that open the Screen half. Anything else, including a mode this release does
     * not know, is the plain shell: that is also what [RecentSessions] decodes such a row
     * to, and what [recentArgs] falls back to, so the three rules cannot disagree about
     * what an unknown row means.
     */
    fun halfOf(mode: String): Half =
        if (mode == MODE_ATTACH || mode == MODE_CREATE) Half.Screen else Half.Shell

    /**
     * Whether the launcher should be asking this server for its Screen sessions.
     *
     * A tunnel is not free: it authenticates, it can raise a host-key question, and the
     * server counts it against MaxSessions. So the probe runs only while the half that
     * displays the list is open AND a server has actually been picked - never merely
     * because the user pressed the Terminal tab. The plain-shell half needs no probe at
     * all: the session it starts is the connection.
     */
    fun probeWanted(connectionId: Long, half: Half): Boolean =
        half == Half.Screen && connectionId > 0L

    /** Starting a plain shell: nothing else to name. */
    fun shellArgs(): OpenArgs = OpenArgs(MODE_SHELL, null)

    /** Attaching to a session the list says is there. */
    fun attachArgs(socket: String): OpenArgs = OpenArgs(MODE_ATTACH, socket)

    /**
     * Creating (or attaching-or-creating) the session the name field holds.
     *
     * A name `screen` would refuse is refused here rather than sent: blank, or outside
     * [ScreenCommands.NAME_REGEX]. [buildTerminalScreenCommand] turns an unusable name
     * into a null command, which means the user would get a plain shell while believing
     * they had opened their Screen session - the one failure mode worth refusing twice.
     */
    fun createArgs(name: String): OpenArgs? =
        if (!ScreenCommands.isValidName(name)) null else OpenArgs(MODE_CREATE, name)

    /**
     * A stored recent row replayed as an open request.
     *
     * An unrecognised mode becomes the plain shell with no name, which is the same
     * default [RecentSessions] applies when it reads a row whose mode field is missing,
     * so a hand-edited or older store cannot ask for a Screen session with no name to
     * attach.
     */
    fun recentArgs(mode: String, sessionName: String?): OpenArgs = when (mode) {
        MODE_ATTACH -> if (sessionName.isNullOrBlank()) shellArgs() else OpenArgs(MODE_ATTACH, sessionName)
        MODE_CREATE -> if (sessionName.isNullOrBlank()) shellArgs() else OpenArgs(MODE_CREATE, sessionName)
        else -> shellArgs()
    }

    /**
     * The label that names what a row or a tab is: a plain shell, or a Screen session.
     *
     * Derived from [halfOf] rather than from the mode again, so a row cannot be described
     * as one kind while the tap on it opens the other.
     */
    @StringRes
    fun kindLabel(mode: String): Int =
        if (halfOf(mode) == Half.Shell) R.string.home_mode_shell else R.string.home_mode_screen
}
