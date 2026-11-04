package com.sangiorgisrl.screenlink.ui.screens

import java.io.File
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
 *  - "no app can open this" is caught, not crashed;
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
