package com.sangiorgisrl.screenlink

import java.io.File
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The release build is shrunk, so the only thing protecting the parts of the app
 * that are reached by NAME rather than by code is `app/proguard-rules.pro`.
 *
 * A shrinker failure in this app does not show up as a build error: it shows up as
 * the first SSH connection failing on a user's phone, because JSch resolves its
 * algorithm table and BouncyCastle resolves its JCA engine classes through
 * `Class.forName`. These checks exist so deleting a rule breaks the build instead.
 */
class ReleaseHardeningTest {

    private val repoRoot: File by lazy { findRepoRoot() }

    @Test
    fun `the release build actually runs the shrinker`() {
        val gradle = File(repoRoot, "app/build.gradle.kts").readText()
        val release = gradle.substringAfter("release {").substringBefore("    }")
        assertTrue(
            release.contains("isMinifyEnabled = true"),
            "release must be minified, otherwise dead code ships in the dex",
        )
    }

    @Test
    fun `the rules keep the classes that are resolved by name`() {
        val rules = File(repoRoot, "app/proguard-rules.pro").readText()
        // JSch: algorithm name -> implementation class, resolved at connect time.
        assertTrue(
            rules.contains("-keep class com.jcraft.jsch.**"),
            "JSch resolves its ciphers/kexes by class name; they must not be shrunk away",
        )
        // BouncyCastle: a JCA provider is a registry of class names.
        assertTrue(
            rules.contains("-keep class org.bouncycastle.jce.provider.BouncyCastleProvider"),
            "the JCA provider is looked up by the platform, not by our code",
        )
        assertTrue(
            rules.contains("-keep class org.bouncycastle.jcajce.provider."),
            "the provider's engine classes are instantiated reflectively by name",
        )
    }

    @Test
    fun `release-only tooling is not shipped`() {
        val gradle = File(repoRoot, "app/build.gradle.kts").readText()
        assertFalse(
            gradle.contains("implementation(\"androidx.compose.ui:ui-tooling\")"),
            "ui-tooling adds an exported PreviewActivity; keep it debug-only",
        )
        assertTrue(gradle.contains("debugImplementation(\"androidx.compose.ui:ui-tooling\")"))
    }

    @Test
    fun `ssh dependencies and algorithm policy stay secure`() {
        val gradle = File(repoRoot, "app/build.gradle.kts").readText()
        assertTrue(gradle.contains("com.github.mwiede:jsch:2.28.8"))
        assertTrue(gradle.contains("org.bouncycastle:bcprov-jdk18on:1.86"))
        val app = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/ScreenLinkApp.kt",
        ).readText()
        assertTrue(
            app.contains("SshAlgorithmPolicy.apply()"),
            "the app must apply the one shared SSH policy before connecting",
        )
        val policy = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/ssh/SshAlgorithmPolicy.kt",
        ).readText()
        assertTrue(policy.contains("mac.s2c"))
        // The comment may mention the removed algorithm; inspect only the MAC
        // constant that is actually handed to JSch.
        val macConstant = policy.substringAfter("private const val MACS")
            .substringBefore("fun apply()")
        assertFalse(
            macConstant.contains("hmac-sha1", ignoreCase = true),
            "JSch's default SHA-1 MACs must be removed, not re-enabled",
        )
    }

    @Test
    fun `ssh identities are scoped to one connection`() {
        val sshClient = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/ssh/SshClient.kt",
        ).readText()
        assertTrue(
            sshClient.contains("private val jschFactory: () -> JSch = { JSch() }"),
            "a shared JSch would make every connection offer every saved key",
        )
        assertTrue(sshClient.contains("val jsch = newJschForConnection()"))
        assertTrue(sshClient.contains("jsch.addIdentity("))
        assertFalse(sshClient.contains("private val jsch: JSch = JSch()"))
    }

    @Test
    fun `cancelled connects cannot orphan a live session`() {
        val connector = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/ssh/SshConnector.kt",
        ).readText()
        assertTrue(connector.contains("AtomicReference<Session?>"))
        assertTrue(connector.contains("opened.get()?.let"))
    }

    @Test
    fun `terminal cleanup disconnects the transport on every close path`() {
        val terminal = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/ssh/SshTermSession.kt",
        ).readText()
        assertTrue(terminal.contains("cleanupTransport()"))
        assertTrue(terminal.contains("channel.disconnect()"))
        assertTrue(terminal.contains("channel.session.disconnect()"))
        assertTrue(terminal.contains("writer.shutdownNow()"))

        val service = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/session/TerminalSessionService.kt",
        ).readText()
        assertTrue(
            service.contains("shutdown()"),
            "the terminal service must not remove a runner while its transport is alive",
        )
    }

    @Test
    fun `screen listing forces the C locale and surfaces real failures`() {
        val screen = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/ssh/ScreenCommands.kt",
        ).readText()
        assertTrue(screen.contains("LC_ALL=C screen"))
        assertTrue(screen.contains("object ScreenListing"))
        assertTrue(screen.contains("throw ScreenListingException"))
    }

    @Test
    fun `remote OSC 52 cannot replace the clipboard`() {
        val emulator = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/terminal/emulator/TerminalEmulator.kt",
        ).readText()
        assertFalse(emulator.contains("session.onCopyTextToClipboard(clipboardText)"))
        assertTrue(emulator.contains("OSC 52 clipboard write ignored"))
    }

    @Test
    fun `host pins are cleared when the endpoint changes`() {
        val repository = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/data/ConnectionRepository.kt",
        ).readText()
        // The rule lives in one named function rather than inline in `save`, so no
        // other write path can invent its own version of "did the endpoint move" -
        // and so a holder of a live SSH transport can ask the same question.
        assertTrue(repository.contains("internal fun pinSurvives("))
        assertTrue(repository.contains("serverFingerprint = pinSurvives("))
        assertTrue(repository.contains("transactionRunner.inTransaction"))
    }

    @Test
    fun `sftp uploads prefer an atomic no-replace commit`() {
        val transport = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/transfer/SftpTransport.kt",
        ).readText()
        assertTrue(transport.contains("SftpCommitPolicy.commit"))
        assertTrue(transport.contains("channel.hardlink("))
    }

    @Test
    fun `download folder grants are released with finished rows`() {
        val store = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/transfer/TransferStore.kt",
        ).readText()
        assertTrue(store.contains("retainDownloadFolder"))
        assertTrue(store.contains("releaseWriteGrant(folder)"))
        assertTrue(store.contains("releaseReadGrant(folder)"))
    }

    @Test
    fun `save paths handle failures off the main thread`() {
        val connection = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/ui/viewmodel/ConnectionFormViewModel.kt",
        ).readText()
        assertTrue(connection.contains("err_save_failed"))
        assertTrue(connection.contains("catch (e: Exception)"))

        val key = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/ui/viewmodel/KeyFormViewModel.kt",
        ).readText()
        assertTrue(key.contains("SaveOutcome.Failed"))
        assertTrue(key.contains("repository.saveKey("))
        // Generation and save run on an injected IO dispatcher; the public
        // (Application) constructor is what binds it to Dispatchers.IO.
        assertTrue(key.contains("withContext(io)"))
        assertTrue(key.contains("Dispatchers.IO"))
    }

    @Test
    fun `instrumented serialization versions are aligned`() {
        val gradle = File(repoRoot, "app/build.gradle.kts").readText()
        assertTrue(gradle.contains("kotlinx-serialization-core:1.8.1"))
        assertTrue(gradle.contains("kotlinx-serialization-json:1.8.1"))
    }

    @Test
    fun `ci installs the sdk the app actually compiles against`() {
        val ci = File(repoRoot, ".github/workflows/ci.yml").readText()
        val release = File(repoRoot, ".github/workflows/release.yml").readText()
        for (workflow in listOf(ci, release)) {
            assertTrue(
                workflow.contains("platforms;android-36"),
                "CI must install the platform named by compileSdk 36",
            )
            assertTrue(
                workflow.contains("build-tools;36.0.0"),
                "CI must install the build-tools used by the release checks",
            )
        }
        assertTrue(release.contains("build-tools/36.0.0/aapt"))
        // No signing key is checked in any more: each runner signs with AGP's own
        // debug key, so there is no fixed certificate digest to pin. Guard the new
        // invariant - a workflow that pins a digest or names a .p12 would mean a
        // checked-in key is creeping back in.
        for (workflow in listOf(ci, release)) {
            assertFalse(
                workflow.contains(".p12"),
                "no workflow may name a checked-in keystore",
            )
            assertFalse(
                workflow.contains("verify --print-certs"),
                "there is no fixed certificate digest to pin any more",
            )
        }
    }

    @Test
    fun `leftover saf grants are cleared and folder grants are released`() {
        val local = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/transfer/ContentLocalFiles.kt",
        ).readText()
        assertTrue(local.contains("fun releaseAllGrants()"))
        assertTrue(local.contains("FLAG_GRANT_READ_URI_PERMISSION"))
        assertTrue(local.contains("FLAG_GRANT_WRITE_URI_PERMISSION"))

        val app = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/ScreenLinkApp.kt",
        ).readText()
        assertTrue(app.contains("localFiles.releaseAllGrants()"))

        val files = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/ui/viewmodel/FilesViewModel.kt",
        ).readText()
        assertTrue(files.contains("downloadRowsUsing(previous)"))
        assertTrue(files.contains("local.releaseReadGrant(previous)"))
        assertTrue(files.contains("local.releaseWriteGrant(previous)"))
    }

    @Test
    fun `secret byte copies are zeroed and key logging hides printable keys`() {
        val sshClient = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/ssh/SshClient.kt",
        ).readText()
        assertTrue(sshClient.contains("privateKeyBytes.fill(0)"))
        assertTrue(sshClient.contains("passphraseBytes?.fill(0)"))

        val validation = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/ssh/KeyValidation.kt",
        ).readText()
        assertTrue(validation.contains("keyBytes.fill(0)"))
        assertTrue(validation.contains("passBytes?.fill(0)"))

        val terminal = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/terminal/view/TerminalView.kt",
        ).readText()
        assertTrue(terminal.contains("event.isPrintingKey"))
        assertTrue(terminal.contains("keyLogCode(keyCode, event)"))
        assertFalse(
            terminal.contains("keyCode=\$keyCode"),
            "a printable hardware key code would put typed text in logcat",
        )
    }

    @Test
    fun `agent transports are foreground services and never use a PTY`() {
        val manifest = File(repoRoot, "app/src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:name=\".session.AgentSessionService\""))
        assertTrue(
            manifest.substringAfter("android:name=\".session.AgentSessionService\"")
                .substringBefore("/>")
                .contains("foregroundServiceType=\"dataSync\""),
        )

        val agentSources = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/agent",
        ).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(agentSources.isNotEmpty())
        assertFalse(
            agentSources.any { it.readText().contains("TerminalEmulator") },
            "the agent UI must consume structured events, not terminal screen rows",
        )
        assertFalse(
            agentSources.any { it.readText().contains("ScreenCommands") },
            "agent sessions must not be driven through GNU Screen",
        )
        val ssh = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/ssh/SshClient.kt",
        ).readText()
        assertTrue(ssh.contains("fun openExecChannel("))
        assertTrue(ssh.contains("pty: Boolean = false"))
    }

    @Test
    fun `OpenCode loopback HTTP is the only cleartext exception`() {
        val manifest = File(repoRoot, "app/src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\""))
        val config = File(
            repoRoot,
            "app/src/main/res/xml/network_security_config.xml",
        ).readText()
        assertTrue(config.contains("<base-config cleartextTrafficPermitted=\"false\" />"))
        assertTrue(config.contains("127.0.0.1"))
        assertTrue(config.contains("localhost"))
    }

    @Test
    fun `agent logs are UUID-scoped JSONL with rotation and deletion`() {
        val store = File(
            repoRoot,
            "app/src/main/java/com/sangiorgisrl/screenlink/agent/AgentSessionStore.kt",
        ).readText()
        assertTrue(store.contains("UUID.fromString"))
        assertTrue(store.contains("MAX_LOG_BYTES"))
        assertTrue(store.contains(".jsonl"))
        assertTrue(store.contains("fun delete("))
        assertTrue(store.contains("logFile(sessionId).delete()"))
        assertTrue(store.contains("AgentEventCodec.toJson"))
    }

    @Test
    fun `nothing looks resources up by name`() {
        // Resource shrinking is only safe while every resource reference is a real
        // code reference. `getIdentifier` is how that guarantee silently breaks.
        val offenders =
            File(repoRoot, "app/src/main/java").walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                .filter { it.readText().contains("getIdentifier(") }
                .map { it.relativeTo(repoRoot).path }
                .toList()
        assertTrue(offenders.isEmpty(), "getIdentifier defeats resource shrinking: $offenders")
    }

    private fun findRepoRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (File(dir, "app/build.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        throw IllegalStateException("could not locate the repository root from ${File("").absolutePath}")
    }
}
