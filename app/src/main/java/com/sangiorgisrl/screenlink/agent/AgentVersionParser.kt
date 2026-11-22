package com.sangiorgisrl.screenlink.agent

/**
 * Version lines are display-only and untrusted. The login shell can print a
 * banner before `--version`; the probe suppresses `command -v`, so the last
 * non-empty line is the CLI's own output.
 */
internal object AgentVersionParser {
    fun parse(harness: AgentHarness, output: String): String? {
        val candidate = output.lineSequence()
            .map { it.trim() }
            .lastOrNull { it.isNotEmpty() }
            ?: return null
        return AgentSanitizer.clean(
            candidate
                .removePrefix(harness.binary)
                .removePrefix("-cli")
                .trim()
                .takeIf { it.isNotBlank() }
                ?: candidate
        )
    }
}
