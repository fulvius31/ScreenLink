package com.sangiorgisrl.screenlink.ui.screens

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * "Open the file I just copied" is a call site: the row has to hand the job id to the
 * view model, and the view model has to build the one Intent shape that works on a
 * document the app does not own.
 *
 * Neither half is visible to a behavioural test. Rewiring the button to
 * `context.startActivity(...)` inside the composable, or dropping the read grant from
 * the Intent, leaves every other test green and breaks on the device: the viewer is
 * refused the file it was just handed, or the app crashes with FileUriExposedException.
 * Same reasoning as [DetachGuardTest] and
 * [com.sangiorgisrl.screenlink.ssh.KeyGenerationGuardTest], so these are source scans.
 *
 * What is pinned:
 *  - the row asks [com.sangiorgisrl.screenlink.transfer.OpenableFile] whether there is
 *    a file behind it before drawing the button, and the tap goes to `onOpen`;
 *  - the screen itself has no Intent and no startActivity: the decision and the Intent
 *    live in one place, next to the queue that owns the rows;
 *  - the Intent is ACTION_VIEW on that URI with a transient read grant (the document
 *    belongs to the picked folder's provider) and a new task (the caller is an
 *    Application context, where startActivity without it throws);
 *  - the type is asked from the extension AND from the document's own provider, and every
 *    candidate is tried;
 *  - "no app can open this" is caught, not crashed, and so is a folder permission that went
 *    away on the way to opening the file;
 *  - the navigation graph really wires the button to the view model.
 */
class TransfersOpenGuardTest {

    private val repoRoot: File by lazy { findRepoRoot() }

    private fun source(path: String): String {
        val file = File(repoRoot, path)
        assertTrue(file.isFile, "missing $path")
        return file.readText()
    }

    private val screen = "app/src/main/java/com/sangiorgisrl/screenlink/ui/screens/TransfersScreen.kt"
    private val viewModel = "app/src/main/java/com/sangiorgisrl/screenlink/ui/viewmodel/TransfersViewModel.kt"
    private val activity = "app/src/main/java/com/sangiorgisrl/screenlink/MainActivity.kt"

    @Test
    fun `the scan is not vacuous`() {
        // Every assertion below is a positive one over a named file, so a moved file
        // fails loudly - but the file list is also what makes "no Intent here" mean
        // anything, so check the files are the ones being guarded.
        assertTrue(source(screen).contains("fun TransfersScreen("), "the guard must see the queue screen")
        assertTrue(source(viewModel).contains("class TransfersViewModel"), "the guard must see the queue view model")
    }

    @Test
    fun `the row only offers to open a row that has a file behind it`() {
        val text = source(screen)
        // One rule, asked once per row: the same helper the view model asks before it
        // builds the Intent. A row that draws an Open button with nothing behind it is
        // a button that crashes.
        assertTrue(
            text.contains("OpenableFile.uriFor(job)"),
            "the row must decide with OpenableFile.uriFor, the same rule the view model uses",
        )
        assertTrue(text.contains("canOpen ->"), "the Open button must be gated on that decision")
        assertTrue(text.contains("onOpen = { onOpen(job.id) }"), "the tap must pass the row's id")
        assertTrue(text.contains("R.string.files_open_file"), "the button must be labelled for a screen reader")
    }

    @Test
    fun `the screen does not learn how to build the intent`() {
        val text = source(screen)
        // The Intent belongs next to the queue that owns the rows, so the decision
        // cannot drift apart from the button that offers it.
        for (forbidden in listOf("startActivity", "Intent(", "ACTION_VIEW")) {
            assertTrue(!text.contains(forbidden), "the queue screen grew its own export path; found $forbidden")
        }
    }

    @Test
    fun `the view model asks the same question and grants the read it needs`() {
        val text = source(viewModel)
        assertTrue(text.contains("Intent(Intent.ACTION_VIEW)"), "opening a copied file is an ACTION_VIEW")
        assertTrue(
            text.contains("OpenableFile.uriFor(job)"),
            "the view model must re-check the row: it can have been cleared between the tap and here",
        )
        // The document is owned by the picked folder's provider, not by this app. Without
        // the transient grant the viewer is refused the file it was just handed.
        assertTrue(
            text.contains("FLAG_GRANT_READ_URI_PERMISSION"),
            "a SAF document needs a transient read grant or the viewer cannot open it",
        )
        // Called from an Application context: without this, startActivity throws.
        assertTrue(text.contains("FLAG_ACTIVITY_NEW_TASK"), "no Activity is in hand here")
        assertTrue(text.contains("catch (_: ActivityNotFoundException)"), "no viewer for that type is normal")
        assertTrue(text.contains("files_error_no_app_for_file"), "and it has to be said in words")
    }

    /**
     * The provider, not this app, owns the document - so it can refuse the handover
     * (revoked folder grant) or stop recognizing the URI (file moved or deleted in the
     * files app). Both arrive as exceptions on the way to opening a file the row says is
     * there, and an uncaught one is a crash.
     */
    @Test
    fun `losing the document on the way to opening it is said, not crashed`() {
        val text = source(viewModel)
        assertTrue(
            text.contains("catch (_: SecurityException)"),
            "a revoked folder grant or a provider that refuses the handover must not crash the app",
        )
        assertTrue(
            text.contains("catch (_: IllegalArgumentException)"),
            "a URI the provider no longer recognizes must not crash the app either",
        )
        assertTrue(
            text.contains("files_error_cannot_open_file"),
            "and the user gets words they can act on, not a silent nothing",
        )
        // Both new catches have to say something: a catch that swallows the failure leaves
        // the row looking exactly as it did before the tap.
        assertEquals(
            2,
            Regex("files_error_cannot_open_file").findAll(text).count(),
            "each of the two failure paths must report the failure",
        )
    }

    /**
     * The extension and the provider can disagree about what the document is: a folder that
     * refused the type it was asked for stored it as octet-stream, and an intent naming a
     * type nobody registered for finds no viewer for a file that opens fine.
     */
    @Test
    fun `the type is asked from the provider too, and every candidate is tried`() {
        val text = source(viewModel)
        assertTrue(
            text.contains("contentResolver.getType(uri)"),
            "the document's own provider is the authority on what it is",
        )
        assertTrue(
            text.contains("OpenableFile.intentTypes(job.fileName, providerType)"),
            "the order of the candidates is the shared rule, not something the view model invents",
        )
        assertTrue(
            text.contains("setDataAndType(uri, type)"),
            "each candidate gets its own attempt",
        )
        // Reading the provider's type can itself fail; that must not lose the attempt that
        // the extension guess would still have made.
        assertTrue(
            text.contains("runCatching { app.contentResolver.getType(uri) }"),
            "asking the provider for its type must never be the thing that breaks the open",
        )
        // ...and the question is asked OFF the main thread. It is a ContentResolver query -
        // a binder call into whichever app owns the picked folder - and a SAF root backed by
        // cloud storage answers only after a round trip, so a tap that waits on it is an ANR
        // on the way to opening a file. The regex pins the ORDER, not just the presence: the
        // query has to sit inside the IO block, and the Activity still starts on main.
        assertTrue(
            Regex(
                "withContext\\(Dispatchers\\.IO\\)\\s*\\{\\s*runCatching\\s*\\{\\s*" +
                    "app\\.contentResolver\\.getType\\(uri\\)",
            ).containsMatchIn(text),
            "the provider must be asked on an IO thread, not on the one that drew the row",
        )
        assertTrue(
            text.contains("viewModelScope.launch"),
            "and the open itself still happens on the main thread, where starting an Activity belongs",
        )
    }

    @Test
    fun `the queue screen is wired to the view model`() {
        val text = source(activity)
        assertTrue(
            text.contains("onOpen = vm::openCopiedFile"),
            "the route must hand the row's id to the view model, not to anything else",
        )
    }

    private fun findRepoRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (File(dir, "app/src/main").isDirectory) return dir
            dir = dir.parentFile
        }
        throw IllegalStateException("could not locate the repository root from ${File("").absolutePath}")
    }
}
