package com.sangiorgisrl.screenlink.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * Render an untrusted JSON value as display text, or null when it carries
 * nothing to show. Shared by the harness protocols: a blank string, an empty
 * object/array and the JSON null literal are all "no text", not a row.
 */
internal fun jsonText(value: Any?): String? = when (value) {
    null, JSONObject.NULL -> null
    is String -> value.takeIf { it.isNotBlank() }
    is JSONObject -> value.takeIf { it.length() > 0 }?.toString()
    is JSONArray -> value.takeIf { it.length() > 0 }?.toString()
    else -> value.toString().takeIf { it != "null" }
}

/** Flatten a message `content` value (string, array of blocks, or object) to text. */
internal fun contentOf(value: Any?): String = when (value) {
    is String -> value
    is JSONArray -> (0 until value.length()).joinToString("\n") { i ->
        when (val item = value.opt(i)) {
            is JSONObject -> item.optString("text").ifBlank { item.toString() }
            else -> item?.toString().orEmpty()
        }
    }
    is JSONObject -> value.optString("text").ifBlank { value.toString() }
    else -> value?.toString().orEmpty()
}
