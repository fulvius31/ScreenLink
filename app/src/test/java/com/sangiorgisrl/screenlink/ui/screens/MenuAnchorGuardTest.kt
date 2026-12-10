package com.sangiorgisrl.screenlink.ui.screens

import java.io.File
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A menu anchor and a clickable widget must never share one composable.
 *
 * This one is measured, not remembered. In the resolved material3 artifact (1.3.2)
 * `Modifier.menuAnchor(type)` does not merely record bounds: the scope hands
 * `expandable()` to the modifier chain, and `expandable()` adds TWO things -
 *  - a `semantics { onClick = onExpandedChange }`, and
 *  - a `pointerInput` whose body is `awaitFirstDown(pass = Initial)`, then
 *    `waitForUpOrCancellation(pass = Initial)`, then `onExpandedChange()`;
 * the anchor type is consulted only to decide whether the DOWN is consumed
 * (`SecondaryEditable`), never whether that pointer handler exists. So the anchor taps
 * the widget itself, on the Initial pass, and flips the box's `expanded`.
 *
 * A button already answers that same tap: its own click handler fires afterwards, on
 * the Main pass. Two handlers, one tap, one boolean: open then closed, in the same
 * gesture. The widget looks like a button, dims like a button, and does nothing at all
 * - with no message, because from the app's point of view both handlers did their job.
 * That is exactly how the queue screen's "Copy files" button went dead.
 *
 * The safe half of the rule is why nothing else in this app broke: every other anchor
 * is a read-only [androidx.compose.material3.OutlinedTextField], which has no click
 * handler of its own to duplicate the tap.
 *
 * Compose behaviour is invisible to a behavioural JVM test and there is no instrumentation
 * runner here, so - as in [TransfersOpenGuardTest], [DetachGuardTest] and
 * [com.sangiorgisrl.screenlink.ssh.KeyGenerationGuardTest] - the pin is a source scan.
 */
class MenuAnchorGuardTest {

    private val screens = "app/src/main/java/com/sangiorgisrl/screenlink/ui/screens"

    /**
     * Widgets that answer a tap themselves. A menu anchor on one of these flips the
     * menu twice per tap and the menu never opens.
     */
    private val clickableWidgets = setOf(
        "Button",
        "FilledTonalButton",
        "OutlinedButton",
        "TextButton",
        "ElevatedButton",
        "IconButton",
        "FloatingActionButton",
        "ExtendedFloatingActionButton",
        "SmallFloatingActionButton",
        "SegmentedButton",
        "FilterChip",
        "AssistChip",
        "InputChip",
        "SuggestionChip",
        "Card",
    )

    /** Widgets that take the tap for the anchor and have no click handler of their own. */
    private val anchoredWidgets = setOf("OutlinedTextField", "TextField")

    @Test
    fun `the scan is not vacuous`() {
        // The rule is "every anchor in the app is on a safe widget", so an empty scan
        // would pass it by accident. The app really does use anchored dropdowns.
        val anchors = anchorSites()
        assertTrue(anchors.isNotEmpty(), "no menuAnchor call site found: the scan is not looking at the app")
        assertTrue(
            anchors.any { (file, _) -> file.contains("NewAgentSessionScreen") },
            "the agent screen's pickers are the pattern that works; the scan must see them",
        )
        assertTrue(
            anchors.any { (file, _) -> file.contains("FilesScreen") },
            "the files screen's connection picker is the same pattern; the scan must see it",
        )
        // ...and every one of them is on the safe list, which is what keeps the rule
        // meaningful rather than a wish.
        for ((file, host) in anchors) {
            assertTrue(
                host !in clickableWidgets,
                "$file anchors its menu on $host, which answers the tap itself: the menu would be " +
                    "opened and closed by one gesture and the button would go dead",
            )
            assertTrue(
                host in anchoredWidgets,
                "$file anchors its menu on $host, which is not a widget known to have no click " +
                    "handler of its own - check it, then add it to the list if it really has none",
            )
        }
    }

    /**
     * The queue screen's start-copy button: a FAB that opens a two-item menu. It cannot
     * be anchored, so the menu is a plain one and the button owns the state.
     */
    @Test
    fun `the queue's start-copy button owns its own menu`() {
        val text = source("$screens/TransfersScreen.kt")
        assertTrue(text.contains("fun StartCopyFab("), "the guard must see the start-copy button")
        for (forbidden in listOf("menuAnchor(", "ExposedDropdownMenuBox(", "ExposedDropdownMenu(")) {
            assertTrue(!text.contains(forbidden), "the queue screen anchored its button again; found $forbidden")
        }
        // One handler, on the button, and the menu reads the same boolean.
        assertTrue(
            Regex("onClick\\s*=\\s*\\{\\s*expanded\\s*=\\s*!expanded\\s*\\}").containsMatchIn(text),
            "the button has to be the one that opens the menu",
        )
        assertTrue(
            text.contains("DropdownMenu(\n            expanded = expanded,"),
            "the menu has to follow the same boolean the button writes",
        )
        // The two directions are still the two jobs they were, and both still hand over.
        assertTrue(text.contains("onStartCopy(TransferDirection.Upload)"), "sending files up is one of the two jobs")
        assertTrue(
            text.contains("onStartCopy(TransferDirection.Download)"),
            "copying files down is the other",
        )
        assertTrue(text.contains("R.string.transfers_start_copy"), "and the button keeps its label")
    }

    /**
     * Each `menuAnchor(` with the composable that carries it, found by walking up from
     * the anchor to the nearest enclosing call at a shallower indent.
     */
    private fun anchorSites(): List<Pair<String, String>> {
        val host = Regex("""^\s*([A-Z]\w*)\s*\(""")
        val sites = mutableListOf<Pair<String, String>>()
        for (file in File(repoRoot, screens).listFiles().orEmpty().filter { it.name.endsWith(".kt") }) {
            val lines = file.readLines()
            lines.forEachIndexed { index, line ->
                if (!line.contains("menuAnchor(")) return@forEachIndexed
                val indent = line.takeWhile(Char::isWhitespace).count()
                var carrier = "<none>"
                for (previous in index - 1 downTo 0) {
                    val before = lines[previous]
                    if (!before.contains('(')) continue
                    val beforeIndent = before.takeWhile(Char::isWhitespace).count()
                    if (beforeIndent >= indent) continue
                    val match = host.find(before) ?: continue
                    carrier = match.groupValues[1]
                    break
                }
                sites += file.name to carrier
            }
        }
        return sites
    }

    private val repoRoot: File by lazy { findRepoRoot() }

    private fun source(path: String): String {
        val file = File(repoRoot, path)
        assertTrue(file.isFile, "missing $path")
        return file.readText()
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
