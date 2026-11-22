package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AgentCommandBuilderTest {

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
        assertTrue(resolved.contains("cd -- \"\$HOME\"'/project' && pwd"))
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
        assertTrue(resolved.contains("cd -- '/srv/app with spaces' && pwd"))
    }

    @Test
    fun `Codex runs app-server without a PTY environment`() {
        val command = AgentCommandBuilder.codexAppServer("/srv/app")
        assertTrue(command.contains("cd -- '/srv/app'"))
        assertTrue(command.contains("exec env"))
        assertTrue(command.contains("TERM=dumb"))
        assertTrue(command.contains("NO_COLOR=1"))
        assertTrue(command.contains("'codex' app-server"))
        assertFalse(command.contains("ssh "))
    }

    @Test
    fun `Claude uses streaming input and output with the selected permission mode`() {
        val command = AgentCommandBuilder.claudeStreamJson(
            workspace = "/srv/app",
            permissionMode = AgentPermissionMode.PLAN,
            model = "claude-sonnet-4-5",
            remoteSessionId = null,
            newSessionId = "550e8400-e29b-41d4-a716-446655440000",
        )
        assertTrue(command.contains("'--input-format' 'stream-json'"))
        assertTrue(command.contains("'--output-format' 'stream-json'"))
        assertTrue(command.contains("'--verbose'"))
        assertTrue(command.contains("'--include-partial-messages'"))
        assertTrue(command.contains("'--replay-user-messages'"))
        assertTrue(command.contains("'--permission-mode' 'plan'"))
        assertTrue(command.contains("'--permission-prompt-tool=stdio'"))
        assertTrue(command.contains("'--model' 'claude-sonnet-4-5'"))
        assertTrue(command.contains("'--session-id' '550e8400-e29b-41d4-a716-446655440000'"))
        assertFalse(command.contains("--resume"))
    }

    @Test
    fun `Claude resumes a stored session instead of minting a new id`() {
        val command = AgentCommandBuilder.claudeStreamJson(
            workspace = "~/repo",
            permissionMode = AgentPermissionMode.ACCEPT_EDITS,
            model = null,
            remoteSessionId = "session-123",
            newSessionId = null,
        )
        assertTrue(command.contains("'--permission-mode' 'acceptEdits'"))
        assertTrue(command.contains("'--resume' 'session-123'"))
        assertFalse(command.contains("--session-id"))
    }

    @Test
    fun `OpenCode sources the secret file and never puts it on the command line`() {
        val command = AgentCommandBuilder.openCodeServer(
            workspace = "/srv/app",
            port = 70_000,
            envFile = "/tmp/opencode-secret.env",
            pidFile = "/tmp/opencode.pid",
        )
        assertTrue(command.contains("set -a; . '/tmp/opencode-secret.env'; set +a"))
        assertTrue(command.contains("rm -f '/tmp/opencode-secret.env'"))
        assertTrue(command.contains("'opencode' serve --hostname 127.0.0.1 --port 65535"))
        assertTrue(command.contains("child=\$!"))
        assertTrue(command.contains("pidfile='/tmp/opencode.pid'"))
        assertTrue(command.contains("trap 'if [ -n \"\$child\" ]"))
        assertTrue(command.contains("rm -f \"\$pidfile\""))
        assertTrue(command.contains("wait \"\$child\" || true; child="))
        assertFalse(command.contains("exec env"))
        assertTrue(command.contains("TERM=dumb"))
        assertFalse(command.contains("PASSWORD="))
    }

    @Test
    fun `resolved absolute binaries are quoted and their directory is prepended to PATH`() {
        val path = "/home/me/.nvm/versions/node/v22/bin/codex"
        val command = AgentCommandBuilder.codexAppServer("/srv/app", path)
        assertTrue(command.contains("PATH='/home/me/.nvm/versions/node/v22/bin:"))
        assertTrue(command.contains(":\"\$HOME/.local/bin\":\"\$HOME/bin\":\"\$HOME/.npm-global/bin\""))
        assertTrue(command.contains("'/home/me/.nvm/versions/node/v22/bin/codex' app-server"))
        assertTrue(AgentCommandBuilder.isSafeBinaryPath(path))
        assertFalse(AgentCommandBuilder.isSafeBinaryPath("codex"))
        assertFalse(AgentCommandBuilder.isSafeBinaryPath("/tmp/codex\nrm -rf /"))
        assertTrue(
            AgentCommandBuilder.resolveBinaryCommand(AgentHarness.CLAUDE)
                .contains("command -v claude")
        )
    }

    @Test
    fun `the env file is written with a restrictive umask and no command-line secret`() {
        val command = AgentCommandBuilder.writeEnvFile("/tmp/secret.env")
        assertTrue(command.contains("umask 077"))
        assertTrue(command.contains("set -C"))
        assertTrue(command.contains("cat > '/tmp/secret.env'"))
        assertFalse(command.contains("OPENCODE_PASSWORD"))
        assertTrue(AgentCommandBuilder.deleteFile("/tmp/secret.env").contains("rm -f '/tmp/secret.env'"))
        val kill = AgentCommandBuilder.killPidFile("/tmp/opencode.pid")
        assertTrue(kill.contains("cat"))
        assertTrue(kill.contains("case \"\$pid\" in ''|*[!0-9]*)"))
        assertTrue(kill.contains("kill \"\$pid\""))
        assertTrue(kill.contains("rm -f \"\$f\""))
    }

    @Test
    fun `probes use a login shell so installed user binaries are visible`() {
        val resolve = AgentCommandBuilder.resolveBinaryCommand(AgentHarness.CODEX)
        assertTrue(resolve.contains("sh -lc"))
        assertTrue(resolve.contains("PATH=\"\${PATH:-/usr/local/bin:/opt/homebrew/bin:/usr/bin:/bin"))
        assertTrue(resolve.contains("PATH=\"\$PATH:\$HOME/.npm-global/bin"))
        assertTrue(resolve.contains(".nvm/versions/node/*/bin"))
        assertTrue(resolve.contains(".volta/bin"))
        assertTrue(resolve.contains(".bun/bin"))
        assertTrue(resolve.contains("PATH=\"\$PATH:\$d\""))
        assertFalse(resolve.contains("PATH=\"\$HOME/.npm-global/bin:\$PATH"))
        assertTrue(AgentCommandBuilder.versionCommand(AgentHarness.CODEX).contains("sh -lc"))
        assertTrue(AgentCommandBuilder.claudeAuthCommand().contains("sh -lc"))
        assertTrue(AgentCommandBuilder.codexLoginStatusCommand().contains("sh -lc"))
        assertTrue(AgentCommandBuilder.openCodeServeHelpCommand().contains("sh -lc"))
    }
}
