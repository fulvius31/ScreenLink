package com.sangiorgisrl.screenlink.agent

import java.io.File
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class AgentCommandBuilderTest {

    /** The isolated launcher wraps its script with [AgentCommandBuilder.shellQuote]. */
    private fun script(value: String): String =
        "exec /bin/sh -c " + AgentCommandBuilder.shellQuote(value)

    @Test
    fun `single quotes are escaped so user text cannot end the argument`() {
        val quoted = AgentCommandBuilder.shellQuote("a'b; rm -rf /")
        assertTrue(quoted.startsWith("'"))
        assertTrue(quoted.endsWith("'"))
        assertTrue(quoted.contains("'\\''"))
        assertFalse(quoted.contains("'a'b"))
    }

    @Test
    fun `the default tilde workspace is expanded, not quoted literally`() {
        val resolved = AgentCommandBuilder.resolveWorkspace("~/project")
        assertEquals(script("cd -- \"\$HOME\"'/project' && pwd"), resolved)
        assertFalse(resolved.contains("'~/project'"))
        assertTrue(AgentCommandBuilder.isSupportedWorkspace("~/"))
        assertTrue(AgentCommandBuilder.isSupportedWorkspace("~"))
        assertTrue(AgentCommandBuilder.isSupportedWorkspace("/srv/app"))
        assertFalse(AgentCommandBuilder.isSupportedWorkspace("relative/path"))
        assertFalse(AgentCommandBuilder.isSupportedWorkspace("~other/path"))
    }

    @Test
    fun `an absolute workspace is quoted as one shell word`() {
        val resolved = AgentCommandBuilder.resolveWorkspace("/srv/app with spaces")
        assertEquals(script("cd -- '/srv/app with spaces' && pwd"), resolved)
    }

    @Test
    fun `the harness script is a plain POSIX script with an isolated environment`() {
        val script = AgentCommandBuilder.codexAppServerScript("/srv/app")
        assertTrue(script.contains("cd -- '/srv/app' && PATH="))
        assertTrue(script.contains("env TERM=dumb NO_COLOR=1 'codex' app-server"))
        // Measured against screen 4.09.01: `exec`-ing the harness as the window
        // command kills it at once when its stdin is a named pipe, so the
        // wrapper shell is kept and the harness runs as its child.
        assertFalse(script.contains("exec env"))
        assertFalse(script.contains("ssh "))
    }

    @Test
    fun `a Codex profile is passed as quoted config overrides`() {
        // `codex app-server` has no --profile; the profile file's assignments are
        // forwarded as -c key=value, which Codex parses as TOML.
        val script = AgentCommandBuilder.codexAppServerScript(
            "/srv/app",
            configOverrides = listOf("""model="gpt-6.2-sol"""", "features.web_search=true"),
        )
        assertTrue(script.contains(""" -c 'model="gpt-6.2-sol"'"""))
        assertTrue(script.contains(" -c 'features.web_search=true'"))
        assertTrue(script.endsWith(" app-server"))
        // No overrides must not leave a dangling flag.
        assertFalse(AgentCommandBuilder.codexAppServerScript("/srv/app").contains(" -c "))
    }

    @Test
    fun `a Codex profile is read from the config directory only`() {
        val command = AgentCommandBuilder.readCodexProfileCommand("work")
        assertTrue(command.contains("\"\${CODEX_HOME:-\$HOME/.codex}/work.config.toml\""))
        assertTrue(command.contains("exit 3"))
        assertTrue(command.contains("head -c ${CodexProfiles.MAX_FILE_BYTES}"))
        // A traversal attempt is refused before it becomes a path.
        assertThrows(IllegalArgumentException::class.java) {
            AgentCommandBuilder.readCodexProfileCommand("../../etc/passwd")
        }
    }

    @Test
    fun `the login PATH capture asks the real login shell and uses markers`() {
        val command = AgentCommandBuilder.loginPathCommand()
        assertTrue(command.contains("\"\${SHELL:-/bin/sh}\" -l -i -c"))
        assertTrue(command.contains(AgentCommandBuilder.PATH_BEGIN))
        assertTrue(command.contains(AgentCommandBuilder.PATH_END))
        assertTrue(command.contains("\"\$PATH\""))
    }

    @Test
    fun `common install locations, including OpenCode, are appended`() {
        val script = AgentCommandBuilder.codexAppServerScript("/srv/app")
        assertTrue(script.contains("\"\$HOME/.opencode/bin\""))
        assertTrue(script.contains("\"\$HOME/.npm-global/bin\""))
        assertTrue(script.contains("\"\$HOME/.local/bin\""))
        assertTrue(script.contains("\"\$HOME/.volta/bin\""))
        assertTrue(script.contains("\"\$HOME/.bun/bin\""))
        assertTrue(script.contains("\"\$HOME\"/.nvm/versions/node/*/bin"))
    }

    @Test
    fun `Claude uses streaming input and output with the selected permission mode`() {
        val script = AgentCommandBuilder.claudeStreamJsonScript(
            workspace = "/srv/app",
            permissionMode = AgentPermissionMode.PLAN,
            model = "claude-sonnet-4-5",
            remoteSessionId = null,
            newSessionId = "550e8400-e29b-41d4-a716-446655440000",
        )
        assertTrue(script.contains("'--input-format' 'stream-json'"))
        assertTrue(script.contains("'--output-format' 'stream-json'"))
        assertTrue(script.contains("'--verbose'"))
        assertTrue(script.contains("'--include-partial-messages'"))
        assertTrue(script.contains("'--replay-user-messages'"))
        assertTrue(script.contains("'--permission-mode' 'plan'"))
        assertTrue(script.contains("'--permission-prompt-tool=stdio'"))
        assertTrue(script.contains("'--model' 'claude-sonnet-4-5'"))
        assertTrue(script.contains("'--session-id' '550e8400-e29b-41d4-a716-446655440000'"))
        assertFalse(script.contains("--resume"))
    }

    @Test
    fun `Claude resumes a stored session instead of minting a new id`() {
        val script = AgentCommandBuilder.claudeStreamJsonScript(
            workspace = "~/repo",
            permissionMode = AgentPermissionMode.ACCEPT_EDITS,
            model = null,
            remoteSessionId = "session-123",
            newSessionId = null,
        )
        assertTrue(script.contains("cd -- \"\$HOME\"'/repo'"))
        assertTrue(script.contains("'--permission-mode' 'acceptEdits'"))
        assertTrue(script.contains("'--resume' 'session-123'"))
        assertFalse(script.contains("--session-id"))
    }

    @Test
    fun `Claude carries the thinking effort as an environment level`() {
        val script = AgentCommandBuilder.claudeStreamJsonScript(
            workspace = "/srv/app",
            permissionMode = AgentPermissionMode.ASK,
            model = null,
            remoteSessionId = null,
            newSessionId = "550e8400-e29b-41d4-a716-446655440000",
            effortLevel = "high",
        )
        // The env is resolved before any in-session pick, so a launch level
        // lands before the first turn.
        assertTrue(script.contains("'CLAUDE_CODE_EFFORT_LEVEL=high'"))

        // The default level sends nothing: the harness keeps its own setting.
        val bare = AgentCommandBuilder.claudeStreamJsonScript(
            workspace = "/srv/app",
            permissionMode = AgentPermissionMode.ASK,
            model = null,
            remoteSessionId = null,
            newSessionId = "550e8400-e29b-41d4-a716-446655440000",
            effortLevel = null,
        )
        assertFalse(bare.contains("CLAUDE_CODE_EFFORT_LEVEL"))
    }

    @Test
    fun `Antigravity uses streaming input and output with the selected mode`() {
        val script = AgentCommandBuilder.agyStreamJsonScript(
            workspace = "/srv/app",
            permissionMode = AgentPermissionMode.PLAN,
            model = "gemini-helium-high",
            remoteSessionId = null,
            effortLevel = "high",
        )
        assertTrue(script.contains("'--input-format' 'stream-json'"))
        assertTrue(script.contains("'--output-format' 'stream-json'"))
        assertTrue(script.contains("'--mode' 'plan'"))
        assertTrue(script.contains("'--model' 'gemini-helium-high'"))
        assertTrue(script.contains("'--effort' 'high'"))
        assertFalse(script.contains("--conversation"))
        // Never auto-approve: ASK keeps the CLI's default policy.
        val bare = AgentCommandBuilder.agyStreamJsonScript(
            workspace = "/srv/app",
            permissionMode = AgentPermissionMode.ASK,
            model = null,
            remoteSessionId = null,
        )
        assertFalse(bare.contains("--mode"))
        assertFalse(bare.contains("--model"))
        assertFalse(bare.contains("--effort"))
        assertFalse(bare.contains("--dangerously-skip-permissions"))
    }

    @Test
    fun `Antigravity resumes a stored conversation by id`() {
        val script = AgentCommandBuilder.agyStreamJsonScript(
            workspace = "~/repo",
            permissionMode = AgentPermissionMode.ACCEPT_EDITS,
            model = null,
            remoteSessionId = "conv-123",
        )
        assertTrue(script.contains("'--mode' 'accept-edits'"))
        assertTrue(script.contains("'--conversation' 'conv-123'"))
    }

    @Test
    fun `OpenCode sources the secret file and never puts it on the command line`() {
        val command = AgentCommandBuilder.openCodeServeScript(
            workspace = "/srv/app",
            port = 70_000,
            envFile = "\"\$HOME/.screenlink/agents/s1/env\"",
        )
        assertTrue(command.contains("set -a; . \"\$HOME/.screenlink/agents/s1/env\"; set +a"))
        assertTrue(command.contains("'opencode' serve --hostname 127.0.0.1 --port 65535"))
        assertTrue(command.contains("exec env"))
        assertTrue(command.contains("TERM=dumb"))
        assertFalse(command.contains("PASSWORD="))
        // The Screen session owns the process now: no pid file, no trap.
        assertFalse(command.contains("pidfile"))
        assertFalse(command.contains("trap"))
    }

    @Test
    fun `resolved absolute binaries are quoted and their directory is prepended to PATH`() {
        val path = "/home/me/.nvm/versions/node/v22/bin/codex"
        val script = AgentCommandBuilder.codexAppServerScript("/srv/app", path)
        assertTrue(script.contains("PATH='/home/me/.nvm/versions/node/v22/bin:"))
        assertTrue(
            script.contains("\":\"\$HOME/.local/bin\":\"\$HOME/bin\":\"\$HOME/.npm-global/bin\"")
        )
        assertTrue(script.contains("'/home/me/.nvm/versions/node/v22/bin/codex' app-server"))
        assertTrue(AgentCommandBuilder.isSafeBinaryPath(path))
        assertFalse(AgentCommandBuilder.isSafeBinaryPath("codex"))
        assertFalse(AgentCommandBuilder.isSafeBinaryPath("/tmp/codex\nrm -rf /"))
        assertTrue(
            AgentCommandBuilder.resolveBinaryCommand(AgentHarness.CLAUDE)
                .contains("command -v claude")
        )
    }

    @Test
    fun `agent files are written with a restrictive umask and no command-line secret`() {
        val command = AgentCommandBuilder.writeAgentFileCommand("s1", "env")
        assertTrue(command.contains("umask 077"))
        assertTrue(command.contains("set -C"))
        assertTrue(command.contains("cat > \"\$HOME/.screenlink/agents/s1/env\""))
        assertFalse(command.contains("OPENCODE_PASSWORD"))
        assertTrue(
            AgentCommandBuilder.readAgentFile("s1", "port")
                .contains("cat \"\$HOME/.screenlink/agents/s1/port\"")
        )
    }

    @Test
    fun `only the files the app owns can be addressed in the session directory`() {
        assertThrows(IllegalArgumentException::class.java) {
            AgentCommandBuilder.readAgentFile("s1", "err")
        }
        assertThrows(IllegalArgumentException::class.java) {
            AgentCommandBuilder.writeAgentFileCommand("s1", "../../.ssh/authorized_keys")
        }
    }

    @Test
    fun `probes use the resolved absolute binary and the captured login PATH`() {
        val loginPath = "/home/me/.zsh-tools/bin:/usr/bin:/bin"
        val binary = "/home/me/.npm-global/bin/codex"
        val version = AgentCommandBuilder.versionCommand(AgentHarness.CODEX, binary, loginPath)
        assertTrue(version.startsWith("exec /bin/sh -c "))
        assertTrue(
            version.contains(
                "PATH='\\''/home/me/.npm-global/bin:/home/me/.zsh-tools/bin:/usr/bin:/bin"
            )
        )
        assertTrue(version.contains("exec '\\''/home/me/.npm-global/bin/codex'\\'' --version"))
        assertTrue(
            AgentCommandBuilder.claudeAuthCommand("/home/me/.local/bin/claude", loginPath)
                .contains("exec '\\''/home/me/.local/bin/claude'\\'' auth status")
        )
        assertTrue(
            AgentCommandBuilder.codexLoginStatusCommand(binary, loginPath)
                .contains("exec '\\''$binary'\\'' login status")
        )
        assertTrue(
            AgentCommandBuilder.openCodeServeHelpCommand(
                "/home/me/.opencode/bin/opencode",
                loginPath,
            ).contains("exec '\\''/home/me/.opencode/bin/opencode'\\'' serve --help")
        )
    }

    @Test
    fun `a login PATH with banners and unsafe entries is parsed and bounded`() {
        val stdout = """
            oh-my-zsh update available
            ${AgentCommandBuilder.PATH_BEGIN}
            /home/me/.opencode/bin:/usr/local/bin:/usr/bin:/bin:/home/me/.local/bin
            ${AgentCommandBuilder.PATH_END}
            prompt noise
        """.trimIndent()
        assertEquals(
            "/home/me/.opencode/bin:/usr/local/bin:/usr/bin:/bin:/home/me/.local/bin",
            AgentCommandBuilder.parseLoginPath(stdout),
        )
    }

    @Test
    fun `a fish-style list PATH is joined one directory per line`() {
        val stdout = """
            ${AgentCommandBuilder.PATH_BEGIN}
            /home/me/.local/bin
            /usr/local/bin
            /usr/bin
            ${AgentCommandBuilder.PATH_END}
        """.trimIndent()
        assertEquals(
            "/home/me/.local/bin:/usr/local/bin:/usr/bin",
            AgentCommandBuilder.parseLoginPath(stdout),
        )
    }

    @Test
    fun `relative, control and duplicate PATH entries are dropped`() {
        val parsed = AgentCommandBuilder.parseLoginPath(
            """
            ${AgentCommandBuilder.PATH_BEGIN}
            relative/bin:/usr/bin:/usr/bin:bad
            /ok:/has${'\u0000'}nul
            ${AgentCommandBuilder.PATH_END}
            """.trimIndent(),
        )
        assertEquals("/usr/bin:/ok", parsed)
    }

    @Test
    fun `a missing marker yields no login PATH`() {
        assertEquals("", AgentCommandBuilder.parseLoginPath("/usr/bin:/bin"))
    }

    @Test
    fun `the resolved binary is taken from the marker and rejects relative names`() {
        val stdout = """
            profile banner
            ${AgentCommandBuilder.BIN_BEGIN}
            /home/me/.opencode/bin/opencode
            ${AgentCommandBuilder.BIN_END}
        """.trimIndent()
        assertEquals(
            "/home/me/.opencode/bin/opencode",
            AgentCommandBuilder.parseResolvedBinary(stdout),
        )
        assertNull(
            AgentCommandBuilder.parseResolvedBinary(
                """
                ${AgentCommandBuilder.BIN_BEGIN}
                opencode
                ${AgentCommandBuilder.BIN_END}
                """.trimIndent(),
            ),
        )
        assertNull(
            AgentCommandBuilder.parseResolvedBinary(
                """
                /usr/bin/banner-noise
                ${AgentCommandBuilder.BIN_BEGIN}
                opencode
                ${AgentCommandBuilder.BIN_END}
                """.trimIndent(),
            ),
        )
        assertEquals(
            "/usr/local/bin/codex",
            AgentCommandBuilder.parseResolvedBinary("banner\n/usr/local/bin/codex"),
        )
    }

    // ---- detached (GNU Screen) launches ---------------------------------

    @Test
    fun `a detached harness runs inside screen with its stdio on named pipes`() {
        val command = AgentCommandBuilder.startScreenSession(
            sessionId = "s-1",
            innerScript = AgentCommandBuilder.codexAppServerScript("/srv/app"),
        )
        assertTrue(command.startsWith("exec /bin/sh -c "))
        assertTrue(command.contains("LC_ALL=C screen -dmS"))
        assertTrue(command.contains("screenlink-s-1"))
        assertTrue(command.contains("mkfifo \"\$d/in\" \"\$d/out\""))
        // The directory is private: umask before mkdir, and it is rebuilt clean.
        assertTrue(command.contains("umask 077; rm -rf \"\$d\"; mkdir -p \"\$d\""))
        // Both pipe ends stay held open while the app is away, so the harness
        // neither sees EOF nor dies on SIGPIPE.
        assertTrue(command.contains("nohup /bin/sh -c"))
        assertTrue(command.contains("> \"\$d/in\" 2>/dev/null < /dev/null &"))
        assertTrue(command.contains("< \"\$d/out\" 2>/dev/null > /dev/null &"))
        // The harness script is carried as one argument to the inner shell and
        // keeps its own redirections, which is why its own quotes are doubled.
        assertTrue(command.contains("< \"\$HOME/.screenlink/agents/s-1/in\""))
        assertTrue(command.contains("2>> \"\$HOME/.screenlink/agents/s-1/err\""))
        assertTrue(command.contains("app-server"))
        assertTrue(command.contains("codex"))
    }

    @Test
    fun `attaching wires the channel to the pipes without launching anything`() {
        val command = AgentCommandBuilder.attachPipes("s-1")
        // Channel stdout comes from the harness's output pipe; channel stdin
        // goes into the harness's input pipe. Reading `in` instead of writing
        // it would starve the harness and steal its input.
        assertTrue(command.contains("cat \"\$d/out\" & r=\$!"))
        // A backgrounded command's stdin is /dev/null by POSIX, so the channel's
        // stdin is saved on fd 4 and restored explicitly. Without this the
        // harness never receives a byte.
        assertTrue(command.contains("exec 4<&0"))
        assertTrue(command.contains("cat > \"\$d/in\" <&4 & w=\$!"))
        // The channel must end when the harness ends, not only when the app
        // closes it; otherwise a dead harness looks connected and the next
        // prompt is written into a pipe nobody reads.
        assertTrue(command.contains("wait \$r"))
        assertTrue(command.contains("kill \$w"))
        // ...and the output reader must not outlive the channel either. A `cat`
        // left on the output pipe sleeps in read(), wakes on the harness's NEXT
        // write, and throws that first line away into a closed pipe - so a
        // re-attached session loses the answer it is waiting for. The writer is
        // the signal that the app has gone, so it is what gets watched.
        val watchdog = command.indexOf("( while kill -0 \"\$w\" 2>/dev/null &&")
        assertTrue(watchdog > 0, "the detach watchdog is missing: $command")
        assertTrue(
            watchdog < command.indexOf("wait \$r"),
            "the watchdog must start before the channel waits, or it never runs",
        )
        assertTrue(
            command.contains("kill \"\$r\" 2>/dev/null; echo \"\$g\" > \"\$d/stood\" ) & m=\$!"),
            "watchdog must report the generation it stood down for: $command",
        )
        // The watchdog is only needed while the channel lives; a leftover one per
        // attach would leave a sleeping shell on the server forever.
        assertTrue(command.contains("kill \$m 2>/dev/null"), "watchdog must be stopped: $command")
        // One reader per pipe. A new attach claims a generation and waits for the
        // older attach to stand down before reading, because two readers on one
        // FIFO split the harness's output between them.
        assertTrue(
            command.contains("g=\$((p+1)); echo \"\$g\" > \"\$d/gen\";"),
            "the attach must claim a generation: $command",
        )
        assertTrue(
            command.contains("if [ \"$(cat \"\$d/stood\" 2>/dev/null)\" = \"\$p\" ]; then break; fi;"),
            "the attach must wait for the older reader to stand down: $command",
        )
        // A non-numeric (or missing) generation must not turn `$((p+1))` into a
        // shell error: the file is written by a previous connection's script.
        assertTrue(
            command.contains("case \"\$p\" in") && command.contains("p=0;; esac;"),
            "the generation must be validated before arithmetic: $command",
        )
        // Holders are stopped only when the harness is really gone. Killing them on
        // a plain detach closes the last writer on the input pipe: the harness sees
        // EOF, exits, and the detach has just destroyed the session it protected.
        assertTrue(command.contains("if ! LC_ALL=C screen -ls"), "holders need a liveness gate: $command")
        assertTrue(
            command.contains("then for f in hold_in hold_out"),
            "holder cleanup must sit behind the liveness gate: $command",
        )
        // A harness that died while the app was away leaves its last output in
        // the pipe buffer. A blocking open would wait forever, so that branch
        // opens read-write and drains.
        assertTrue(command.contains("screen -ls"))
        assertTrue(command.contains("exec 3<>\"\$d/out\""))
        // Holders must not sleep forever once the harness is gone.
        assertTrue(command.contains("for f in hold_in hold_out"))
        // A missing directory is an error, not a silently empty session.
        assertTrue(command.contains("if [ ! -p \"\$d/out\" ]"))
        // The harness's own stderr is relayed so a death can be explained.
        assertTrue(command.contains("tail -n 40 \"\$d/err\" 1>&2"))
        assertFalse(command.contains("screen -dmS"))
    }

    @Test
    fun `the generated agent scripts are valid POSIX shell`() {
        // These commands are assembled from fragments and executed on somebody
        // else's machine, where a quoting slip is a broken session with nothing
        // local to point at. A syntax check costs milliseconds and turns that into
        // a failing test instead.
        val sh = File("/bin/sh")
        assumeTrue(sh.canExecute(), "no /bin/sh on this host")
        val commands = listOf(
            AgentCommandBuilder.attachPipes("s-1"),
            AgentCommandBuilder.startScreenSession("s-1", "/bin/sh -c 'codex app-server'"),
            AgentCommandBuilder.killScreenSession("s-1"),
        )
        for ((index, command) in commands.withIndex()) {
            val file = File.createTempFile("screenlink-syntax-$index", ".sh")
            try {
                file.writeText(command)
                val process = ProcessBuilder(sh.absolutePath, "-n", file.absolutePath)
                    .redirectErrorStream(true)
                    .start()
                val output = process.inputStream.bufferedReader().readText()
                val status = process.waitFor()
                assertEquals(0, status, "sh -n rejected command $index: $output\n$command")
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun `deleting a session quits screen and kills only numeric holder pids`() {
        val command = AgentCommandBuilder.killScreenSession("s-1")
        assertTrue(command.contains("LC_ALL=C screen -S"))
        assertTrue(command.contains("screenlink-s-1"))
        assertTrue(command.contains("-X quit"))
        assertTrue(command.contains("case \"\$p\" in"))
        assertTrue(command.contains("*[!0-9]*)"))
        assertTrue(command.contains("kill \"\$p\""))
        assertTrue(command.contains("rm -rf \"\$d\""))
    }

    @Test
    fun `screen availability and liveness are read back as fixed markers`() {
        assertTrue(
            AgentCommandBuilder.screenAvailableCommand()
                .contains("command -v screen >/dev/null 2>&1 && echo SCREEN_OK || echo SCREEN_MISSING")
        )
        val status = AgentCommandBuilder.screenStatusCommand("s-1")
        assertTrue(status.contains("LC_ALL=C screen -ls"))
        assertTrue(status.contains("screenlink-s-1"))
        assertTrue(status.contains("echo ALIVE"))
        assertTrue(status.contains("echo DEAD"))
    }

    @Test
    fun `a session id cannot escape its own directory or become a screen flag`() {
        // Path traversal and option injection are both filtered out of the id.
        assertEquals(
            "\"\$HOME/.screenlink/agents/etcpasswd\"",
            AgentCommandBuilder.agentDirExpression("../../etc/passwd"),
        )
        assertEquals("screenlink-s-1", AgentCommandBuilder.screenName("s-1"))
        assertThrows(AgentException::class.java) {
            AgentCommandBuilder.agentDirExpression("///")
        }
        assertThrows(AgentException::class.java) {
            AgentCommandBuilder.screenName("")
        }
    }
}
