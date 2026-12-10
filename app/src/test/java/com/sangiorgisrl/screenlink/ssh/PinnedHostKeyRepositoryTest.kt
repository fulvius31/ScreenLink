package com.sangiorgisrl.screenlink.ssh

import com.jcraft.jsch.HostKeyRepository
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The pre-authentication host key gate that strict=yes + PinnedHostKeyRepository give us. */
class PinnedHostKeyRepositoryTest {

    private val b64 = "AAAAC3NzaC1lZDI1NTE5AAAAIP1CHKTVFkrlit7McSsWlMzYmKlxS4BTkE7JKF+XQ6xu"
    private val std = "SHA256:AR7OpcbnQmySbAJ96ePWkRObp22oDgVUlv9QL8PXpA0"
    private val legacy = "SHA256:ScI0aF3Kh8bHFG5YlPt15jtkXtUsWRFJNHLF2MnrODE="
    private val blob = Base64.getDecoder().decode(b64)

    @Test
    fun `first contact is accepted (TOFU)`() {
        assertEquals(HostKeyRepository.OK, PinnedHostKeyRepository(null).check("h", blob))
        assertEquals(HostKeyRepository.OK, PinnedHostKeyRepository("").check("h", blob))
    }

    @Test
    fun `matching standard pin is accepted`() {
        assertEquals(HostKeyRepository.OK, PinnedHostKeyRepository(std).check("h", blob))
    }

    @Test
    fun `matching legacy pin is accepted so it can be upgraded`() {
        assertEquals(HostKeyRepository.OK, PinnedHostKeyRepository(legacy).check("h", blob))
    }

    @Test
    fun `a pin is bound to its endpoint host`() {
        assertEquals(
            HostKeyRepository.CHANGED,
            PinnedHostKeyRepository(std, expectedHost = "expected.example")
                .check("other.example", blob),
        )
        assertEquals(
            HostKeyRepository.OK,
            PinnedHostKeyRepository(std, expectedHost = "expected.example")
                .check("EXPECTED.example", blob),
        )
    }

    @Test
    fun `a pin is accepted on a non-default port rewritten by jsch`() {
        // JSch rewrites host:port to "[host]:port" for ports other than 22 before
        // consulting the repository, so the pin must match the bare host inside.
        assertEquals(
            HostKeyRepository.OK,
            PinnedHostKeyRepository(std, expectedHost = "expected.example")
                .check("[expected.example]:2222", blob),
        )
        assertEquals(
            HostKeyRepository.OK,
            PinnedHostKeyRepository(std, expectedHost = "::1")
                .check("[::1]:2222", blob),
        )
        assertEquals(
            HostKeyRepository.CHANGED,
            PinnedHostKeyRepository(std, expectedHost = "expected.example")
                .check("[other.example]:2222", blob),
        )
    }

    @Test
    fun `unrelated pin is rejected as a changed key`() {
        assertEquals(
            HostKeyRepository.CHANGED,
            PinnedHostKeyRepository("SHA256:EVILFINGERPRINTeve").check("h", blob),
        )
    }
}
