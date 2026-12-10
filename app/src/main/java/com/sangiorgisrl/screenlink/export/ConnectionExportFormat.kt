package com.sangiorgisrl.screenlink.export

import org.json.JSONArray
import org.json.JSONObject

/**
 * The on-disk shape of a connection export, and the only code that writes it.
 *
 * The document is plain JSON so a user can read what they are keeping, and so a
 * future import feature has a stable, versioned format to evolve against:
 *
 *     {
 *       "format": "screenlink.connections",
 *       "version": 1,
 *       "encrypted": false,          // absent or false for a plain export
 *       "exportedAt": "2026-12-09T14:03:11Z",
 *       "connections": [ { displayName, username, host, port,
 *                          screenSessionName?, password?, keys: [keyId...] } ],
 *       "keys": [ { id, name, keyAlgo, publicKey?, privateKey?, passphrase? } ]
 *     }
 *
 * Two rules hold for every document:
 *  - [ExportKey.id] is a LOCAL reference (1-based position in [keys]), not the
 *    database id: connections point at keys by it, and nothing here may leak or
 *    depend on row ids from another device.
 *  - A secret field is present if-and-only-if it has a value AND the export is
 *    the encrypted kind. Plain exports carry null secrets (see
 *    [ConnectionExporter]), so the null-check alone already redacts them.
 */

/** One connection in export order. [password] is non-null only in encrypted exports. */
data class ExportConnection(
    val displayName: String,
    val username: String,
    val host: String,
    val port: Int,
    val screenSessionName: String?,
    val password: String?,
    /** Local ids (see [ExportKey.id]) of the keys attached to this connection. */
    val keyIds: List<Long>,
)

/** One attached SSH key. Secret fields are non-null only in encrypted exports. */
data class ExportKey(
    val id: Long,
    val name: String,
    val keyAlgo: String,
    val publicKey: String?,
    val privateKey: String?,
    val passphrase: String?,
)

object ConnectionExportFormat {

    /** Stable identifier of the document family; import features key off it. */
    const val FORMAT_ID = "screenlink.connections"

    /** Bump when the shape changes; readers must reject unknown versions. */
    const val VERSION = 1

    /**
     * Build the plain (inner) document. [exportedAt] is injected so tests can
     * assert exact bytes; production passes an ISO-8601 instant.
     */
    fun buildDocument(
        connections: List<ExportConnection>,
        keys: List<ExportKey>,
        exportedAt: String,
    ): String {
        val root = JSONObject()
        root.put("format", FORMAT_ID)
        root.put("version", VERSION)
        root.put("encrypted", false)
        root.put("exportedAt", exportedAt)

        root.put(
            "connections",
            JSONArray().apply {
                connections.forEach { connection -> put(connection.toJson()) }
            },
        )
        root.put(
            "keys",
            JSONArray().apply {
                keys.forEach { key -> put(key.toJson()) }
            },
        )
        return root.toString(2)
    }

    private fun ExportConnection.toJson(): JSONObject = JSONObject().apply {
        put("displayName", displayName)
        put("username", username)
        put("host", host)
        put("port", port)
        // Omitted rather than null: a connection without a screen session and a
        // connection whose password was never set must not be distinguishable
        // by field presence alone in a plain export.
        screenSessionName?.let { put("screenSessionName", it) }
        password?.takeIf { it.isNotEmpty() }?.let { put("password", it) }
        put("keys", JSONArray(keyIds))
    }

    private fun ExportKey.toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("keyAlgo", keyAlgo)
        publicKey?.takeIf { it.isNotEmpty() }?.let { put("publicKey", it) }
        privateKey?.takeIf { it.isNotEmpty() }?.let { put("privateKey", it) }
        passphrase?.takeIf { it.isNotEmpty() }?.let { put("passphrase", it) }
    }
}