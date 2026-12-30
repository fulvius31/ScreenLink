package com.sangiorgisrl.screenlink.ui.screens

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Detach is guarded at the CONTROL, not in the view model: the keyboard key opens a
 * confirmation instead of writing C-a d, and the pause button on a session row opens the
 * same dialog instead of calling `detachSession`. So the guard is a CALL SITE, and a call
 * site is exactly what a unit test with fakes cannot notice - rewiring a button to fire
 * straight is a two-line refactor that leaves every behavioural test green.
 *
 * These are source scans for the same reason [com.sangiorgisrl.screenlink.ssh.SshCallPathTest]
 * is one: the regression is "a feature stopped going through the guard", and nothing else in
 * the build would see it.
 *
 * What is pinned:
 *  - both entry points exist and go through the one shared [DetachConfirmation]: the row
 *    one lives in ScreenSessionBlocks.kt, the GNU Screen surface the Overview and the
 *    Terminal launcher both draw, so the question cannot exist on one screen and be
 *    missing from the other;
 *  - the host screens only HAND the detach action to that surface - neither builds its own
 *    path to it, which is how an unasked second route would appear;
 *  - the keyboard writes the detach keystroke only from the dialog's confirm button;
 *  - the Detach key is built only inside the GNU Screen gate, so a plain shell tab never
 *    gets a key that would type `C-a d` (beginning-of-line plus a stray "d") into readline;
 *  - no other file in the app has learned how to detach, so a new entry point cannot be
 *    wired up without this test asking whether it goes through the guard.
 */
class DetachGuardTest {

    private val screens: File by lazy {
        File(findRepoRoot(), "app/src/main/java/com/sangiorgisrl/screenlink/ui/screens")
    }

    private fun source(name: String): String {
        val file = File(screens, name)
        assertTrue(file.isFile, "missing $name")
        return file.readText()
    }

    @Test
    fun `both detach entry points use the one shared confirmation`() {
        val users = screens.listFiles { f -> f.isFile && f.name.endsWith(".kt") }
            .orEmpty()
            .filter { it.name != "DetachConfirmation.kt" && it.readText().contains("DetachConfirmation(") }
            .map { it.name }
            .sorted()
        assertEquals(
            listOf("ScreenSessionBlocks.kt", "TerminalKeyboard.kt"),
            users,
            "detach is reachable from the session row and the keyboard key; each must ask " +
                "through DetachConfirmation, and a third entry point must be added here on purpose",
        )
        // Each entry point explains what ends and where the way back is, so they cannot
        // share one body: a keyboard user's terminal ends, a row user's does not.
        assertTrue(source("TerminalKeyboard.kt").contains("detach_confirm_body_terminal"))
        assertTrue(source("ScreenSessionBlocks.kt").contains("detach_confirm_body_overview"))
    }

    @Test
    fun `the session row cannot detach without asking`() {
        // The row is the shared GNU Screen surface, drawn by the Overview and by the
        // Terminal launcher alike - which is why the guard lives there rather than in
        // either host: a launcher that forgot to ask would otherwise look identical to the
        // screen that remembered.
        val overview = source("ScreenSessionBlocks.kt")

        // The hosts may only hand the action over. A host that grew its own confirmation -
        // or fired the action itself - is a second path, and this test would no longer be
        // looking at the one that matters.
        for (host in listOf("OverviewScreen.kt", "TerminalScreen.kt", "TerminalLaunchPanel.kt")) {
            val text = source(host)
            assertTrue(
                text.contains("onDetachSession") && !text.contains("DetachConfirmation("),
                "$host must reach detach by handing the action to the shared row, never by " +
                    "building its own confirmation around it",
            )
        }
        // The row hands the session to the dialog instead of firing the action.
        assertTrue(
            overview.contains("onDetach = { sessionToDetach = session }"),
            "the session row must open the confirmation instead of detaching directly",
        )
        // The regression shape is the row wiring the action straight through.
        assertTrue(
            !overview.contains("onDetach = { onDetach(session) }"),
            "a session row that calls the action itself detaches without asking",
        )
        // And the action is invoked exactly once, from inside the dialog.
        val dialog = call(overview, "DetachConfirmation(")
        assertNotNull(dialog, "the shared row has no DetachConfirmation call to hold the action")
        val calls = occurrences(overview, "onDetach(session)")
        assertEquals(1, calls.size, "the detach action must be invoked from the dialog only")
        assertTrue(
            calls.single() in dialog!!.range,
            "the only call of the action must sit inside the confirmation",
        )
        // The question has to name the row it came from: several sessions can be attached
        // at once and the list re-orders underneath the dialog, so an anonymous "Detach
        // this session?" asks about a session the user can no longer identify.
        assertTrue(
            dialog.text.contains("session.name"),
            "the row's confirmation must pass the session it is about to let go of into " +
                "the body - the body has a %1\$s and nothing else to fill it",
        )
    }

    @Test
    fun `the keyboard writes the detach keystroke only from the dialog`() {
        val keyboard = source("TerminalKeyboard.kt")
        val dialog = call(keyboard, "DetachConfirmation(")
        assertNotNull(dialog, "TerminalKeyboard has no DetachConfirmation call")
        assertTrue(
            dialog!!.text.contains("sendDetach()"),
            "the dialog's confirm button is the only thing allowed to send C-a d",
        )
        // Every send must live in that block: the declaration plus one call, no more.
        val sends = occurrences(keyboard, "sendDetach()")
        assertEquals(2, sends.size, "sendDetach() is declared once and must be called once")
        assertTrue(
            occurrences(keyboard, "DETACH_KEYS").size == 1,
            "the detach byte pair must be written from exactly one place (sendDetach)",
        )
    }

    @Test
    fun `the detach key exists only in a GNU Screen tab`() {
        val keyboard = source("TerminalKeyboard.kt")
        val gate = block(keyboard, "if (session.isScreenSession) {")
        assertNotNull(gate, "the utility row has no isScreenSession gate")
        assertTrue(
            gate!!.text.contains("key_label_detach"),
            "the Detach key must be added INSIDE the isScreenSession gate: in a plain shell " +
                "tab C-a d is readline's beginning-of-line plus a stray 'd'",
        )
        // The key must not also be added outside the gate (a second, ungated copy).
        val copies = occurrences(keyboard, "key_label_detach")
        assertEquals(1, copies.size, "exactly one Detach key, and it is the gated one")
    }

    /**
     * The pad is composed once for the ACTIVE tab, so a confirmation state that is only a
     * boolean outlives a tab change: the question asked about one tab can then be answered
     * about another, writing C-a d into a session the user never asked about (or a stray
     * "d" into a plain shell tab). Clearing the flag in a `LaunchedEffect(session)` does not
     * close that window either - an effect runs after the composition that scheduled it, so
     * the stale dialog still paints one frame against the new session. The state has to hold
     * the SESSION, and the dialog has to exist only while that session is the one on screen.
     */
    @Test
    fun `the keyboard's confirmation belongs to one session`() {
        val keyboard = source("TerminalKeyboard.kt")
        assertTrue(
            keyboard.contains("mutableStateOf<SshTermSession?>(null)"),
            "the pending confirmation must be able to say which session it was opened for",
        )
        assertTrue(
            !keyboard.contains("mutableStateOf(false)"),
            "a bare boolean is the bug: it outlives the tab it belongs to",
        )
        assertTrue(
            keyboard.contains("detachTarget = session"),
            "the Detach key hands over the session it is looking at",
        )
        val gate = block(keyboard, "if (detachTarget === session && session.isScreenSession) {")
        assertNotNull(gate, "the confirmation is not gated on the session it was opened for")
        assertTrue(
            gate!!.text.contains("DetachConfirmation("),
            "the confirmation must live INSIDE that gate: drawn outside it, it can be " +
                "answered against whatever session happens to be on screen",
        )
    }

    /**
     * The four files that name the detach action are the whole path from the guarded call
     * site to the remote command: the row that asks, the view model that runs it, the
     * command builder and the SSH call. A fifth name means a fifth way to detach - a
     * notification action, a terminal-tab menu - and the only question that matters then
     * is whether it asks first, which is what this test forces someone to answer.
     */
    @Test
    fun `nothing else in the app knows how to detach`() {
        val main = File(findRepoRoot(), "app/src/main/java")
        val names = main.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".kt") }
            .filter { it.readText().contains("detachSession", ignoreCase = true) }
            .map { it.name }
            .toList()
            .sorted()
        assertEquals(
            listOf(
                "OverviewScreen.kt",
                "OverviewViewModel.kt",
                "ScreenCommands.kt",
                "ScreenSessionBlocks.kt",
                "SshClient.kt",
                "TerminalLaunchPanel.kt",
                "TerminalScreen.kt",
            ),
            names,
            "detach must stay reachable only through the guarded row and the guarded keyboard " +
                "- the Overview and the launcher only hand the action to that row; a new file " +
                "that can detach has to be shown to ask first, not just listed here",
        )
    }

    // ---- helpers -------------------------------------------------------------

    /**
     * The brace-balanced body opened by the first occurrence of [marker] (which ends at
     * the opening brace), so something can be shown to live INSIDE a block rather than
     * merely somewhere in the same file.
     */
    private fun block(source: String, marker: String): Block? {
        val start = source.indexOf(marker)
        if (start < 0) return null
        val open = source.indexOf('{', start)
        if (open < 0) return null
        var depth = 0
        for (i in open..source.lastIndex) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        return Block((open + 1)..(i - 1), source.substring(open + 1, i))
                    }
                }
            }
        }
        return null
    }

    /** A block's source span and its text. */
    private data class Block(val range: IntRange, val text: String)

    /**
     * The whole first call written by [marker] (which ends at its opening paren), balanced
     * over the argument list rather than stopping at the first lambda inside it. Using the
     * call rather than a brace block keeps the check true whatever order the named
     * arguments are written in: the first `{` after `DetachConfirmation(` happens to be
     * its confirm button today, and would be some other callback after a reorder.
     * Line comments and string literals are skipped so a stray paren in one of them
     * cannot end the scan early.
     */
    private fun call(source: String, marker: String): Block? {
        val open = source.indexOf(marker)
        if (open < 0) return null
        var depth = 0
        var at = open + marker.length - 1
        var inString = false
        var inComment = false
        while (at <= source.lastIndex) {
            val char = source[at]
            when {
                inComment -> if (char == '\n') inComment = false
                inString ->
                    when {
                        char == '\\' -> at++
                        char == '"' -> inString = false
                    }
                char == '/' && source.getOrNull(at + 1) == '/' -> {
                    inComment = true
                    at++
                }
                char == '"' -> inString = true
                char == '(' -> depth++
                char == ')' -> {
                    depth--
                    if (depth == 0) return Block(open..at, source.substring(open, at + 1))
                }
            }
            at++
        }
        return null
    }

    /** Index of every occurrence of [needle] in [source]. */
    private fun occurrences(source: String, needle: String): List<Int> {
        val out = mutableListOf<Int>()
        var at = source.indexOf(needle)
        while (at >= 0) {
            out += at
            at = source.indexOf(needle, at + needle.length)
        }
        return out
    }

    private fun findRepoRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (File(dir, "app/src/main").isDirectory &&
                (File(dir, "settings.gradle.kts").isFile || File(dir, "settings.gradle").isFile)
            ) {
                return dir
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("could not locate the repository root from ${File("").absolutePath}")
    }
}
