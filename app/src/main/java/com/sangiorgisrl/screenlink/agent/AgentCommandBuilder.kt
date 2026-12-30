package com.sangiorgisrl.screenlink.agent

/**
 * Builds the remote commands for each harness.
 *
 * Two rules make these commands work on any login shell:
 *
 *  1. **Resolve through the user's real login shell.** sshd starts an exec
 *     command with the account's shell (usually zsh on a developer machine).
 *     A non-interactive `sh -lc` does not read `.zshrc`, so a binary installed
 *     by npm/nvm/OpenCode is invisible even though the user's terminal finds
 *     it. [loginPathCommand] asks `$SHELL -l -i -c` for its PATH once, and the
 *     caller reuses that PATH for every probe and launch.
 *  2. **Launch in an isolated POSIX shell.** The launch script is handed to
 *     `/bin/sh -c`, so zsh's interactive rc files, aliases, glob rules and
 *     startup noise cannot reinterpret the protocol command. The harness still
 *     inherits the user's resolved PATH and environment.
 *
 * Every caller-supplied value (workspace, model, session id, binary path) is
 * POSIX-quoted; the commands themselves are fixed strings.
 */
object AgentCommandBuilder {

    internal const val PATH_BEGIN = "__SCREENLINK_LOGIN_PATH_BEGIN__"
    internal const val PATH_END = "__SCREENLINK_LOGIN_PATH_END__"
    internal const val BIN_BEGIN = "__SCREENLINK_BIN_BEGIN__"
    internal const val BIN_END = "__SCREENLINK_BIN_END__"

    private const val SAFE_PATH =
        "/usr/local/bin:/opt/homebrew/bin:/usr/bin:/bin:" +
            "/usr/local/sbin:/opt/homebrew/sbin:/usr/sbin:/sbin:/snap/bin"

    /** Bound a hostile or merely enormous login PATH before it reaches a command line. */
    private const val MAX_PATH_ENTRIES = 64
    private const val MAX_PATH_ENTRY_CHARS = 1024
    private const val MAX_PATH_TOTAL_CHARS = 8192

    private const val LOGIN_PATH_SCRIPT =
        "printf '%s\\n' '$PATH_BEGIN'; printf '%s\\n' \"\$PATH\"; printf '%s\\n' '$PATH_END'"

    fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /**
     * Ask the account's login shell for the PATH its rc files actually build.
     *
     * `-l -i -c` is deliberate: `.zshrc`/`.bashrc` are interactive files, and a
     * plain `-lc` skips them. The markers let us ignore a banner, a prompt or a
     * version-manager notice printed before or after the value.
     */
    fun loginPathCommand(): String =
        "exec \"\${SHELL:-/bin/sh}\" -l -i -c " + shellQuote(LOGIN_PATH_SCRIPT)

    /** Fallback capture that works even when `$SHELL` is unusable. */
    fun shLoginPathCommand(): String =
        "sh -lc " + shellQuote(LOGIN_PATH_SCRIPT)

    /** Parse the marker-delimited PATH captured by [loginPathCommand]. */
    fun parseLoginPath(stdout: String): String {
        val lines = stdout.lineSequence().map { it.trim() }.toList()
        val begin = lines.indexOf(PATH_BEGIN)
        if (begin < 0) return ""
        val end = lines.subList(begin + 1, lines.size).indexOf(PATH_END)
            .let { if (it >= 0) begin + 1 + it else -1 }
        if (end <= begin) return ""
        // zsh/bash print one colon-separated value. fish expands `$PATH` as a
        // list, one directory per line, so splitting each line on ':' covers both.
        val entries = lines.subList(begin + 1, end).flatMap { it.split(':') }
        return sanitizePathEntries(entries).joinToString(":")
    }

    internal fun sanitizePathEntries(entries: Iterable<String>): List<String> {
        val seen = LinkedHashSet<String>()
        var total = 0
        for (raw in entries) {
            val entry = raw.trim()
            if (entry.isEmpty() || !entry.startsWith("/")) continue
            if (entry.length > MAX_PATH_ENTRY_CHARS) continue
            if (entry.any { it == '\n' || it == '\r' || it == '\u0000' }) continue
            if (!seen.add(entry)) continue
            if (seen.size > MAX_PATH_ENTRIES) {
                seen.remove(entry)
                break
            }
            total += entry.length + 1
            if (total > MAX_PATH_TOTAL_CHARS) {
                seen.remove(entry)
                break
            }
        }
        return seen.toList()
    }

    /** Parse the absolute binary path printed by [resolveBinaryCommand]. */
    fun parseResolvedBinary(stdout: String): String? {
        val lines = stdout.lineSequence().map { it.trim() }.toList()
        val begin = lines.indexOf(BIN_BEGIN)
        if (begin >= 0) {
            val end = lines.subList(begin + 1, lines.size).indexOf(BIN_END)
                .let { if (it >= 0) begin + 1 + it else lines.size }
            // Once the marker is present, only the marked block is trusted: a
            // banner line that happens to start with '/' must not become a
            // launch target.
            return lines.subList(begin + 1, end).firstOrNull { isSafeBinaryPath(it) }
        }
        // Older/odd shells may omit the marker; accept the first absolute line.
        return lines.firstOrNull { isSafeBinaryPath(it) }
    }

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
        isolatedShell("cd -- ${cdExpression(workspace)} && pwd")

    /** The workspace forms the UI promises to support. */
    fun isSupportedWorkspace(workspace: String): Boolean {
        val value = workspace.trim()
        return value.startsWith("/") || value == "~" || value.startsWith("~/")
    }

    /**
     * PATH setup for a probe or launch.
     *
     * The fixed part is single-quoted; home-relative entries are double-quoted
     * so the remote shell expands `$HOME` instead of looking for a literal
     * directory named `$HOME`. The resolved login PATH comes first so the
     * user's own toolchain wins, then the common npm/nvm/Homebrew/OpenCode
     * locations, then the safe system directories.
     */
    private fun pathSetup(binaryPath: String?, loginPath: String?): String {
        val binaryDir = binaryPath
            ?.substringBeforeLast('/', missingDelimiterValue = "")
            ?.takeIf { it.isNotBlank() && !it.contains('\n') && !it.contains('\r') }
        val entries = LinkedHashSet<String>()
        binaryDir?.let { entries.add(it) }
        loginPath?.takeIf { it.isNotBlank() }
            ?.split(':')
            ?.forEach { entries.add(it) }
        SAFE_PATH.split(':').forEach { entries.add(it) }
        val fixed = entries.joinToString(":")
        return "PATH=" + shellQuote(fixed) +
            ":\"\$HOME/.opencode/bin\":\"\$HOME/.local/bin\":\"\$HOME/bin\":\"\$HOME/.npm-global/bin\"" +
            ":\"\$HOME/.volta/bin\":\"\$HOME/.bun/bin\":\"\$HOME/.cargo/bin\":\"\$HOME/.deno/bin\"" +
            ":\"\$HOME/.local/share/pnpm\"; export PATH; " +
            "for d in \"\$HOME\"/.nvm/versions/node/*/bin; do " +
            "if [ -d \"\$d\" ]; then PATH=\"\$PATH:\$d\"; export PATH; fi; done; "
    }

    /** Hand a POSIX script to a fresh `/bin/sh`, isolating it from the login shell. */
    private fun isolatedShell(script: String): String =
        "exec /bin/sh -c " + shellQuote(script)

    // ---- detached (GNU Screen) launches ----------------------------------
    //
    // A harness must survive the SSH connection dropping: the user's phone
    // losing signal cannot throw away a 20-minute turn. The process therefore
    // runs inside a detached GNU Screen session on the remote host, and its
    // stdio is wired through two named pipes in a private per-session directory.
    //
    // Two background "holder" processes keep both pipe ends open while the app
    // is away:
    //  - the input holder never writes, so the harness never sees EOF on stdin;
    //  - the output holder never reads, so the harness blocks once the 64 KB
    //    pipe buffer fills instead of dying on SIGPIPE or losing output.
    // Reconnecting re-attaches `cat` to the same pipes and the turn continues
    // exactly where it stopped.

    /** Screen session names are limited and must be regex-safe for `screen -ls`. */
    internal fun safeScreenId(sessionId: String): String =
        sessionId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(64)

    /** Remote directory holding one agent session's pipes. `$HOME` stays unexpanded. */
    fun agentDirExpression(sessionId: String): String {
        val id = safeScreenId(sessionId)
            .takeIf { it.isNotBlank() }
            ?: throw AgentException("Agent session id is not usable as a remote path")
        return "\"\$HOME/.screenlink/agents/$id\""
    }

    /**
     * The same directory without the surrounding quotes, for splicing into a
     * larger double-quoted path. Splicing the quoted form instead produces
     * `""$HOME/…/dir"/file"`, which is not the path anyone meant.
     */
    private fun agentDirLiteral(sessionId: String): String =
        agentDirExpression(sessionId).removeSurrounding("\"")

    fun screenName(sessionId: String): String {
        val id = safeScreenId(sessionId)
            .takeIf { it.isNotBlank() }
            ?: throw AgentException("Agent session id is not usable as a screen name")
        return "screenlink-$id"
    }

    /** Screen must exist before a harness can be launched detached. */
    fun screenAvailableCommand(): String =
        isolatedShell("command -v screen >/dev/null 2>&1 && echo SCREEN_OK || echo SCREEN_MISSING")

    /**
     * Create the pipe directory, start the two holders and launch [innerScript]
     * detached inside Screen. The command returns as soon as Screen has started;
     * the harness itself waits for the pipes, so nothing runs until [attachPipes]
     * or a later re-attach supplies them.
     */
    fun startScreenSession(sessionId: String, innerScript: String): String {
        val dir = agentDirExpression(sessionId)
        val name = shellQuote(screenName(sessionId))
        // The inner script runs in its own /bin/sh, so it cannot see any
        // variable the outer script defines; only the literal $HOME path.
        val literalDir = agentDirLiteral(sessionId)
        val detached = "$innerScript < \"$literalDir/in\" > \"$literalDir/out\" " +
            "2>> \"$literalDir/err\""
        return isolatedShell(
            "set -e; d=$dir; umask 077; rm -rf \"\$d\"; mkdir -p \"\$d\"; " +
                "mkfifo \"\$d/in\" \"\$d/out\"; : > \"\$d/err\"; " +
                "nohup /bin/sh -c 'while :; do sleep 3600; done' > \"\$d/in\" " +
                "2>/dev/null < /dev/null & echo \"\$!\" > \"\$d/hold_in\"; " +
                "nohup /bin/sh -c 'while :; do sleep 3600; done' < \"\$d/out\" " +
                "2>/dev/null > /dev/null & echo \"\$!\" > \"\$d/hold_out\"; " +
                "LC_ALL=C screen -dmS $name /bin/sh -c " + shellQuote(detached)
        )
    }

    /**
     * Attach the SSH channel to a running session's pipes: channel stdin feeds
     * the harness, harness output becomes channel stdout.
     *
     * The channel must end when the *harness* ends, not only when the app closes
     * its side: otherwise a dead harness leaves the app believing the session is
     * connected, and the next prompt is written into a pipe nobody reads. So the
     * output reader is the process that decides: when it sees EOF, the harness is
     * gone, and the script reports that (with the stderr tail) and exits.
     *
     * The dead-session branch matters after a disconnect: the harness may have
     * finished while the app was away, and its last output is still sitting in
     * the pipe buffer. A blocking open would wait forever for a writer that will
     * never come, so the pipe is opened read-write (never blocks) and drained for
     * a moment before the session is reported as gone.
     *
     * A detach also has to stop this channel's own output reader, and that is the
     * subtle half of the job. A reader left behind is not idle: it sits inside
     * read(), wakes on the harness's next write, and takes the very lines the NEXT
     * attach is waiting for - which it then writes into a channel nobody reads.
     * The symptom is a re-attached session that starts a turn and never shows its
     * text, or a reconnect whose handshake is never answered. So two things happen:
     *  - a watchdog ends this channel's reader as soon as the channel is over
     *    (the writer dying means the app closed its side; a moved generation
     *    number means a newer attach took over);
     *  - a new attach waits for the older generation to report that it stood down
     *    before it starts reading, so the pipe never has two readers at once.
     *
     * Neither of them may touch the pipe holders. Those are what keep a detached
     * harness from seeing EOF on its stdin, and an exited harness is a lost turn.
     */
    fun attachPipes(sessionId: String): String {
        val dir = agentDirExpression(sessionId)
        val name = shellQuote(screenName(sessionId))
        return isolatedShell(
            "d=$dir; " +
                "if [ ! -p \"\$d/out\" ]; then echo 'screenlink: agent pipes are gone' 1>&2; exit 1; fi; " +
                "if LC_ALL=C screen -ls $name 2>/dev/null | grep -q $name; then " +
                // A backgrounded command's stdin is /dev/null by POSIX, so the
                // channel's stdin is saved on fd 4 and restored explicitly.
                "exec 4<&0; " +
                // Retire the previous attach before reading: a parked `cat` from a
                // dead channel steals this connection's first lines. The generation
                // file is how the older attach learns to stand down, and `stood` is
                // how this one knows the pipe has one reader again. Three seconds is
                // the cap: an older attach that cannot stand down must not hold the
                // reconnect hostage, and the watchdog below still takes it out.
                "p=$(cat \"\$d/gen\" 2>/dev/null); case \"\$p\" in ''|*[!0-9]*) p=0;; esac; " +
                "i=0; while [ \"\$p\" -gt 0 ] && [ \"\$i\" -lt 3 ]; do " +
                "if [ \"$(cat \"\$d/stood\" 2>/dev/null)\" = \"\$p\" ]; then break; fi; " +
                "sleep 1; i=\$((i+1)); done; " +
                "g=\$((p+1)); echo \"\$g\" > \"\$d/gen\"; " +
                "cat \"\$d/out\" & r=\$!; cat > \"\$d/in\" <&4 & w=\$!; " +
                // The writer ends the moment the app closes its side, and a newer
                // attach takes the generation: either way this channel is over, so
                // its reader goes with it instead of sitting on the pipe.
                "( while kill -0 \"\$w\" 2>/dev/null && " +
                "[ \"$(cat \"\$d/gen\" 2>/dev/null)\" = \"\$g\" ]; do sleep 1; done; " +
                "kill \"\$r\" 2>/dev/null; echo \"\$g\" > \"\$d/stood\" ) & m=\$!; " +
                "wait \$r 2>/dev/null; kill \$w 2>/dev/null; kill \$m 2>/dev/null; " +
                "wait 2>/dev/null; " +
                "else " +
                "echo 'screenlink: the harness is no longer running' 1>&2; " +
                "exec 3<>\"\$d/out\"; cat <&3 & c=\$!; sleep 1; kill \$c 2>/dev/null; exec 3>&-; " +
                "wait 2>/dev/null; " +
                "fi; " +
                // The holders exist only to keep the pipes open for a live harness;
                // once it is gone they would sleep forever, so stop them here.
                //
                // The liveness re-check is not decoration: this tail also runs on a
                // plain detach, and killing the holders there closes the last writer
                // on the input pipe - the harness reads EOF, exits, and the session
                // the detach was meant to protect is destroyed by it.
                "if ! LC_ALL=C screen -ls $name 2>/dev/null | grep -q $name; then " +
                "for f in hold_in hold_out; do if [ -f \"\$d/\$f\" ]; then " +
                "p=\$(cat \"\$d/\$f\"); case \"\$p\" in ''|*[!0-9]*) ;; *) kill \"\$p\" 2>/dev/null ;; esac; " +
                "fi; done; fi; " +
                "tail -n 40 \"\$d/err\" 1>&2 2>/dev/null; true"
        )
    }

    /** Whether the detached session is still running, as `ALIVE` or `DEAD`. */
    fun screenStatusCommand(sessionId: String): String {
        val name = shellQuote(screenName(sessionId))
        return isolatedShell(
            "if LC_ALL=C screen -ls $name 2>/dev/null | grep -q $name; then echo ALIVE; else echo DEAD; fi"
        )
    }

    /**
     * Kill the detached harness and its pipe holders and remove the directory.
     * Only numeric pids are killed, so a corrupted holder file cannot become an
     * arbitrary kill target.
     */
    fun killScreenSession(sessionId: String): String {
        val dir = agentDirExpression(sessionId)
        val name = shellQuote(screenName(sessionId))
        return isolatedShell(
            "d=$dir; LC_ALL=C screen -S $name -X quit >/dev/null 2>&1 || true; " +
                "if [ -d \"\$d\" ]; then for f in hold_in hold_out; do " +
                "if [ -f \"\$d/\$f\" ]; then p=\$(cat \"\$d/\$f\"); " +
                "case \"\$p\" in ''|*[!0-9]*) ;; *) kill \"\$p\" 2>/dev/null || true;; esac; " +
                "fi; done; fi; rm -rf \"\$d\""
        )
    }

    /** Launch a detached process that needs no stdin (the OpenCode server). */
    fun startScreenProcess(sessionId: String, innerScript: String): String {
        val dir = agentDirExpression(sessionId)
        val name = shellQuote(screenName(sessionId))
        val literalDir = agentDirLiteral(sessionId)
        return isolatedShell(
            "set -e; d=$dir; umask 077; mkdir -p \"\$d\"; : > \"\$d/err\"; : > \"\$d/out\"; " +
                "LC_ALL=C screen -dmS $name /bin/sh -c " +
                shellQuote("$innerScript >> $literalDir/out 2>> $literalDir/err") + "; " +
                "printf '%s\\n' '$PATH_BEGIN'"
        )
    }

    /** Read back stdout *and* stderr of a detached process (readiness lines). */
    fun agentOutputTail(sessionId: String): String {
        val dir = agentDirLiteral(sessionId)
        return isolatedShell(
            "tail -c 4000 \"$dir/out\" 2>/dev/null; tail -c 4000 \"$dir/err\" 2>/dev/null; true"
        )
    }

    /** Names the app may read back from the session directory. */
    private val AGENT_FILES = setOf("port", "env")

    /**
     * Shell expression for one file in the session directory. It is already
     * double-quoted and keeps `$HOME` unexpanded, so a script that runs in its
     * own `/bin/sh` can use it directly.
     */
    fun agentFileExpression(sessionId: String, name: String): String {
        require(name in AGENT_FILES) { "agent file $name is not addressable" }
        return "\"${agentDirExpression(sessionId).removeSurrounding("\"")}/$name\""
    }

    /** Read one small file the detached process wrote into its own directory. */
    fun readAgentFile(sessionId: String, name: String): String {
        require(name in AGENT_FILES) { "agent file $name is not readable" }
        val literal = agentDirLiteral(sessionId)
        return isolatedShell("cat \"$literal/$name\" 2>/dev/null; true")
    }

    /**
     * Write one small file into the session directory over stdin, mode 0600,
     * refusing to follow a pre-existing path.
     */
    fun writeAgentFileCommand(sessionId: String, name: String): String {
        require(name in AGENT_FILES) { "agent file $name is not writable" }
        val literal = agentDirLiteral(sessionId)
        return isolatedShell(
            "umask 077; mkdir -p \"$literal\"; set -C; cat > \"$literal/$name\""
        )
    }

    /**
     * The OpenCode server script, unwrapped. It runs detached, so it needs no
     * pid file and no trap: quitting the Screen session is what stops it, and a
     * dropped SSH connection must not.
     */
    fun openCodeServeScript(
        workspace: String,
        port: Int,
        envFile: String,
        binaryPath: String? = null,
        loginPath: String? = null,
    ): String =
        // envFile is already a quoted shell expression, so it is not re-quoted.
        "set -e; set -a; . $envFile; set +a; " +
            "cd -- ${cdExpression(workspace)} && " +
            pathSetup(binaryPath, loginPath) +
            "exec env TERM=dumb NO_COLOR=1 " +
            shellQuote(binaryPath ?: "opencode") + " serve " +
            "--hostname 127.0.0.1 --port ${port.coerceIn(1024, 65535)}"

    /**
     * The harness script for a Codex app-server, for embedding in a detached
     * Screen window.
     *
     * It deliberately does NOT `exec` the harness. Measured against screen
     * 4.09.01: `screen -dmS name /bin/sh -c 'exec cat < fifo > fifo2'` dies the
     * instant the window starts, while the same command with the program as a
     * child of the window shell keeps running. Replacing the window shell while
     * its stdin is a named pipe is what kills it, so the wrapper shell stays.
     */
    fun codexAppServerScript(
        workspace: String,
        binaryPath: String? = null,
        loginPath: String? = null,
        configOverrides: List<String> = emptyList(),
    ): String {
        // A Codex profile is applied as `-c key=value`: `codex app-server` has no
        // `--profile` flag, but it accepts the same assignments the profile file
        // would layer (verified against codex-cli 0.173.0).
        val configArgs = configOverrides.joinToString("") { " -c " + shellQuote(it) }
        return "cd -- ${cdExpression(workspace)} && " +
            pathSetup(binaryPath, loginPath) +
            "env TERM=dumb NO_COLOR=1 " +
            shellQuote(binaryPath ?: "codex") + configArgs + " app-server"
    }

    /**
     * Read one Codex profile file (`$CODEX_HOME/<name>.config.toml`). The name is
     * validated so it cannot escape the config directory, and the read is capped.
     * Exit status 3 means "no such profile", which is a user error, not a
     * transport failure.
     */
    fun readCodexProfileCommand(profile: String): String {
        require(CodexProfiles.isValidName(profile)) {
            "Codex profile names may only contain letters, digits, '.', '_' and '-'"
        }
        val path = CodexProfiles.remotePathExpression(profile)
        return isolatedShell(
            "p=$path; " +
                "if [ ! -f \"\$p\" ]; then echo 'no such Codex profile' 1>&2; exit 3; fi; " +
                "head -c ${CodexProfiles.MAX_FILE_BYTES} \"\$p\""
        )
    }

    /** The harness script for a Claude stream-json session; see [codexAppServerScript]. */
    fun claudeStreamJsonScript(
        workspace: String,
        permissionMode: AgentPermissionMode,
        model: String?,
        remoteSessionId: String?,
        newSessionId: String?,
        binaryPath: String? = null,
        loginPath: String? = null,
        effortLevel: String? = null,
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
        // The effort level is resolved from the environment before any in-session
        // pick, so a level asked for at launch lands before the first turn. The
        // value comes from this app's fixed ladder, but it is quoted like any
        // other assignment so a future caller cannot smuggle a shell word in.
        val effortEnv = effortLevel?.takeIf { it.isNotBlank() }
            ?.let { " " + shellQuote("CLAUDE_CODE_EFFORT_LEVEL=$it") }.orEmpty()
        return "cd -- ${cdExpression(workspace)} && " +
            pathSetup(binaryPath, loginPath) +
            "env TERM=dumb NO_COLOR=1$effortEnv " +
            shellQuote(binaryPath ?: "claude") + " " +
            args.joinToString(" ") { shellQuote(it) }
    }

    /**
     * The harness script for an Antigravity stream-json session: prompts in
     * and events out over stdio, one process for the whole conversation.
     *
     * Measured on `agy` 1.6.5: `--input-format stream-json` reads one
     * `{"event":"user",...}` JSON object per stdin line and answers each with
     * `init`/`step_update`/`result` events. The mode flag is the permission
     * policy: `plan` only plans, `accept-edits` auto-applies edits; ASK keeps
     * the CLI's default (`request-review`), where unapproved tools are
     * soft-denied headlessly instead of asking. `--dangerously-skip-permissions`
     * is never emitted: no ScreenLink mode asks for it.
     */
    fun agyStreamJsonScript(
        workspace: String,
        permissionMode: AgentPermissionMode,
        model: String?,
        remoteSessionId: String?,
        binaryPath: String? = null,
        loginPath: String? = null,
        effortLevel: String? = null,
    ): String {
        val args = buildList {
            add("--input-format"); add("stream-json")
            add("--output-format"); add("stream-json")
            when (permissionMode) {
                AgentPermissionMode.PLAN -> {
                    add("--mode"); add("plan")
                }
                AgentPermissionMode.ACCEPT_EDITS -> {
                    add("--mode"); add("accept-edits")
                }
                AgentPermissionMode.ASK -> Unit
            }
            if (!model.isNullOrBlank()) {
                add("--model"); add(model)
            }
            if (!effortLevel.isNullOrBlank()) {
                add("--effort"); add(effortLevel)
            }
            if (!remoteSessionId.isNullOrBlank()) {
                add("--conversation"); add(remoteSessionId)
            }
        }
        return "cd -- ${cdExpression(workspace)} && " +
            pathSetup(binaryPath, loginPath) +
            "env TERM=dumb NO_COLOR=1 " +
            shellQuote(binaryPath ?: "agy") + " " +
            args.joinToString(" ") { shellQuote(it) }
    }

    /** `agy models`: tab-separated slug + display name per line. */
    fun agyModelsCommand(binaryPath: String, loginPath: String? = null): String =
        isolatedShell(
            pathSetup(binaryPath, loginPath) +
                "exec " + shellQuote(binaryPath) + " models"
        )

    /** `agy usage` prints the account quota only when signed in. */
    fun agyUsageCommand(binaryPath: String, loginPath: String? = null): String =
        isolatedShell(
            pathSetup(binaryPath, loginPath) +
                "exec " + shellQuote(binaryPath) + " usage"
        )

    /**
     * Resolve an executable using the PATH captured from the user's login shell.
     * Only an absolute path is accepted, so a shell function or a relative
     * command name can never become a launch target.
     */
    fun resolveBinaryCommand(
        harness: AgentHarness,
        loginPath: String? = null,
    ): String =
        isolatedShell(
            pathSetup(null, loginPath) +
                "p=\$(command -v ${harness.binary}) && case \"\$p\" in " +
                "/*) printf '%s\\n' '$BIN_BEGIN'; printf '%s\\n' \"\$p\"; " +
                "printf '%s\\n' '$BIN_END';; *) exit 1;; esac"
        )

    fun isSafeBinaryPath(path: String): Boolean =
        path.startsWith("/") &&
            !path.contains('\n') &&
            !path.contains('\r') &&
            !path.contains('\u0000')

    /** Probe commands for [AgentDetector]. */
    fun versionCommand(
        harness: AgentHarness,
        binaryPath: String,
        loginPath: String? = null,
    ): String =
        isolatedShell(
            pathSetup(binaryPath, loginPath) +
                "exec " + shellQuote(binaryPath) + " --version"
        )

    fun claudeAuthCommand(binaryPath: String, loginPath: String? = null): String =
        isolatedShell(
            pathSetup(binaryPath, loginPath) +
                "exec " + shellQuote(binaryPath) + " auth status"
        )

    fun codexLoginStatusCommand(binaryPath: String, loginPath: String? = null): String =
        isolatedShell(
            pathSetup(binaryPath, loginPath) +
                "exec " + shellQuote(binaryPath) + " login status"
        )

    fun openCodeServeHelpCommand(binaryPath: String, loginPath: String? = null): String =
        isolatedShell(
            pathSetup(binaryPath, loginPath) +
                "exec " + shellQuote(binaryPath) + " serve --help"
        )
}
