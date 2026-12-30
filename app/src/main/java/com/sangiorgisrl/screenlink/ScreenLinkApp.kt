package com.sangiorgisrl.screenlink

import android.content.Context
import android.app.Application
import com.sangiorgisrl.screenlink.data.ConnectionDatabase
import com.sangiorgisrl.screenlink.data.ConnectionRepository
import com.sangiorgisrl.screenlink.data.RoomTransactionRunner
import com.sangiorgisrl.screenlink.diagnostics.CrashLogger
import com.sangiorgisrl.screenlink.i18n.AppLocale
import com.sangiorgisrl.screenlink.net.ConnectivityMonitor
import com.sangiorgisrl.screenlink.settings.SettingsStore
import com.sangiorgisrl.screenlink.ssh.SshAlgorithmPolicy
import com.sangiorgisrl.screenlink.ssh.SshClient
import com.sangiorgisrl.screenlink.ssh.HostKeyTrustPrompt
import com.sangiorgisrl.screenlink.ssh.SshConnector
import com.sangiorgisrl.screenlink.agent.AgentAdapterFactory
import com.sangiorgisrl.screenlink.agent.AgentScreenChannel
import com.sangiorgisrl.screenlink.agent.AgentSessionStore
import com.sangiorgisrl.screenlink.transfer.ContentLocalFiles
import com.sangiorgisrl.screenlink.transfer.SftpTransportFactory
import com.sangiorgisrl.screenlink.transfer.ShareInbox
import com.sangiorgisrl.screenlink.transfer.TransferForeground
import com.sangiorgisrl.screenlink.transfer.TransferProgressService
import com.sangiorgisrl.screenlink.transfer.TransferStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.Security

class ScreenLinkApp : Application() {

    val database: ConnectionDatabase by lazy { ConnectionDatabase.getInstance(this) }
    val repository: ConnectionRepository by lazy {
        ConnectionRepository(
            database.connectionDao(),
            database.sshKeyDao(),
            transactionRunner = RoomTransactionRunner(database),
        )
    }
    val sshClient: SshClient by lazy { SshClient() }

    /**
     * The phone's network path, watched once for the whole process.
     *
     * Every holder of a long-lived SSH transport needs the same answer to the same
     * question - "is the network this socket was dialled over still the network the
     * phone is using?" - and a per-screen or per-service listener would answer it at
     * different moments and disagree. The routing rules are in
     * [com.sangiorgisrl.screenlink.net.NetworkPath]; this is only the reading.
     */
    val connectivity: ConnectivityMonitor by lazy { ConnectivityMonitor(this) }

    /** The user's network-aware SSH preferences (VPN-safe mode, post-quantum on Wi-Fi). */
    val settings: SettingsStore by lazy { SettingsStore(this) }

    /**
     * The first-contact host-key question, answered by whichever screen is on
     * screen (see [com.sangiorgisrl.screenlink.ssh.HostKeyTrustPrompt]).
     */
    val hostKeyTrustPrompt: HostKeyTrustPrompt by lazy { HostKeyTrustPrompt() }

    /**
     * Connect + host-key pin policy in one place (terminal, overview, transfers).
     * Every connection in the app is started through this object: the trust policy
     * is only worth having if there is exactly one way to connect.
     */
    val sshConnector: SshConnector by lazy {
        SshConnector(
            ssh = sshClient,
            rebindFingerprint = { id, host, port, expectedPriorFingerprint, fingerprint ->
                repository.rebindFingerprint(
                    id,
                    host,
                    port,
                    expectedPriorFingerprint,
                    fingerprint,
                )
            },
            confirmation = hostKeyTrustPrompt,
        )
    }

    /**
     * Application-lifetime scope for work that must not die with a screen: file
     * copies and the copies staged from the share sheet.
     */
    val appScope: CoroutineScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }

    // --- AI agents (Codex / Claude Code / OpenCode) ---------------------------
    /** Persisted metadata + normalized transcript; live transports live in the service. */
    val agents: AgentSessionStore by lazy {
        AgentSessionStore(this).also { store ->
            // The store cannot open SSH itself, but deleting a session that is
            // already disconnected must still stop the harness running detached
            // on the host (its Screen session, holders and secret file).
            store.remoteTerminator = terminate@ { session ->
                val connection = repository.getSshConnection(session.connectionId)
                    ?: return@terminate
                val keys = repository.getSshKeysForConnection(session.connectionId)
                val jsch = sshConnector.connect(connection, keys)
                try {
                    AgentScreenChannel(sshClient, jsch, session.id).kill()
                } finally {
                    runCatching { jsch.disconnect() }
                }
            }
        }
    }
    val agentAdapters: AgentAdapterFactory by lazy { AgentAdapterFactory(sshClient) }

    // --- file transfer ("scp") ------------------------------------------------
    val localFiles: ContentLocalFiles by lazy { ContentLocalFiles(this) }
    val transferTransports: SftpTransportFactory by lazy { SftpTransportFactory(sshConnector) }

    /**
     * The live copy queue. Application-scoped on purpose (like
     * [com.sangiorgisrl.screenlink.session.LiveTerminalStore]): a copy halfway
     * through a large file survives rotation, navigation and the user peeking at
     * another screen.
     */
    val transfers: TransferStore by lazy {
        TransferStore(repository, localFiles, transferTransports, appScope, transferForeground)
    }

    /**
     * What the queue calls the moment work lands in it: put the process under a
     * foreground service so the system cannot reclaim it halfway through a file.
     *
     * Started from the UI thread that queued the copy (Android 12+ only allows a
     * foreground-service start while the app is visible), and it stops itself again
     * once the queue is idle - see [TransferProgressService].
     */
    val transferForeground: TransferForeground by lazy {
        TransferForeground { runCatching { TransferProgressService.start(this) } }
    }

    /**
     * Apply the app's own language before any resource is read. On Android 13+ the
     * platform already injected it (wrap() is a no-op); on 8.1-12 this is the only
     * place a language choice can take effect.
     */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(AppLocale.wrap(base))
    }

    override fun onCreate() {
        super.onCreate()
        // Keep the last crash locally so "Send diagnostics" has something useful
        // to attach. Nothing is uploaded automatically.
        CrashLogger.install(this)
        bootstrapCryptoAndSsh()
        // A share-sheet grant cannot outlive the process, so staged copies left
        // behind by an earlier run are unreachable garbage in the cache.
        ShareInbox.pruneStaged(this)
        // Same for staged exports: a share chooser that was dismissed leaves
        // the encrypted envelope behind, and it must not linger between runs.
        runCatching { java.io.File(cacheDir, "exports").deleteRecursively() }
        // Persisted read/write grants are scoped to an in-process transfer queue.
        // A new process has none, so anything left over from the previous run is a
        // permission held for nothing. This runs before any screen can take a new
        // grant, which avoids racing a startup cleanup against a fresh folder pick.
        localFiles.releaseAllGrants()
        // Start watching the network path before anything can open a tunnel: a network
        // handover this app does not notice is a tunnel it can never bring back.
        connectivity.start()
    }

    private fun bootstrapCryptoAndSsh() {
        // Register BouncyCastle so SSH ciphers/kexes missing from the stock Android
        // provider (e.g. chacha20-poly1305, curve25519) can still be negotiated.
        try {
            Security.insertProviderAt(BouncyCastleProvider(), 1)
        } catch (_: Throwable) {
            // BouncyCastle unavailable - stock providers will still cover common ciphers.
        }

        // JSch's defaults are modern except for its MAC list, which still offers
        // HMAC-SHA1. Pin the complete algorithm policy before any session exists;
        // servers that cannot negotiate these algorithms are refused rather than
        // silently downgraded. See ssh/SshAlgorithmPolicy.kt.
        SshAlgorithmPolicy.apply()
    }
}
