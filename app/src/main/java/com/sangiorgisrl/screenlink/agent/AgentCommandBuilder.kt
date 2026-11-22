package com.sangiorgisrl.screenlink.agent

/**
 * Builds the remote commands for each harness.
 *
 * Every caller-supplied value (workspace, model, session id) is POSIX-quoted;
 * the commands themselves are fixed strings, never assembled from remote text.
 * Machine protocols run without a PTY and with TERM=dumb so a CLI cannot decide
 * to draw its TUI on stdout.
 */
object AgentCommandBuilder {

    private const val SAFE_PATH = "/usr/local/bin:/opt/homebrew/bin:/usr/bin:/bin:/usr/local/sbin:/opt/homebrew/sbin:/usr/sbin:/sbin"

    /**
     * Non-interactive login shells do not reliably source an interactive
     * `.zshrc`/`.bashrc`, so a CLI installed by npm can be invisible even
     * though the user's interactive shell finds it. Append common user-local
     * install locations to the inherited PATH (never prepend them: a test
     * ForceCommand's mock bin must stay first), then search for the binary.
     */
    private const val LOGIN_PATH_SETUP =
        "PATH=\"\${PATH:-/usr/local/bin:/opt/homebrew/bin:/usr/bin:/bin:/usr/local/sbin:/opt/homebrew/sbin:/usr/sbin:/sbin}\"; " +
            "PATH=\"\$PATH:\$HOME/.npm-global/bin:\$HOME/.local/bin:\$HOME/bin:" +
            "/usr/local/bin:/opt/homebrew/bin:/usr/bin:/bin:/usr/local/sbin:/opt/homebrew/sbin:/usr/sbin:/sbin\"; export PATH; " +
            "for d in \"\$HOME\"/.nvm/versions/node/*/bin \"\$HOME\"/.volta/bin " +
            "\"\$HOME\"/.bun/bin \"\$HOME\"/.local/share/pnpm; do " +
            "if [ -d \"\$d\" ]; then PATH=\"\$PATH:\$d\"; export PATH; fi; done; "

    /**
     * Keep a sane PATH without letting a remote profile's PATH be silently
     * inherited. When the login shell resolved an absolute harness path, prepend
     * its directory so npm/nvm/homebrew installs still work.
     */
    private fun pathAssignment(binaryPath: String? = null): String {
        val binaryDir = binaryPath?.substringBeforeLast('/', missingDelimiterValue = "")
            ?.takeIf { it.isNotBlank() && !it.contains('\n') && !it.contains('\r') }
        val path = if (binaryDir == null) SAFE_PATH else "$binaryDir:$SAFE_PATH"
        // The fixed part is single-quoted; the home-relative entries must be
        // double-quoted so the remote shell actually expands $HOME instead of
        // looking for a literal directory named "$HOME".
        return "PATH=" + shellQuote(path) +
            ":\"\$HOME/.local/bin\":\"\$HOME/bin\":\"\$HOME/.npm-global/bin\""
    }

    fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /**
     * Shell expression for a directory the user typed.
     *
     * `cd -- '~/project'` does NOT expand the tilde: single quotes make it a
     * literal directory named `~`. The default workspace in the UI is `~/`, so
     * that mistake made every harness fail to start. Only the documented forms
     * (`~`, `~/...`, absolute, or an ordinary path) are accepted here; a
     * `~other-user` path is deliberately treated as an ordinary path rather than
     * running an account lookup from a remote shell.
     */
    fun cdExpression(workspace: String): String = when {
        workspace == "~" -> "\"\$HOME\""
        workspace.startsWith("~/") -> "\"\$HOME\"" + shellQuote(workspace.removePrefix("~"))
        else -> shellQuote(workspace)
    }

    /** Resolve a user-entered workspace (including `~`) to an absolute remote path. */
    fun resolveWorkspace(workspace: String): String =
        "cd -- ${cdExpression(workspace)} && pwd"

    /** The workspace forms the UI promises to support. */
    fun isSupportedWorkspace(workspace: String): Boolean {
        val value = workspace.trim()
        return value.startsWith("/") || value == "~" || value.startsWith("~/")
    }

    fun codexAppServer(workspace: String, binaryPath: String? = null): String =
        "cd -- ${cdExpression(workspace)} && exec env " +
            "${pathAssignment(binaryPath)} " +
            "TERM=dumb NO_COLOR=1 ${shellQuote(binaryPath ?: "codex")} app-server"

    fun claudeStreamJson(
        workspace: String,
        permissionMode: AgentPermissionMode,
        model: String?,
        remoteSessionId: String?,
        newSessionId: String?,
        binaryPath: String? = null,
    ): String {
        val mode = when (permissionMode) {
            AgentPermissionMode.ASK -> "default"
            AgentPermissionMode.PLAN -> "plan"
            AgentPermissionMode.ACCEPT_EDITS -> "acceptEdits"
        }
        val args = buildList {
            add("-p")
            add("--input-format"); add("stream-json")
            add("--output-format"); add("stream-json")
            add("--verbose")
            add("--include-partial-messages")
            add("--replay-user-messages")
            add("--permission-mode"); add(mode)
            // The Agent SDK uses this exact flag to route can_use_tool control
            // requests over stream-json stdio. Without it, a headless Claude run
            // has no approval host and silently denies anything that needs an ask.
            add("--permission-prompt-tool=stdio")
            if (!model.isNullOrBlank()) {
                add("--model"); add(model)
            }
            if (!remoteSessionId.isNullOrBlank()) {
                add("--resume"); add(remoteSessionId)
            } else if (!newSessionId.isNullOrBlank()) {
                add("--session-id"); add(newSessionId)
            }
        }
        return "cd -- ${cdExpression(workspace)} && exec env " +
            "${pathAssignment(binaryPath)} " +
            "TERM=dumb NO_COLOR=1 ${shellQuote(binaryPath ?: "claude")} " +
            args.joinToString(" ") { shellQuote(it) }
    }

    /**
     * Starts a private OpenCode server. The password is sourced from a
     * 0600 remote env file, so it never appears in the remote command line.
     */
    fun openCodeServer(
        workspace: String,
        port: Int,
        envFile: String,
        pidFile: String,
        binaryPath: String? = null,
    ): String =
        // Source the 0600 file, then remove it immediately. Keeping the secret
        // file alive for the whole session leaves a credential behind if the
        // SSH transport dies before the app's cleanup can run.
        //
        // Do not `exec` the server: the OpenSSH channel can disappear without
        // delivering SIGHUP to the server process. A small supervising shell
        // records the child pid and keeps the channel open until the child ends;
        // the app also kills that pid on close, so a disconnect cannot leave a
        // private HTTP server and its port forward running forever.
        "set -e; set -a; . ${shellQuote(envFile)}; set +a; " +
            "rm -f ${shellQuote(envFile)}; " +
            "cd -- ${cdExpression(workspace)} && " +
            "env ${pathAssignment(binaryPath)} " +
            "TERM=dumb NO_COLOR=1 ${shellQuote(binaryPath ?: "opencode")} serve " +
            "--hostname 127.0.0.1 --port ${port.coerceIn(1024, 65535)} & " +
            "child=\$!; umask 077; set -C; pidfile=${shellQuote(pidFile)}; " +
            "printf '%s\\n' \"\$child\" > \"\$pidfile\"; " +
            "trap 'if [ -n \"\$child\" ]; then kill \"\$child\" 2>/dev/null; " +
            "wait \"\$child\" 2>/dev/null; fi; rm -f \"\$pidfile\"' " +
            "EXIT HUP TERM INT; " +
            "wait \"\$child\" || true; child="

    /** Write a secret env file on the remote host, mode 0600. */
    fun writeEnvFile(path: String): String =
        // noclobber refuses to open a pre-existing path (including a symlink an
        // attacker planted in /tmp), so the random 0600 file is created atomically.
        "umask 077; mkdir -p \"$(dirname ${shellQuote(path)})\"; set -C; " +
            "cat > ${shellQuote(path)}"

    fun deleteFile(path: String): String = "rm -f ${shellQuote(path)}"

    /**
     * Terminate the supervised OpenCode child recorded in [pidFile], then remove
     * the pid file. Only a numeric pid is accepted, so a corrupted remote file
     * cannot turn this cleanup command into an arbitrary kill target.
     */
    fun killPidFile(pidFile: String): String =
        "f=${shellQuote(pidFile)}; if [ -f \"\$f\" ]; then " +
            "pid=\$(cat \"\$f\"); case \"\$pid\" in ''|*[!0-9]*) ;; " +
            "*) kill \"\$pid\" 2>/dev/null || true;; esac; fi; rm -f \"\$f\""

    /**
     * Resolve an executable through the remote login shell and only accept an
     * absolute path. The result is quoted by the launch builders; relative
     * command names or shell functions are rejected.
     */
    fun resolveBinaryCommand(harness: AgentHarness): String =
        "sh -lc " + shellQuote(
            LOGIN_PATH_SETUP +
                "p=\$(command -v ${harness.binary}) && case \"\$p\" in " +
                "/*) printf \"%s\" \"\$p\";; *) exit 1;; esac"
        )

    fun isSafeBinaryPath(path: String): Boolean =
        path.startsWith("/") && !path.contains('\n') && !path.contains('\r')

    /** Probe commands for [AgentDetector]. */
    fun versionCommand(harness: AgentHarness): String =
        // The resolver is separate; suppress command -v's path so the probe's
        // output is only the version line.
        "sh -lc " + shellQuote(
            LOGIN_PATH_SETUP +
                "command -v ${harness.binary} >/dev/null && ${harness.binary} --version"
        )

    fun claudeAuthCommand(): String =
        "sh -lc " + shellQuote(LOGIN_PATH_SETUP + "claude auth status")

    fun codexLoginStatusCommand(): String =
        "sh -lc " + shellQuote(LOGIN_PATH_SETUP + "codex login status")

    fun openCodeServeHelpCommand(): String =
        "sh -lc " + shellQuote(LOGIN_PATH_SETUP + "opencode serve --help")
}
