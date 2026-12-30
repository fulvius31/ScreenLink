package com.sangiorgisrl.screenlink.export

import com.sangiorgisrl.screenlink.data.ConnectionValidation
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reads and validates a [ConnectionExportFormat] document - the import half of
 * the export feature, keyed off the same [ConnectionExportFormat.FORMAT_ID]
 * and version the writer stamps.
 *
 * Parsing is strict on purpose: a document this app wrote always carries every
 * field it checks for, so anything missing, blank, out of range or dangling is
 * a damaged or foreign file and is rejected whole rather than half-imported.
 * One rejection per user-facing meaning:
 *  - [ImportFileProblem.NOT_A_SCREENLINK_FILE]: not JSON, or not this family;
 *  - [ImportFileProblem.UNSUPPORTED_VERSION]: right family, wrong version;
 *  - [ImportFileProblem.MALFORMED]: right family and version, broken content.
 */

/** Why an import file cannot be used; one user-facing meaning each. */
enum class ImportFileProblem {
    NOT_A_SCREENLINK_FILE,
    UNSUPPORTED_VERSION,
    MALFORMED,
    TOO_LARGE,
}

/** A file that is not a readable ScreenLink export; see [ImportFileProblem]. */
class ConnectionImportException(
    val problem: ImportFileProblem,
    cause: Throwable? = null,
) : Exception("The import file cannot be read ($problem).", cause)

/** What the outer file is, without decrypting anything. */
sealed interface ImportFileKind {
    /** A plain document: [ConnectionImportFormat.parse] can read it directly. */
    data object Plain : ImportFileKind

    /**
     * An encrypted envelope: [ExportCrypto.open] with the user's passphrase
     * must run before [ConnectionImportFormat.parse] sees the content.
     */
    data object Sealed : ImportFileKind
}

/** One connection as parsed from an export document. */
data class ImportConnection(
    val displayName: String,
    val username: String,
    val host: String,
    val port: Int,
    val screenSessionName: String?,
    val password: String?,
    /** Local key ids (see [ImportKey.id]); all resolve inside the document. */
    val keyIds: List<Long>,
)

/** One SSH key as parsed from an export document. */
data class ImportKey(
    /** Local id (1-based position in the document's keys list). */
    val id: Long,
    val name: String,
    /** The stable type tag the exporting device captured ("openssh", "ec", ...). */
    val keyAlgo: String,
    val publicKey: String?,
    val privateKey: String?,
    val passphrase: String?,
)

/** A validated import document: connections and the keys they reference. */
data class ImportDocument(
    val connections: List<ImportConnection>,
    val keys: List<ImportKey>,
)

object ConnectionImportFormat {

    /** Bound on the decoded document; the reader also caps raw bytes before UTF-8 decode. */
    const val MAX_DOCUMENT_CHARS = 8 * 1024 * 1024
    const val MAX_CONNECTIONS = 500
    const val MAX_KEYS = 1_000
    const val MAX_TEXT_FIELD_CHARS = 16_384
    const val MAX_SECRET_FIELD_CHARS = 1_048_576
    const val MAX_KEY_ALGO_CHARS = 128

    /**
     * Reads the outer file header only. Throws [ConnectionImportException]
     * when the bytes cannot be a ScreenLink export this build can read at all,
     * so the caller fails on a wrong file before asking for a passphrase.
     */
    fun inspect(text: String): ImportFileKind {
        if (text.length > MAX_DOCUMENT_CHARS) {
            throw ConnectionImportException(ImportFileProblem.TOO_LARGE)
        }
        if (ExportJsonGuard.exceedsDepth(text)) {
            throw ConnectionImportException(ImportFileProblem.MALFORMED)
        }
        val root = try {
            JSONObject(text)
        } catch (e: StackOverflowError) {
            throw ConnectionImportException(ImportFileProblem.MALFORMED, e)
        } catch (e: Exception) {
            throw ConnectionImportException(ImportFileProblem.NOT_A_SCREENLINK_FILE, e)
        }
        requireFamily(root)
        return if (root.optBoolean("encrypted", false)) {
            ImportFileKind.Sealed
        } else {
            ImportFileKind.Plain
        }
    }

    /** Parses a PLAIN document (an envelope's content, already opened). */
    fun parse(documentJson: String): ImportDocument {
        if (documentJson.length > MAX_DOCUMENT_CHARS) {
            throw ConnectionImportException(ImportFileProblem.TOO_LARGE)
        }
        if (ExportJsonGuard.exceedsDepth(documentJson)) {
            throw ConnectionImportException(ImportFileProblem.MALFORMED)
        }
        val root = try {
            JSONObject(documentJson)
        } catch (e: StackOverflowError) {
            throw ConnectionImportException(ImportFileProblem.MALFORMED, e)
        } catch (e: Exception) {
            throw ConnectionImportException(ImportFileProblem.NOT_A_SCREENLINK_FILE, e)
        }
        requireFamily(root)

        val connectionsArray = root.optJSONArray("connections")
            ?: throw ConnectionImportException(ImportFileProblem.MALFORMED)
        val keysArray = root.optJSONArray("keys")
            ?: throw ConnectionImportException(ImportFileProblem.MALFORMED)
        if (connectionsArray.length() > MAX_CONNECTIONS ||
            keysArray.length() > MAX_KEYS
        ) {
            throw ConnectionImportException(ImportFileProblem.TOO_LARGE)
        }

        val keys = (0 until keysArray.length()).map { index ->
            parseKey(keysArray.getJSONObject(index))
        }
        // Two entries may not share a local id: connections point at keys by
        // it, so a duplicate would make the reference ambiguous.
        val seenIds = mutableSetOf<Long>()
        keys.forEach { key ->
            if (!seenIds.add(key.id)) {
                throw ConnectionImportException(ImportFileProblem.MALFORMED)
            }
        }
        val knownKeyIds = keys.mapTo(HashSet()) { it.id }

        val connections = (0 until connectionsArray.length()).map { index ->
            parseConnection(connectionsArray.getJSONObject(index), knownKeyIds)
        }
        return ImportDocument(connections = connections, keys = keys)
    }

    private fun requireFamily(root: JSONObject) {
        if (root.optString("format") != ConnectionExportFormat.FORMAT_ID) {
            throw ConnectionImportException(ImportFileProblem.NOT_A_SCREENLINK_FILE)
        }
        if (root.optInt("version", -1) != ConnectionExportFormat.VERSION) {
            throw ConnectionImportException(ImportFileProblem.UNSUPPORTED_VERSION)
        }
    }

    private fun parseConnection(json: JSONObject, knownKeyIds: Set<Long>): ImportConnection {
        val displayName = json.optString("displayName").trim()
        val username = json.optString("username").trim()
        val host = json.optString("host").trim()
        if (displayName.isEmpty() || username.isEmpty() || host.isEmpty()) {
            throw ConnectionImportException(ImportFileProblem.MALFORMED)
        }
        if (displayName.length > MAX_TEXT_FIELD_CHARS ||
            username.length > MAX_TEXT_FIELD_CHARS ||
            host.length > MAX_TEXT_FIELD_CHARS
        ) {
            throw ConnectionImportException(ImportFileProblem.TOO_LARGE)
        }
        val port = json.optInt("port", -1)
        if (port !in 1..65535) {
            throw ConnectionImportException(ImportFileProblem.MALFORMED)
        }
        // The screen session name ends up inside shell quoting on the server,
        // so control characters are stripped here rather than trusted.
        val screenSessionName = json.optString("screenSessionName")
            .let(ConnectionValidation::sanitizeSessionName)
            .takeIf { it.isNotEmpty() }
            ?.also {
                if (it.length > MAX_TEXT_FIELD_CHARS) {
                    throw ConnectionImportException(ImportFileProblem.TOO_LARGE)
                }
            }
        val password = json.optString("password")
            .takeIf { it.isNotEmpty() }
            ?.also {
                if (it.length > MAX_SECRET_FIELD_CHARS) {
                    throw ConnectionImportException(ImportFileProblem.TOO_LARGE)
                }
            }
        val refs = json.optJSONArray("keys") ?: JSONArray()
        if (refs.length() > MAX_KEYS) {
            throw ConnectionImportException(ImportFileProblem.TOO_LARGE)
        }
        val keyIds = (0 until refs.length()).map { index ->
            val id = refs.optLong(index, -1)
            if (id !in knownKeyIds) {
                // A reference to a key the document does not carry is damage or
                // tampering, not a connection to import key-less.
                throw ConnectionImportException(ImportFileProblem.MALFORMED)
            }
            id
        }.distinct()
        return ImportConnection(
            displayName = displayName,
            username = username,
            host = host,
            port = port,
            screenSessionName = screenSessionName,
            password = password,
            keyIds = keyIds,
        )
    }

    private fun parseKey(json: JSONObject): ImportKey {
        val id = json.optLong("id", -1)
        if (id < 1L) {
            throw ConnectionImportException(ImportFileProblem.MALFORMED)
        }
        val name = json.optString("name").trim()
        if (name.isEmpty()) {
            throw ConnectionImportException(ImportFileProblem.MALFORMED)
        }
        if (name.length > MAX_TEXT_FIELD_CHARS) {
            throw ConnectionImportException(ImportFileProblem.TOO_LARGE)
        }
        val privateKey = json.optString("privateKey").takeIf { it.isNotEmpty() }
            ?.also {
                if (it.length > MAX_SECRET_FIELD_CHARS) {
                    throw ConnectionImportException(ImportFileProblem.TOO_LARGE)
                }
            }
        // A present private half must at least look like a PEM: plain exports
        // omit it entirely, so only "present but garbage" is rejected here.
        // Full JSch parsing stays with the form path; import only stops the
        // document from storing a string that can never be a key.
        if (privateKey != null && !privateKey.trimStart().startsWith("-----BEGIN") ||
            privateKey != null && !privateKey.contains("PRIVATE KEY") ||
            privateKey != null && !privateKey.contains("-----END")
        ) {
            throw ConnectionImportException(ImportFileProblem.MALFORMED)
        }
        val keyAlgo = json.optString("keyAlgo").trim()
            .takeIf { it.isNotEmpty() } ?: "unknown"
        if (keyAlgo.length > MAX_KEY_ALGO_CHARS) {
            throw ConnectionImportException(ImportFileProblem.TOO_LARGE)
        }
        val publicKey = json.optString("publicKey").trim().takeIf { it.isNotEmpty() }
            ?.also {
                if (it.length > MAX_SECRET_FIELD_CHARS) {
                    throw ConnectionImportException(ImportFileProblem.TOO_LARGE)
                }
            }
        val passphrase = json.optString("passphrase").takeIf { it.isNotEmpty() }
            ?.also {
                if (it.length > MAX_SECRET_FIELD_CHARS) {
                    throw ConnectionImportException(ImportFileProblem.TOO_LARGE)
                }
            }
        return ImportKey(
            id = id,
            name = name,
            // A missing tag degrades to "unknown", which the keys UI already
            // renders as the generic badge; it is metadata, never a secret.
            keyAlgo = keyAlgo,
            publicKey = publicKey,
            privateKey = privateKey,
            passphrase = passphrase,
        )
    }
}