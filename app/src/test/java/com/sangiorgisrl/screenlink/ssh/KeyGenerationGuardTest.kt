package com.sangiorgisrl.screenlink.ssh

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Generating a key is a new way to create the app's most sensitive artifact, so the guard
 * is about the PATH the secret takes, not about the bytes: it must be validated before it
 * is stored, stored only through the repository that encrypts with the Keystore, never
 * written to a file, and never handed to the clipboard (only the public half is).
 *
 * Those are all call sites, and a call site is exactly what a behavioural test cannot
 * notice: rewiring the generate button to persist straight, or adding a "copy private key"
 * button, leaves every other test green. Same reasoning as
 * [com.sangiorgisrl.screenlink.ssh.SshCallPathTest] and
 * [com.sangiorgisrl.screenlink.ui.screens.DetachGuardTest], so these are source scans.
 */
class KeyGenerationGuardTest {

    private val mainDir: File by lazy { File(findRepoRoot(), "app/src/main") }

    private val sources: List<File> by lazy {
        // Both source-set layouts: an empty scan would make every "no offender here"
        // assertion below pass by accident, so never assume the layout - see the
        // `the scan is not vacuous` test.
        listOf("java", "kotlin")
            .map { File(mainDir, it) }
            .filter { it.isDirectory }
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" } }
            .toList()
    }

    private fun relative(file: File) =
        file.relativeTo(mainDir).path.replace(File.separatorChar, '/')

    private fun source(path: String): String {
        val file = File(mainDir, path)
        assertTrue(file.isFile, "missing $path")
        return file.readText()
    }

    @Test
    fun `the scan is not vacuous`() {
        // Every guard below is a negative assertion over this list. If the source root moved
        // and the walk found nothing, all of them would go green while protecting nothing.
        assertTrue(sources.size > 50, "the scan only found ${sources.size} Kotlin files")
        assertTrue(
            sources.any { relative(it).endsWith("ssh/SshKeyGenerator.kt") },
            "the scan must actually see the generator it is guarding",
        )
    }

    @Test
    fun `only the key form can mint a key`() {
        val users = sources.filter { it.readText().contains("SshKeyGenerator") }
            .map { relative(it) }
            .filter { it != "java/com/sangiorgisrl/screenlink/ssh/SshKeyGenerator.kt" }
            .sorted()
        assertEquals(
            listOf("java/com/sangiorgisrl/screenlink/ui/viewmodel/KeyFormViewModel.kt"),
            users,
            "a generated key has to go through the form's KeyValidation + saveKey path; " +
                "another caller would be free to store one without either",
        )
    }

    @Test
    fun `the form still validates before it stores, generated or pasted`() {
        val form = source("java/com/sangiorgisrl/screenlink/ui/viewmodel/KeyFormViewModel.kt")
        assertTrue(
            form.contains("KeyValidation.validate("),
            "the save path must keep validating, or a generated key bypasses the same check a pasted one gets",
        )
        assertTrue(
            form.contains("repository.saveKey("),
            "the only way a key reaches storage is the repository, which encrypts it first",
        )
    }

    @Test
    fun `nothing but the repository writes key material to storage`() {
        val allowed = setOf(
            "java/com/sangiorgisrl/screenlink/data/ConnectionRepository.kt",
            "java/com/sangiorgisrl/screenlink/data/SshKeyEntity.kt",
            "java/com/sangiorgisrl/screenlink/data/SshKeyDao.kt",
        )
        val offenders = sources
            .filterNot { relative(it) in allowed }
            .filter { file ->
                val text = file.readText()
                text.contains("SshKeyEntity(") || text.contains("keyDao.insert")
            }
            .map { relative(it) }
        assertTrue(
            offenders.isEmpty(),
            "key material would skip the Keystore encryption in ConnectionRepository.saveKey: $offenders",
        )
    }

    @Test
    fun `the generator never touches the filesystem or a log`() {
        val generator = source("java/com/sangiorgisrl/screenlink/ssh/SshKeyGenerator.kt")
        for (forbidden in listOf("File(", "FileOutputStream", "writeText", "writeBytes", "println", "Log.")) {
            assertTrue(
                !generator.contains(forbidden),
                "a generated private key must exist only in memory and then encrypted in Room; found $forbidden",
            )
        }
    }

    @Test
    fun `the generate button goes through the view model guard`() {
        val form = source("java/com/sangiorgisrl/screenlink/ui/screens/KeyFormScreen.kt")
        // generate() is the guard: it refuses to run without a name and asks before it
        // overwrites a pasted PEM. Wiring the button to anything else skips both.
        assertTrue(
            form.contains("onClick = viewModel::generate,"),
            "the generate button must call generate(), not save() and not generateNow()",
        )
        // And the only way past the overwrite prompt is the dialog's own confirm button.
        assertTrue(
            form.contains("onClick = viewModel::confirmGenerate"),
            "the overwrite confirmation must be what proceeds, so it cannot be bypassed",
        )
    }

    @Test
    fun `generating still asks about the two things that can go wrong`() {
        val form = source("java/com/sangiorgisrl/screenlink/ui/viewmodel/KeyFormViewModel.kt")
        // No name means an unlabelled line in someone's authorized_keys; a non-blank PEM
        // means the user's only copy of a working key is about to be overwritten.
        assertTrue(
            form.contains("state.name.isBlank()"),
            "generate() must still refuse to run without a key name",
        )
        assertTrue(
            form.contains("state.privateKey.isNotBlank()"),
            "generate() must still stop for confirmation before overwriting a pasted PEM",
        )
        // Generating replaces BOTH fields, so a form holding only a pasted .pub has to be
        // warned as well - the dialog body promises exactly that.
        assertTrue(
            form.contains("state.publicKey.isNotBlank()"),
            "generate() must also stop when only the public key field is filled",
        )
    }

    @Test
    fun `only the public half is ever copied out of the form`() {
        val form = source("java/com/sangiorgisrl/screenlink/ui/screens/KeyFormScreen.kt")
        // Positive half: the generated public line really is offered for copying.
        val clipboardWrites = Regex("newPlainText\\(([^)]*)\\)").findAll(form).map { it.groupValues[1] }.toList()
        assertEquals(1, clipboardWrites.size, "exactly one clipboard write is expected, got $clipboardWrites")
        assertTrue(
            clipboardWrites.all { "publicKey" in it && "privateKey" !in it },
            "the clipboard may only ever carry the public key, got $clipboardWrites",
        )
        // Negative half: the private PEM is read out of the form state exactly once - into
        // its own editable field. No copy, no share, no export next to it. This guards what
        // THE APP does with the secret; the field itself is an ordinary editable text field
        // (a user must be able to inspect and fix a pasted PEM), so a user can always select
        // and copy their own key out of it. The copy in README/strings says exactly that.
        val privateReads = Regex("state\\.privateKey").findAll(form).count()
        assertEquals(
            1,
            privateReads,
            "the private PEM must stay inside its text field; a second read is a copy or an export",
        )
        for (forbidden in listOf("Intent", "share(", "File(")) {
            assertTrue(
                !form.contains(forbidden),
                "the key form must not grow an export path for the private PEM; found $forbidden",
            )
        }
    }

    /**
     * A generated pair is TWO fields plus a label, and each one can go stale on its own:
     * the private PEM replaced by hand while the `.pub` stays, the key renamed while the
     * `.pub` still carries the old name, a passphrase typed before the generation and then
     * stored against a PEM that ignores it. None of those is visible to a test of the
     * generator, which is why they are pinned at the state transitions here.
     */
    @Test
    fun `a generated pair cannot go stale under the user's hands`() {
        val form = source("java/com/sangiorgisrl/screenlink/ui/viewmodel/KeyFormViewModel.kt")
        // Editing the private half invalidates the public one. Hiding the card is not
        // enough: save() persists whatever the public FIELD holds, so the stale generated
        // `.pub` would be stored beside a PEM it does not belong to.
        assertTrue(
            form.contains("publicKey = if (publicIsGenerated) \"\" else state.publicKey"),
            "editing the private PEM must clear a public key that came from the same generation",
        )
        // The label at the end of the `.pub` line is the key's name, so renaming the key has
        // to rename the line the user is about to paste on the server.
        assertTrue(
            form.contains("SshKeyGenerator.relabelComment(generated, value)"),
            "the generated public line must follow the key's name",
        )
        // The CARD follows the name, not only the field: it is the line that belongs to the
        // private half in the form, so it stays labelled with the right key even after the
        // public field was edited by hand. The field itself only follows while it still holds
        // that generated line - a `.pub` the user typed keeps its own label.
        assertTrue(
            form.contains("generatedPublicKey = relabeled"),
            "the generated card must follow the key's name",
        )
        assertTrue(
            form.contains("publicKey = if (state.publicKey == generated) relabeled else state.publicKey"),
            "a public line the user typed themselves must keep its own label",
        )
        // A generated PEM is unencrypted inside (the Keystore encrypts what gets stored), so
        // a passphrase typed before generating protects nothing and must not be stored.
        assertTrue(
            form.contains("passphrasePlain = if (s.generatedPublicKey != null) \"\" else s.passphrase"),
            "a passphrase the PEM ignores must not be stored with a generated key",
        )
        // The overwrite dialog's confirm button calls generateNow() directly, so the guards
        // cannot live only in generate(): a second activation would be a second generation,
        // and a name cleared in between would mint an unlabelled key.
        val now = block(form, "private fun generateNow() {")
        assertNotNull(now, "the view model has no generateNow() to guard")
        assertTrue(now!!.contains("generating -> return"), "generateNow must refuse a second generation")
        assertTrue(now.contains("name.isBlank() ->"), "generateNow must refuse an unlabelled key")
    }

    @Test
    fun `the form says a generated key has no passphrase and cannot start a second generation`() {
        val screen = source("java/com/sangiorgisrl/screenlink/ui/screens/KeyFormScreen.kt")
        assertTrue(
            screen.contains("enabled = state.generatedPublicKey == null"),
            "the passphrase field must be closed while the key in the form is a generated one",
        )
        assertTrue(
            screen.contains("R.string.keyform_passphrase_generated"),
            "and the reason has to be said in words, not only greyed out",
        )
        val confirm = block(screen, "confirmButton = {")
        assertNotNull(confirm, "the overwrite dialog has no confirm button")
        assertTrue(
            confirm!!.contains("enabled = !state.generating"),
            "confirming again while a generation is in flight would start a second one",
        )
    }

    /**
     * The brace-balanced body opened by the first occurrence of [marker], so something can
     * be shown to live INSIDE a function or a block rather than merely somewhere in the
     * same file - the same shape as the guard in
     * [com.sangiorgisrl.screenlink.ui.screens.DetachGuardTest].
     */
    private fun block(source: String, marker: String): String? {
        val start = source.indexOf(marker)
        if (start < 0) return null
        val open = source.indexOf('{', start)
        if (open < 0) return null
        var depth = 0
        for (at in open..source.lastIndex) {
            when (source[at]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open + 1, at)
                }
            }
        }
        return null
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
