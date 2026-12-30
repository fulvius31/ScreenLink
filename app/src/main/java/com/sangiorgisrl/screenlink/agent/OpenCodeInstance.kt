package com.sangiorgisrl.screenlink.agent

import com.jcraft.jsch.Session
import com.sangiorgisrl.screenlink.ssh.LocalPortForward
import com.sangiorgisrl.screenlink.ssh.SshClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * One `opencode serve` (or `opencode web`) process running on the remote host.
 *
 * [password] is runtime-only: it is read from the owning ScreenLink screen's
 * env file for app-owned servers and is never persisted. External servers
 * carry a null password and are only attachable when they answer without one.
 */
data class OpenCodeInstance(
    val pid: Int,
    val port: Int?,
    val workspace: String?,
    val command: String,
    /** Local ScreenLink session id when the server is one this app started. */
    val ownerSessionId: String?,
    val password: String?,
    /** True once a probe answered with a usable API (or the app owns it). */
    val attachable: Boolean = false,
    val apiVersion: OpenCodeApiVersion? = null,
    /** Sessions already on this server, probed through a temporary forward. */
    val sessions: List<OpenCodeServerSession> = emptyList(),
)

/** One session already present on a discovered server. */
data class OpenCodeServerSession(
    val id: String,
    val title: String?,
)

/** Pure parsing of the discovery scan; the SSH side lives in [OpenCodeInstanceDiscovery]. */
object OpenCodeInstanceScan {

    const val SECTION_PROCS = "===PROCS==="
    const val SECTION_PORTS = "===PORTS==="
    const val SECTION_CWD = "===CWD==="
    const val SECTION_OWNED = "===OWNED==="

    /**
     * One SSH exec that answers everything discovery needs:
     *  - PROCS: every process (pid + full command line),
     *  - PORTS: listening sockets with their owning pid (best-effort; ss may
     *    be absent or hide pids, in which case instances simply have no port),
     *  - CWD: the working directory of each process found above,
     *  - OWNED: each app-owned screen's id, recorded port and password.
     * The password line is printed only for screens this app created; the
     * caller keeps it in memory for the probe and never persists it.
     */
    fun discoveryCommand(): String {
        val script = listOf(
            SECTION_PROCS,
            "ps -eo pid=,args= 2>/dev/null",
            SECTION_PORTS,
            "ss -ltnpH 2>/dev/null",
            SECTION_CWD,
            "for p in \$(ps -eo pid= 2>/dev/null); do " +
                "printf '%s\\t%s\\n' \"\$p\" \"\$(readlink /proc/\$p/cwd 2>/dev/null)\"; done",
            SECTION_OWNED,
            "for d in \"\$HOME\"/.screenlink/agents/*/; do " +
                "id=\$(basename \"\$d\"); " +
                "p=\$(cat \"\$d/port\" 2>/dev/null); " +
                "e=\$(head -n 1 \"\$d/env\" 2>/dev/null); " +
                "printf '%s\\t%s\\t%s\\n' \"\$id\" \"\$p\" \"\$e\"; done",
            "true",
        ).joinToString("; ")
        return "exec /bin/sh -c " + AgentCommandBuilder.shellQuote(script)
    }

    /** Split the scan output into its sections; a missing marker means no section. */
    fun sections(output: String): Map<String, String> {
        val markers = listOf(SECTION_PROCS, SECTION_PORTS, SECTION_CWD, SECTION_OWNED)
        val result = LinkedHashMap<String, String>()
        var current: String? = null
        val buffer = StringBuilder()
        fun flush() {
            if (current != null) result[current!!] = buffer.toString()
            buffer.setLength(0)
        }
        for (line in output.lineSequence()) {
            if (line in markers) {
                flush()
                current = line
            } else {
                buffer.append(line).append('\n')
            }
        }
        flush()
        return result
    }

    /** The server processes in [procs], with their listening port and cwd filled in. */
    fun parseInstances(
        procs: String,
        ports: String,
        cwd: String,
        owned: String,
    ): List<OpenCodeInstance> {
        val portByPid = parseListeningPorts(ports)
        val cwdByPid = cwd.lineSequence().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size < 2) return@mapNotNull null
            parts[0].trim().toIntOrNull()?.let { it to parts[1].trim().takeIf { c -> c.isNotBlank() } }
        }.toMap()
        val ownedByPort = parseOwned(owned)
        val seen = mutableSetOf<Int>()
        return procs.lineSequence().mapNotNull { line ->
            val pid = line.trimStart().takeWhile { it.isDigit() }.toIntOrNull() ?: return@mapNotNull null
            if (!seen.add(pid)) return@mapNotNull null
            val command = line.trimStart().removePrefix("$pid").trim()
            if (!isServerCommand(command)) return@mapNotNull null
            val port = portByPid[pid]
            val owner = port?.let { ownedByPort[it] }
            OpenCodeInstance(
                pid = pid,
                port = port,
                workspace = cwdByPid[pid],
                command = command,
                ownerSessionId = owner?.first,
                password = owner?.second,
                // App-owned servers are attachable by construction: their
                // password was recorded when the app started them.
                attachable = owner != null,
            )
        }.toList()
    }

    /** `opencode serve` / `opencode web` invocations, by binary name and subcommand. */
    fun isServerCommand(command: String): Boolean {
        val tokens = command.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (tokens.size < 2) return false
        val binary = tokens[0].substringAfterLast('/')
        return binary == "opencode" && tokens[1] in setOf("serve", "web")
    }

    private val LISTEN_LINE = Regex(
        """(?:127\.0\.0\.1|\[::1\]|0\.0\.0\.0|::)?:(\d{1,5}).*?pid=(\d+)"""
    )

    /** `ss -ltnpH` lines: local address port -> owning pid. */
    fun parseListeningPorts(ssOutput: String): Map<Int, Int> {
        val byPid = LinkedHashMap<Int, Int>()
        for (line in ssOutput.lineSequence()) {
            val match = LISTEN_LINE.find(line) ?: continue
            val port = match.groupValues[1].toIntOrNull() ?: continue
            val pid = match.groupValues[2].toIntOrNull() ?: continue
            byPid[pid] = port
        }
        return byPid
    }

    /** Owned screens: port -> (local session id, password from the env file). */
    fun parseOwned(owned: String): Map<Int, Pair<String, String?>> {
        val byPort = LinkedHashMap<Int, Pair<String, String?>>()
        for (line in owned.lineSequence()) {
            val parts = line.split('\t')
            if (parts.size < 2) continue
            val id = parts[0].trim().takeIf { it.isNotBlank() } ?: continue
            val port = parts[1].trim().toIntOrNull() ?: continue
            byPort[port] = id to parts.getOrNull(2)?.let(::passwordFromEnv)
        }
        return byPort
    }

    /**
     * `OPENCODE_PASSWORD=<secret>` from an env line or a full env file, or null.
     * The caller may pass either one line (discovery `head -n 1`) or the whole
     * multi-line env file (the re-attach path), so parse line by line instead of
     * treating the whole string as one value.
     */
    fun passwordFromEnv(env: String?): String? {
        val lines = env?.lineSequence()?.map { it.trim() } ?: return null
        val line = lines.firstOrNull { it.startsWith("OPENCODE_PASSWORD=") }
            ?: lines.firstOrNull { it.startsWith("OPENCODE_SERVER_PASSWORD=") }
            ?: return null
        return line
            .substringAfter('=')
            .trim()
            .takeIf { it.isNotBlank() }
    }

    /**
     * The session list a server answers on `GET /session` (v1) or
     * `GET /api/session` (v2). Shapes differ across builds, so both a bare
     * array and a `{data: [...]}` envelope are accepted, and a row without an
     * id is skipped rather than failing the whole list.
     */
    fun parseSessionList(body: String): List<OpenCodeServerSession> {
        val array: JSONArray = try {
            JSONArray(body)
        } catch (e: Exception) {
            try {
                JSONObject(body).optJSONArray("data") ?: return emptyList()
            } catch (_: Exception) {
                return emptyList()
            }
        }
        return sessionsFromArray(array)
    }

    /** Same list, from an already-decoded response object (`{data: [...]}`). */
    fun parseSessionList(parsed: JSONObject): List<OpenCodeServerSession> =
        parsed.optJSONArray("data")?.let(::sessionsFromArray).orEmpty()

    private fun sessionsFromArray(array: JSONArray): List<OpenCodeServerSession> =
        (0 until array.length()).mapNotNull { i ->
            val entry = array.optJSONObject(i) ?: return@mapNotNull null
            val info = entry.optJSONObject("data") ?: entry
            val id = info.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            OpenCodeServerSession(
                id = id,
                title = info.optString("title").takeIf { it.isNotBlank() },
            )
        }
}

/**
 * Find every OpenCode server on the host and, when asked, probe each one's
 * API through a temporary port forward so the UI can show its sessions.
 * Probing is best-effort per instance: a server that refuses the probe is
 * still listed, marked not attachable.
 */
class OpenCodeInstanceDiscovery(private val ssh: SshClient) {

    suspend fun discover(session: Session, probeSessions: Boolean = true): List<OpenCodeInstance> =
        withContext(Dispatchers.IO) {
            val result = runCatching {
                ssh.exec(session, OpenCodeInstanceScan.discoveryCommand(), timeoutMs = 15_000)
            }.getOrNull()
            if (result == null || result.exitStatus != 0) return@withContext emptyList()
            val sections = OpenCodeInstanceScan.sections(result.stdout)
            val instances = OpenCodeInstanceScan.parseInstances(
                procs = sections[OpenCodeInstanceScan.SECTION_PROCS].orEmpty(),
                ports = sections[OpenCodeInstanceScan.SECTION_PORTS].orEmpty(),
                cwd = sections[OpenCodeInstanceScan.SECTION_CWD].orEmpty(),
                owned = sections[OpenCodeInstanceScan.SECTION_OWNED].orEmpty(),
            )
            if (!probeSessions) return@withContext instances
            instances.map { probe(session, it) }
        }

    /** Forward [instance]'s port, detect its API and list its sessions. */
    private fun probe(session: Session, instance: OpenCodeInstance): OpenCodeInstance {
        val port = instance.port ?: return instance
        val forward = runCatching { LocalPortForward(session, "127.0.0.1", port) }.getOrNull()
            ?: return instance
        return try {
            val http = OpenCodeHttpClient(
                "http://127.0.0.1:${forward.localPort}",
                instance.password.orEmpty(),
                forward.authToken,
            )
            val info = http.probeAnswer("/api/info")
            val legacy = http.probeAnswer("/session")
            when (val reading = OpenCodeProtocol.readApiVersion(info, legacy)) {
                is OpenCodeVersionReading.Detected -> {
                    val path = if (reading.version == OpenCodeApiVersion.V2) {
                        "/api/session"
                    } else {
                        "/session"
                    }
                    val sessions = runCatching {
                        OpenCodeInstanceScan.parseSessionList(http.request("GET", path))
                    }.getOrDefault(emptyList())
                    instance.copy(
                        attachable = true,
                        apiVersion = reading.version,
                        sessions = sessions,
                    )
                }
                is OpenCodeVersionReading.RefusedPassword -> instance.copy(attachable = false)
                else -> instance
            }
        } catch (e: Exception) {
            instance
        } finally {
            runCatching { forward.close() }
        }
    }
}
