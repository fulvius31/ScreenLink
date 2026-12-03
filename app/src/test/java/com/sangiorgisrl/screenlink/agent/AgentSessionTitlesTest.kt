package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Session naming rules. The label comes from the folder, a typed name wins, and
 * nothing here may ever produce a blank or an unbounded row.
 */
class AgentSessionTitlesTest {

    @Test
    fun `the folder names the session`() {
        assertEquals("screen-on-android", AgentSessionTitles.fromWorkspace("/home/dev/projects/screen-on-android"))
        assertEquals("api", AgentSessionTitles.fromWorkspace("/srv/api/"))
        assertEquals("x", AgentSessionTitles.fromWorkspace("~/projects/x"))
    }

    @Test
    fun `home and root get honest labels`() {
        assertEquals("home", AgentSessionTitles.fromWorkspace("~/"))
        assertEquals("home", AgentSessionTitles.fromWorkspace("~"))
        assertEquals("home", AgentSessionTitles.fromWorkspace(""))
        assertEquals("/", AgentSessionTitles.fromWorkspace("/"))
    }

    @Test
    fun `normalize collapses whitespace without re-casing`() {
        assertEquals("My Session", AgentSessionTitles.normalize("  My   Session \n"))
        assertEquals("aB c", AgentSessionTitles.normalize("aB  c"))
    }

    @Test
    fun `a long name is capped, not endless`() {
        val capped = AgentSessionTitles.normalize("x".repeat(200))
        assertEquals(AgentSessionTitles.MAX_LENGTH, capped.length)
        assertTrue(capped.endsWith("\u2026"))
    }

    @Test
    fun `the model that ran last rides in the row, never in the stored name`() {
        assertEquals(
            "screen-on-android \u00b7 gpt-5",
            AgentSessionTitles.withModel("screen-on-android", "gpt-5"),
        )
        // No model yet (a session that never reported one) shows just the name.
        assertEquals("screen-on-android", AgentSessionTitles.withModel("screen-on-android", null))
        assertEquals("screen-on-android", AgentSessionTitles.withModel("screen-on-android", "   "))
        // Model ids arrive with harness whitespace, same as any other remote text.
        assertEquals("api \u00b7 gpt-5 turbo", AgentSessionTitles.withModel("  api ", " gpt-5  turbo "))
    }

    @Test
    fun `a long model is shortened, a long name is never shortened`() {
        val withLongModel = AgentSessionTitles.withModel("a".repeat(20), "m".repeat(60))
        assertEquals(AgentSessionTitles.MAX_LENGTH, withLongModel.length)
        assertTrue(withLongModel.startsWith("a".repeat(20)))
        assertTrue(withLongModel.endsWith("\u2026"))

        // A name that already fills the row keeps every character of itself and
        // drops the model: the name is what the user chose, the model is a hint.
        val longName = "n".repeat(AgentSessionTitles.MAX_LENGTH)
        assertEquals(longName, AgentSessionTitles.withModel(longName, "gpt-5"))
    }

    @Test
    fun `a typed name wins, then the folder, then the fallback`() {
        assertEquals(
            "Nightly build",
            AgentSessionTitles.resolve(custom = "Nightly build", workspace = "/srv/api", fallback = "Codex"),
        )
        assertEquals(
            "api",
            AgentSessionTitles.resolve(custom = "   ", workspace = "/srv/api", fallback = "Codex"),
        )
        // An empty workspace still labels as "home", so the harness label is a
        // last resort the current rules never reach - kept so a row can never
        // come out blank if a future rule returns "".
        assertEquals(
            "home",
            AgentSessionTitles.resolve(custom = "", workspace = "", fallback = "Codex"),
        )
    }
}
