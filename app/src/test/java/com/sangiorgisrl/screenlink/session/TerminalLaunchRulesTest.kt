package com.sangiorgisrl.screenlink.session

import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.session.TerminalLaunchRules.Half
import com.sangiorgisrl.screenlink.session.TerminalLaunchRules.MODE_ATTACH
import com.sangiorgisrl.screenlink.session.TerminalLaunchRules.MODE_CREATE
import com.sangiorgisrl.screenlink.session.TerminalLaunchRules.MODE_SHELL
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * What a tap in the Terminal tab's launcher means, and what the panel has to show, as one
 * rule per question: which half a stored session belongs to, whether the server's session
 * list is worth a tunnel, what a GNU Screen name may be, and what a row from the recent
 * list replays.
 *
 * These are the parts of that screen a JVM test can hold: they read nothing but their
 * arguments, so the difference between "attach", "create" and "replay a stored row" -
 * requests that look alike and do different things to the server - is pinned without a
 * device.
 */
class TerminalLaunchRulesTest {

    @Test
    fun `a stored session belongs to the half that can explain it`() {
        assertEquals(Half.Screen, TerminalLaunchRules.halfOf(MODE_CREATE))
        assertEquals(Half.Screen, TerminalLaunchRules.halfOf(MODE_ATTACH))
        assertEquals(Half.Shell, TerminalLaunchRules.halfOf(MODE_SHELL))
        // A row whose mode field names nothing this release knows must not open a panel
        // that cannot say what it is about to do. The plain shell is the safe reading,
        // and it is the same one RecentSessions applies while decoding such a row.
        assertEquals(Half.Shell, TerminalLaunchRules.halfOf(""))
        assertEquals(Half.Shell, TerminalLaunchRules.halfOf("reboot"))
    }

    @Test
    fun `no server picked means no tunnel and no GNU Screen list`() {
        // Dialling a server to fill a panel nobody asked for is the bug: the bar's Terminal
        // item lands here with nothing chosen, and a tunnel authenticates, can raise a
        // host-key question, and spends one of the server's MaxSessions.
        assertFalse(TerminalLaunchRules.probeWanted(connectionId = -1L, half = Half.Screen))
        assertFalse(TerminalLaunchRules.probeWanted(connectionId = 0L, half = Half.Screen))
        // The plain-shell half never probes: the shell it starts IS the connection, so a
        // second one opened just to list sessions would sit unused behind it.
        assertFalse(TerminalLaunchRules.probeWanted(connectionId = 7L, half = Half.Shell))
        assertTrue(TerminalLaunchRules.probeWanted(connectionId = 7L, half = Half.Screen))
    }

    @Test
    fun `a shell tap means a plain shell, with nothing to attach`() {
        val args = TerminalLaunchRules.shellArgs()
        assertEquals(MODE_SHELL, args.mode)
        assertNull(args.sessionName)
    }

    @Test
    fun `attach and create are different requests`() {
        // A row from the server's list: that session is there, so attach to it.
        val attach = TerminalLaunchRules.attachArgs("work")
        assertEquals(MODE_ATTACH, attach.mode)
        assertEquals("work", attach.sessionName)

        // Typed in: created when missing, so a name that is new opens a session instead of
        // answering with a server error the user cannot act on.
        val create = TerminalLaunchRules.createArgs("work")
        assertNotNull(create)
        assertEquals(MODE_CREATE, create!!.mode)
        assertEquals("work", create.sessionName)
    }

    /**
     * A name `screen` would refuse must never become a create request. The reason is not
     * the server's error message: [LiveTerminalStore.buildTerminalScreenCommand] answers
     * null for an unusable name, and a null command means the tab opens as a PLAIN SHELL -
     * the user believes they are inside their GNU Screen session while their keystrokes go
     * somewhere else. The shared name field filters what can be typed; this is the same
     * rule on the way out, where a JVM test can see it.
     */
    @Test
    fun `a name screen would refuse never becomes a create request`() {
        assertNull(TerminalLaunchRules.createArgs(""))
        assertNull(TerminalLaunchRules.createArgs("   "))
        assertNull(TerminalLaunchRules.createArgs("work screen")) // spaces: screen's own limit
        assertNull(TerminalLaunchRules.createArgs("wo/rd"))
        assertNull(TerminalLaunchRules.createArgs("a".repeat(65))) // NAME_REGEX caps at 64
        assertNotNull(TerminalLaunchRules.createArgs("a".repeat(64)))
        assertNotNull(TerminalLaunchRules.createArgs("dev_2.1-x"))
    }

    @Test
    fun `a recent row replays its own kind, and a lost session becomes a plain shell`() {
        val shell = TerminalLaunchRules.recentArgs(MODE_SHELL, "left-over")
        assertEquals(MODE_SHELL, shell.mode)
        // A plain shell has no session to attach to, so a name left in the row must not
        // turn the tap into a GNU Screen request.
        assertNull(shell.sessionName)

        val attach = TerminalLaunchRules.recentArgs(MODE_ATTACH, "work")
        assertEquals(MODE_ATTACH, attach.mode)
        assertEquals("work", attach.sessionName)

        val create = TerminalLaunchRules.recentArgs(MODE_CREATE, "work")
        assertEquals(MODE_CREATE, create.mode)
        assertEquals("work", create.sessionName)

        // A row whose session has since been killed on the server: replaying "attach"
        // would open a panel that cannot attach, so the row falls back to the plain shell.
        val lost = TerminalLaunchRules.recentArgs(MODE_ATTACH, null)
        assertEquals(MODE_SHELL, lost.mode)
        assertNull(lost.sessionName)
        assertEquals(MODE_SHELL, TerminalLaunchRules.recentArgs(MODE_CREATE, "  ").mode)

        // A row written by a future release, or edited by hand.
        val unknown = TerminalLaunchRules.recentArgs("teleport", "work")
        assertEquals(MODE_SHELL, unknown.mode)
        assertNull(unknown.sessionName)
    }

    @Test
    fun `one wording names what a session is, everywhere`() {
        // The terminal tabs, the launcher's half chooser and the recent rows all describe a
        // session with these two strings; a second wording would let them drift.
        assertEquals(R.string.home_mode_shell, TerminalLaunchRules.kindLabel(MODE_SHELL))
        assertEquals(R.string.home_mode_screen, TerminalLaunchRules.kindLabel(MODE_CREATE))
        assertEquals(R.string.home_mode_screen, TerminalLaunchRules.kindLabel(MODE_ATTACH))
        assertEquals(R.string.home_mode_shell, TerminalLaunchRules.kindLabel("nonsense"))
        // The two labels are genuinely different resources: comparing one against itself
        // would pass even if kindLabel always answered the same one.
        assertTrue(R.string.home_mode_shell != R.string.home_mode_screen)
    }
}
