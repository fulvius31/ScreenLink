package com.sangiorgisrl.screenlink.transfer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Which queue row may offer "open the file I just copied", and with what type.
 *
 * The Intent itself is Android's and cannot be unit tested; these two answers can,
 * and they are where the feature goes wrong in practice - a row that offers to open
 * a document the queue already deleted, or an upload row that opens the file the app
 * READ on the way out, or a viewer that is handed a URI it cannot read. The second
 * answer is now a LIST rather than one type: the extension guess and the provider's own
 * type can disagree, and the row has to be able to try both.
 */
class OpenableFileTest {

    private fun job(
        direction: TransferDirection,
        status: TransferStatus,
        localUri: String,
        fileName: String = "plan.pdf",
    ) = TransferStore.Job(
        id = "g1-1",
        groupId = "g1",
        direction = direction,
        connectionId = 42L,
        connectionName = "Lab server",
        fileName = fileName,
        desiredName = fileName,
        remotePath = "/srv/uploads/$fileName",
        localUri = localUri,
        localDirUri = if (direction == TransferDirection.Download) DEVICE_DIR else null,
        totalBytes = 500L,
        status = status,
    )

    @Test
    fun `a finished download offers the document it wrote`() {
        val job = job(TransferDirection.Download, TransferStatus.Completed, DOC)
        assertEquals(DOC, OpenableFile.uriFor(job))
    }

    @Test
    fun `an upload row never offers the file the app read`() {
        // Its localUri is the SOURCE - a file on the way out, not the file the row is
        // about. Opening it would show the user something other than what they copied.
        assertNull(OpenableFile.uriFor(job(TransferDirection.Upload, TransferStatus.Completed, DOC)))
    }

    @Test
    fun `a download that did not finish has nothing to open`() {
        // The queue deleted the half-written document, so the URI the row might have
        // carried points at a name that no longer exists.
        for (status in listOf(
            TransferStatus.Queued,
            TransferStatus.Running,
            TransferStatus.Failed,
            TransferStatus.Cancelled,
        )) {
            assertNull(OpenableFile.uriFor(job(TransferDirection.Download, status, DOC)), "$status offered a file")
        }
    }

    @Test
    fun `a row with no document, or one that is not a document, is not openable`() {
        val blank = job(TransferDirection.Download, TransferStatus.Completed, "")
        assertNull(OpenableFile.uriFor(blank))
        // ACTION_VIEW with a file:// URI throws FileUriExposedException on every device
        // this app supports, so a URI that is not a document is not openable here.
        val filePath = job(TransferDirection.Download, TransferStatus.Completed, "file:///storage/emulated/0/plan.pdf")
        assertNull(OpenableFile.uriFor(filePath))
    }

    @Test
    fun `the intent names the type the file really is`() {
        // Naming the type is what makes the system offer a viewer that can read the
        // file; an extension this app does not know gets the type the document was
        // created with, which is still honest.
        assertEquals("application/pdf", OpenableFile.mimeType("plan.pdf"))
        assertEquals("text/plain", OpenableFile.mimeType("notes.TXT"))
        assertEquals("application/gzip", OpenableFile.mimeType("backup.2026-11-03.tar.gz"))
        assertEquals(SafMime.OCTET_STREAM, OpenableFile.mimeType("plan.qqq"))
        assertEquals(SafMime.OCTET_STREAM, OpenableFile.mimeType("LICENSE"))
    }

    @Test
    fun `the type comes from the name the row shows`() {
        // A collision renames the row ("plan (1).pdf"); the viewer must be chosen for
        // the name the user will actually find, which is the row's own name.
        val job = job(
            TransferDirection.Download,
            TransferStatus.Completed,
            DOC,
            fileName = "plan (1).pdf",
        )
        assertEquals("application/pdf", OpenableFile.mimeType(job.fileName))
    }

    @Test
    fun `the provider's own type is offered when the extension guess finds no viewer`() {
        // A folder that refused the type it was asked for stored the document as
        // octet-stream. An intent naming text/markdown then matches no installed app even
        // though the file opens happily - so the provider's answer is the second attempt.
        assertEquals(
            listOf("text/markdown", SafMime.OCTET_STREAM),
            OpenableFile.intentTypes("notes.md", SafMime.OCTET_STREAM),
        )
        // The guess goes FIRST: it names what the file is, which is what makes a PDF open
        // in a PDF viewer rather than in a file manager.
        assertEquals(
            listOf("application/pdf", "text/plain"),
            OpenableFile.intentTypes("plan.pdf", "text/plain"),
        )
    }

    @Test
    fun `the candidate list is never empty and never repeats itself`() {
        // The caller walks the list and stops at the first type an app accepts, so an empty
        // list would open nothing at all and a repeat would ask the same question twice.
        assertEquals(listOf(SafMime.OCTET_STREAM), OpenableFile.intentTypes("plan.qqq", null))
        assertEquals(listOf(SafMime.OCTET_STREAM), OpenableFile.intentTypes("LICENSE", SafMime.OCTET_STREAM))
        assertEquals(listOf("application/pdf"), OpenableFile.intentTypes("plan.pdf", "application/pdf"))
        for (providerType in listOf(null, "", "   ", "*/*")) {
            val types = OpenableFile.intentTypes("plan.pdf", providerType)
            assertTrue(types.isNotEmpty(), "no candidate for providerType=$providerType")
            assertEquals(types.distinct(), types, "repeated candidate for providerType=$providerType")
        }
    }

    @Test
    fun `a provider type is offered as it stands, never rewritten`() {
        // The app never reinterprets what the provider said: it puts its own guess in front
        // (the type that names the right viewer) and passes the provider's answer through
        // unchanged as the fallback.
        assertEquals(
            listOf(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                SafMime.OCTET_STREAM,
            ),
            OpenableFile.intentTypes("report.docx", SafMime.OCTET_STREAM),
        )
        assertEquals(
            listOf("application/pdf", "application/whatever-this-folder-calls-it"),
            OpenableFile.intentTypes("plan.pdf", "application/whatever-this-folder-calls-it"),
        )
    }

    private companion object {
        const val DOC = "content://docs/doc1"
        const val DEVICE_DIR = "content://device/downloads"
    }
}
