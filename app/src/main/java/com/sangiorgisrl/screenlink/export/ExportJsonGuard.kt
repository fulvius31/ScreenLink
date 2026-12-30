package com.sangiorgisrl.screenlink.export

/**
 * Cheap linear-time depth check run BEFORE handing untrusted JSON to org.json,
 * whose recursive parser can throw StackOverflowError on deeply nested input.
 */
internal object ExportJsonGuard {
    const val MAX_DEPTH = 64

    fun exceedsDepth(text: String, maxDepth: Int = MAX_DEPTH): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (c in text) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{', '[' -> {
                    depth++
                    if (depth > maxDepth) return true
                }
                '}', ']' -> if (depth > 0) depth--
            }
        }
        return false
    }
}
