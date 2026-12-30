package com.sangiorgisrl.screenlink.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OpenCodeInstanceScanTest {

    private val sample = """
        ${OpenCodeInstanceScan.SECTION_PROCS}
        1001 /home/u/.local/bin/opencode serve --hostname 127.0.0.1 --port 4096
        1002 opencode web
        1003 /usr/bin/codex app-server
        1004 opencode --version
        ${OpenCodeInstanceScan.SECTION_PORTS}
        LISTEN 0 4096 127.0.0.1:4096 0.0.0.0:* users:(("opencode",pid=1001,fd=21))
        LISTEN 0 4096 [::1]:4097 [::]:* users:(("opencode",pid=1002,fd=19))
        ${OpenCodeInstanceScan.SECTION_CWD}
        1001${'\t'}/home/u/project
        1002${'\t'}/home/u
        ${OpenCodeInstanceScan.SECTION_OWNED}
        abc-123${'\t'}4096${'\t'}OPENCODE_PASSWORD=hunter2
        """.trimIndent()

    @Test
    fun `scan finds only serve and web processes, with ports and cwd`() {
        val sections = OpenCodeInstanceScan.sections(sample)
        val instances = OpenCodeInstanceScan.parseInstances(
            sections.getValue(OpenCodeInstanceScan.SECTION_PROCS),
            sections.getValue(OpenCodeInstanceScan.SECTION_PORTS),
            sections.getValue(OpenCodeInstanceScan.SECTION_CWD),
            sections.getValue(OpenCodeInstanceScan.SECTION_OWNED),
        )
        assertEquals(2, instances.size)
        val owned = instances[0]
        assertEquals(1001, owned.pid)
        assertEquals(4096, owned.port)
        assertEquals("/home/u/project", owned.workspace)
        assertEquals("abc-123", owned.ownerSessionId)
        assertEquals("hunter2", owned.password)
        assertTrue(owned.attachable)
        val external = instances[1]
        assertEquals(4097, external.port)
        assertNull(external.ownerSessionId)
        assertFalse(external.attachable)
    }

    @Test
    fun `a process without a listening socket still lists, without a port`() {
        val instances = OpenCodeInstanceScan.parseInstances(
            procs = "2001 opencode serve --port 5000\n",
            ports = "",
            cwd = "",
            owned = "",
        )
        assertEquals(1, instances.size)
        assertNull(instances[0].port)
        assertFalse(instances[0].attachable)
    }

    @Test
    fun `server command detection rejects non-server invocations`() {
        assertTrue(OpenCodeInstanceScan.isServerCommand("/x/opencode serve --port 1"))
        assertTrue(OpenCodeInstanceScan.isServerCommand("opencode web"))
        assertFalse(OpenCodeInstanceScan.isServerCommand("opencode --version"))
        assertFalse(OpenCodeInstanceScan.isServerCommand("codex app-server"))
        assertFalse(OpenCodeInstanceScan.isServerCommand("opencode"))
    }

    @Test
    fun `session list parses a bare array and a data envelope`() {
        val bare = OpenCodeInstanceScan.parseSessionList(
            """[{"id":"s1","title":"Fix bug"},{"id":"s2"}]"""
        )
        assertEquals(2, bare.size)
        assertEquals("Fix bug", bare[0].title)
        assertNull(bare[1].title)

        val enveloped = OpenCodeInstanceScan.parseSessionList(
            """{"data":[{"data":{"id":"s9","title":"Nested"}}]}"""
        )
        assertEquals(1, enveloped.size)
        assertEquals("s9", enveloped.single().id)

        assertTrue(OpenCodeInstanceScan.parseSessionList("not json").isEmpty())
    }

    @Test
    fun `env password parses a full multi-line env file, not just one line`() {
        val env = "OPENCODE_PASSWORD=s3cret\nOPENCODE_SERVER_PASSWORD=s3cret\n"
        assertEquals("s3cret", OpenCodeInstanceScan.passwordFromEnv(env))
        assertEquals("s3cret", OpenCodeInstanceScan.passwordFromEnv("OPENCODE_PASSWORD=s3cret"))
        assertEquals("fallback", OpenCodeInstanceScan.passwordFromEnv("OPENCODE_SERVER_PASSWORD=fallback\n"))
        assertNull(OpenCodeInstanceScan.passwordFromEnv("UNRELATED=1\n"))
        assertNull(OpenCodeInstanceScan.passwordFromEnv(null))
    }

    @Test
    fun `discovery command scans processes, sockets, cwd and owned screens`() {
        val command = OpenCodeInstanceScan.discoveryCommand()
        assertTrue(command.contains("ps -eo pid=,args="))
        assertTrue(command.contains("ss -ltnpH"))
        assertTrue(command.contains("/proc/"))
        assertTrue(command.contains(".screenlink/agents"))
    }
}
