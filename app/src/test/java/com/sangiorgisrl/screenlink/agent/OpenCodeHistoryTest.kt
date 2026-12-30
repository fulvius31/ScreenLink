package com.sangiorgisrl.screenlink.agent

import org.json.JSONArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The reconnect history reader. The shapes here are the ones measured against a
 * live `opencode v2.4.2` (`GET /api/session/:id/message` → `{data:[…]}`) and the
 * documented v1 shape (`GET /session/:id/message` → `[{info, parts}]`).
 */
class OpenCodeHistoryTest {

    private fun v2Assistant(
        id: String,
        created: Long,
        text: String,
        completed: Long? = null,
    ) = """
        {
          "id": "$id",
          "type": "assistant",
          "time": {"created": $created${completed?.let { ", \"completed\": $it" } ?: ""}},
          "content": [
            {"type": "reasoning", "text": "thinking"},
            {"type": "text", "text": "$text"}
          ]
        }
    """.trimIndent()

    private fun v2User(id: String, created: Long, text: String) = """
        {"id": "$id", "type": "user", "time": {"created": $created}, "text": "$text"}
    """.trimIndent()

    @Test
    fun `the newest assistant text is the one recovered`() {
        val messages = JSONArray(
            "[" + listOf(
                v2User("msg_u", 10, "run the tests"),
                v2Assistant("msg_a", 20, "first answer", completed = 30),
                v2Assistant("msg_b", 40, "last answer", completed = 50),
            ).joinToString(",") + "]",
        )

        val latest = OpenCodeHistory.latestAssistant(messages)!!

        assertEquals("msg_b", latest.id)
        assertEquals(40L, latest.at)
        assertEquals("last answer", latest.text)
        assertTrue(latest.settled)
    }

    @Test
    fun `a reasoning-or-tool-only row does not hide the text before it`() {
        // The newest assistant row can be a tool call with no text at all; the
        // answer the user wants is the text block that precedes it.
        val messages = JSONArray(
            "[" + listOf(
                v2Assistant("msg_a", 20, "the answer", completed = 30),
                """
                {
                  "id": "msg_tool",
                  "type": "assistant",
                  "time": {"created": 40},
                  "content": [{"type": "tool", "id": "call_1", "name": "shell"}]
                }
                """.trimIndent(),
            ).joinToString(",") + "]",
        )

        val latest = OpenCodeHistory.latestAssistant(messages)!!

        assertEquals("msg_a", latest.id)
        assertEquals("the answer", latest.text)
    }

    @Test
    fun `a message without a completion time is still streaming`() {
        val messages = JSONArray("[" + v2Assistant("msg_a", 20, "half an answer") + "]")

        val latest = OpenCodeHistory.latestAssistant(messages)!!

        assertFalse(latest.settled)
    }

    @Test
    fun `multiple text parts keep their order and separation`() {
        val messages = JSONArray(
            """
            [
              {
                "id": "msg_a",
                "type": "assistant",
                "time": {"created": 20, "completed": 30},
                "content": [
                  {"type": "text", "text": "first"},
                  {"type": "tool", "id": "call_1", "name": "shell"},
                  {"type": "text", "text": "second"}
                ]
              }
            ]
            """.trimIndent(),
        )

        assertEquals("first\n\nsecond", OpenCodeHistory.latestAssistant(messages)!!.text)
    }

    @Test
    fun `an answer from before the newest user message is not offered`() {
        // The reconnect happened while the new prompt had produced no text yet.
        // The previous answer is already in the local transcript; appending it
        // after the new prompt would misorder the conversation.
        val messages = JSONArray(
            "[" + listOf(
                v2Assistant("msg_prev", 10, "previous answer", completed = 15),
                v2User("msg_u2", 20, "new prompt"),
            ).joinToString(",") + "]",
        )

        assertNull(OpenCodeHistory.currentAnswer(messages))
    }

    @Test
    fun `the answer after the newest user message is the current turn`() {
        val messages = JSONArray(
            "[" + listOf(
                v2Assistant("msg_prev", 10, "previous answer", completed = 15),
                v2User("msg_u2", 20, "new prompt"),
                v2Assistant("msg_now", 30, "current answer", completed = 40),
            ).joinToString(",") + "]",
        )

        assertEquals("msg_now", OpenCodeHistory.currentAnswer(messages)!!.id)
        assertEquals("current answer", OpenCodeHistory.currentAnswer(messages)!!.text)
    }

    @Test
    fun `a page with no user message still offers its latest answer`() {
        val messages = JSONArray("[" + v2Assistant("msg_a", 10, "only answer", completed = 20) + "]")

        assertEquals("msg_a", OpenCodeHistory.currentAnswer(messages)!!.id)
    }

    @Test
    fun `the v1 info-and-parts shape is read too`() {
        val messages = JSONArray(
            """
            [
              {
                "info": {"id": "msg_a", "role": "assistant", "time": {"created": 20, "completed": 30}},
                "parts": [
                  {"type": "reasoning", "text": "thinking"},
                  {"type": "text", "text": "v1 answer"}
                ]
              }
            ]
            """.trimIndent(),
        )

        val latest = OpenCodeHistory.latestAssistant(messages)!!

        assertEquals("msg_a", latest.id)
        assertEquals(20L, latest.at)
        assertEquals("v1 answer", latest.text)
        assertTrue(latest.settled)
    }

    @Test
    fun `a user message is never mistaken for the assistant text`() {
        val messages = JSONArray("[" + v2User("msg_u", 10, "only a prompt") + "]")

        assertNull(OpenCodeHistory.latestAssistant(messages))
    }

    @Test
    fun `history routes match the two API lines`() {
        assertEquals(
            "/api/session/ses_1/message",
            OpenCodeProtocol.messagesPath(OpenCodeApiVersion.V2, "ses_1"),
        )
        assertEquals(
            "/session/ses_1/message",
            OpenCodeProtocol.messagesPath(OpenCodeApiVersion.V1, "ses_1"),
        )
        assertEquals("?limit=20&order=desc", OpenCodeProtocol.messagesQuery(OpenCodeApiVersion.V2))
        assertEquals("?limit=20", OpenCodeProtocol.messagesQuery(OpenCodeApiVersion.V1))
    }

    @Test
    fun `the child transcript is oldest-first even when the page is newest-first`() {
        // v2 pages newest-first; a child session opened for the first time
        // must still read prompt, answer, prompt, answer.
        val messages = JSONArray(
            "[" + listOf(
                v2Assistant("msg_b", 40, "second answer", completed = 50),
                v2User("msg_u2", 30, "second prompt"),
                v2Assistant("msg_a", 20, "first answer", completed = 25),
                v2User("msg_u1", 10, "first prompt"),
            ).joinToString(",") + "]",
        )

        val transcript = OpenCodeHistory.transcript(messages)

        assertEquals(
            listOf("msg_u1" to "user", "msg_a" to "assistant", "msg_u2" to "user", "msg_b" to "assistant"),
            transcript.map { it.id to it.role },
        )
        assertEquals("first prompt", transcript[0].text)
        assertTrue(transcript[1].settled)
    }

    @Test
    fun `the child transcript reads the v1 info-and-parts shape too`() {
        val messages = JSONArray(
            """
            [
              {"info": {"id": "msg_u", "role": "user", "time": {"created": 10}},
               "parts": [{"type": "text", "text": "v1 prompt"}]},
              {"info": {"id": "msg_a", "role": "assistant", "time": {"created": 20, "completed": 30}},
               "parts": [{"type": "reasoning", "text": "thinking"},
                         {"type": "text", "text": "v1 answer"}]}
            ]
            """.trimIndent(),
        )

        val transcript = OpenCodeHistory.transcript(messages)

        assertEquals(listOf("msg_u", "msg_a"), transcript.map { it.id })
        assertEquals("v1 prompt", transcript[0].text)
        assertEquals("v1 answer", transcript[1].text)
    }

    @Test
    fun `tool-only rows never enter the child transcript`() {
        val messages = JSONArray(
            """
            [
              {"id": "msg_u", "type": "user", "time": {"created": 10}, "text": "go"},
              {"id": "msg_tool", "type": "assistant", "time": {"created": 20},
               "content": [{"type": "tool", "id": "call_1", "name": "shell"}]}
            ]
            """.trimIndent(),
        )

        assertEquals(listOf("msg_u"), OpenCodeHistory.transcript(messages).map { it.id })
    }

    @Test
    fun `an empty or unknown page yields nothing`() {
        assertNull(OpenCodeHistory.latestAssistant(JSONArray()))
        assertNull(
            OpenCodeHistory.latestAssistant(
                JSONArray("""[{"id":"msg_x","type":"model-switched","time":{"created":1}}]"""),
            ),
        )
    }
}
