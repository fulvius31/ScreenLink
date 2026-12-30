package com.sangiorgisrl.screenlink.ssh

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LocalForwardAuthTest {

    @Test
    fun `a request carrying the forward token is authorized`() {
        val token = "abc-123_TOKEN"
        val head = "GET /api/session HTTP/1.1\r\nHost: 127.0.0.1\r\n" +
            "${LocalForwardAuth.TOKEN_HEADER}: $token\r\n\r\n"
        assertTrue(LocalForwardAuth.isAuthorized(head.toByteArray(Charsets.ISO_8859_1), token))
    }

    @Test
    fun `header name is case-insensitive but token is exact`() {
        val token = "SecretToken"
        val lowerName = "GET / HTTP/1.1\r\nx-screenlink-token: $token\r\n\r\n"
        assertTrue(LocalForwardAuth.isAuthorized(lowerName.toByteArray(), token))
        val wrongToken = "GET / HTTP/1.1\r\n${LocalForwardAuth.TOKEN_HEADER}: secrettoken\r\n\r\n"
        assertFalse(LocalForwardAuth.isAuthorized(wrongToken.toByteArray(), token))
    }

    @Test
    fun `missing, empty, or malformed tokens are refused`() {
        val token = "SecretToken"
        assertFalse(LocalForwardAuth.isAuthorized("GET / HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray(), token))
        assertFalse(LocalForwardAuth.isAuthorized("GET / HTTP/1.1\r\n${LocalForwardAuth.TOKEN_HEADER}:\r\n\r\n".toByteArray(), token))
        assertFalse(LocalForwardAuth.isAuthorized("$token".toByteArray(), token))
        assertFalse(LocalForwardAuth.isAuthorized("GET / HTTP/1.1\r\n${LocalForwardAuth.TOKEN_HEADER}: $token\r\n\r\n".toByteArray(), ""))
    }

    @Test
    fun `bare LF token line is not accepted as a CRLF header`() {
        val token = "SecretToken"
        val head = "GET / HTTP/1.1\r\nHost: x\n${LocalForwardAuth.TOKEN_HEADER}: $token\r\n\r\n"
        assertFalse(LocalForwardAuth.isAuthorized(head.toByteArray(), token))
    }

    @Test
    fun `readHead returns the exact head and leaves body bytes untouched`() {
        val token = "abc"
        val head = "POST /x HTTP/1.1\r\n${LocalForwardAuth.TOKEN_HEADER}: $token\r\n\r\n"
        val body = "BODY-UNREAD"
        val input = (head + body).byteInputStream()
        val read = LocalForwardAuth.readHead(
            token = token,
            readByte = { input.read() },
        )
        assertEquals(head, String(read!!, Charsets.ISO_8859_1))
        assertEquals(body, input.readBytes().decodeToString())
    }

    @Test
    fun `readHead refuses bare LF, over-cap input, missing token, and expired deadline`() {
        val token = "abc"
        val lfHead = "GET / HTTP/1.1\n${LocalForwardAuth.TOKEN_HEADER}: $token\n\n"
        assertNull(LocalForwardAuth.readHead(token = token, readByte = lfHead.byteInputStream().let { s -> { s.read() } }))

        val huge = "GET / HTTP/1.1\r\nX: " + "a".repeat(100) + "\r\n\r\n"
        assertNull(
            LocalForwardAuth.readHead(
                token = token,
                maxBytes = 32,
                readByte = huge.byteInputStream().let { s -> { s.read() } },
            )
        )

        val missing = "GET / HTTP/1.1\r\nHost: x\r\n\r\n"
        assertNull(LocalForwardAuth.readHead(token = token, readByte = missing.byteInputStream().let { s -> { s.read() } }))

        val valid = "GET / HTTP/1.1\r\n${LocalForwardAuth.TOKEN_HEADER}: $token\r\n\r\n"
        var now = 0L
        assertNull(
            LocalForwardAuth.readHead(
                token = token,
                deadlineNanos = 5,
                nowNanos = { now += 10; now },
                readByte = valid.byteInputStream().let { s -> { s.read() } },
            )
        )
    }

}
