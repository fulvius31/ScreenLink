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

    /**
     * Reads the outer file header only. Throws [ConnectionImportException]
     * when the bytes cannot be a ScreenLink export this build can read at all,
     * so the caller fails on a wrong file before asking for a passphrase.
     */
    fun inspect(text: String): ImportFileKind {
        val root = try {
            JSONObject(text)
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
        val root = try {
            JSONObject(documentJson)
        } catch (e: Exception) {
            throw ConnectionImportException(ImportFileProblem.NOT_A_SCREENLINK_FILE, e)
        }
        requireFamily(root)

        val connectionsArray = root.optJSONArray("connections")
            ?: throw ConnectionImportException(ImportFileProblem.MALFORMED)
        val keysArray = root.optJSONArray("keys")
            ?: throw ConnectionImportException(ImportFileProblem.MALFORMED)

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
        val port = json.optInt("port", -1)
        if (port !in 1..65535) {
            throw ConnectionImportException(ImportFileProblem.MALFORMED)
        }
        // The screen session name ends up inside shell quoting on the server,
        // so control characters are stripped here rather than trusted.
        val screenSessionName = json.optString("screenSessionName")
            .let(ConnectionValidation::sanitizeSessionName)
            .takeIf { it.isNotEmpty() }
        val password = json.optString("password").takeIf { it.isNotEmpty() }
        val refs = json.optJSONArray("keys") ?: JSONArray()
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
        return ImportKey(
            id = id,
            name = name,
            // A missing tag degrades to "unknown", which the keys UI already
            // renders as the generic badge; it is metadata, never a secret.
            keyAlgo = json.optString("keyAlgo").trim().takeIf { it.isNotEmpty() } ?: "unknown",
            publicKey = json.optString("publicKey").trim().takeIf { it.isNotEmpty() },
            privateKey = json.optString("privateKey").takeIf { it.isNotEmpty() },
            passphrase = json.optString("passphrase").takeIf { it.isNotEmpty() },
        )
    }
}