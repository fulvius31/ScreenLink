package com.sangiorgisrl.screenlink.ui

import com.sangiorgisrl.screenlink.transfer.TransferDirection
import com.sangiorgisrl.screenlink.transfer.transferDirectionOf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The copy screen's route arguments.
 *
 * The queue screen can start a copy, and it says which direction; the spelling of
 * that direction is written by [Routes.files] and read back by
 * [transferDirectionOf]. The pair has to agree, or the button that says "copy to
 * server" opens the screen on "copy to device" - a wrong answer nobody notices
 * until a file lands in the wrong place.
 */
class FilesRouteTest {

    @Test
    fun `the route declares both optional arguments`() {
        // An argument missing from the pattern is a navigation failure at tap time,
        // not a compile error.
        assertTrue(Routes.FILES.contains("connectionId={connectionId}"))
        assertTrue(Routes.FILES.contains("mode={mode}"))
        assertEquals("files", Routes.FILES_BASE)
    }

    @Test
    fun `a direction written by the route builder is read back unchanged`() {
        for (direction in TransferDirection.entries) {
            val url = Routes.files(id = 7L, mode = direction)
            val modeArg = url.substringAfter("&mode=", "")
            assertEquals(
                direction,
                transferDirectionOf(modeArg),
                "$url spells a direction the parser does not accept",
            )
        }
    }

    @Test
    fun `every argument the url sets is one the route pattern declares`() {
        // A query name that the graph does not declare is simply ignored by the
        // navigator: the screen then silently uses its default. Checking the names
        // against the pattern catches the typo a compiler cannot see.
        val declared = Regex("\\{([A-Za-z]+)}")
            .findAll(Routes.FILES)
            .map { it.groupValues[1] }
            .toSet()
        assertEquals(setOf("connectionId", "mode"), declared)
        for (url in listOf(Routes.files(), Routes.files(7L, TransferDirection.Download))) {
            val given = url.substringAfter('?', "").split('&').map { it.substringBefore('=') }.toSet()
            assertEquals(declared, given, "$url sets arguments the graph does not declare")
        }
    }

    @Test
    fun `no direction still spells the argument, with an empty value`() {
        // The share sheet and the connection overview have no opinion about the
        // direction. They get the empty value rather than a missing argument, so the
        // screen's own default decides and no URL depends on how the navigator treats
        // an optional argument it was never given.
        assertEquals("files?connectionId=-1&mode=", Routes.files())
        assertEquals("files?connectionId=7&mode=", Routes.files(id = 7L))
        assertNull(transferDirectionOf(null))
        assertNull(transferDirectionOf(""))
    }

    @Test
    fun `a borrowed or hand-typed direction is accepted leniently but never invented`() {
        assertEquals(TransferDirection.Upload, transferDirectionOf(" upload "))
        assertEquals(TransferDirection.Upload, transferDirectionOf("UPLOAD"))
        assertEquals(TransferDirection.Download, transferDirectionOf("Download"))
        // Anything else is not a direction: falling back to the default is honest,
        // guessing "download" because the string looked close is not.
        assertNull(transferDirectionOf("upload;rm"))
        assertNull(transferDirectionOf("both"))
    }
}
