package com.sangiorgisrl.screenlink.agent

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The machine-protocol half of the slash commands: each request builder must
 * emit exactly what that harness's protocol accepts, and each parser must read
 * the response shapes the harness actually sends. A builder that guesses a
 * field name turns a `/model` tap into a silent no-op, so the exact wire shape
 * is what these tests pin.
 */
class AgentCommandProtocolTest {

    // ---- Codex app-server -------------------------------------------------

    @Test
    fun `codex model list is a plain request`() {
        val request = JSONObject(CodexAppServerProtocol.modelListRequest(11))
        assertEquals(11, request.getLong("id"))
        assertEquals("model/list", request.getString("method"))
        assertTrue(request.has("params"))
    }

    @Test
    fun `codex compaction names the thread`() {
        val request = JSONObject(CodexAppServerProtocol.threadCompactStartRequest(12, "thr_1"))
        assertEquals("thread/compact/start", request.getString("method"))
        assertEquals("thr_1", request.getJSONObject("params").getString("threadId"))
    }

    @Test
    fun `codex review defaults to uncommitted changes`() {
        val request = JSONObject(CodexAppServerProtocol.reviewStartRequest(13, "thr_1", null))
        assertEquals("review/start", request.getString("method"))
        val params = request.getJSONObject("params")
        assertEquals("thr_1", params.getString("threadId"))
        assertEquals("uncommittedChanges", params.getJSONObject("target").getString("type"))
    }

    @Test
    fun `codex review with an argument selects the base branch target`() {
        val request = JSONObject(
            CodexAppServerProtocol.reviewStartRequest(14, "thr_1", "origin/main")
        )
        val target = request.getJSONObject("params").getJSONObject("target")
        assertEquals("baseBranch", target.getString("type"))
        assertEquals("origin/main", target.getString("branch"))
    }

    @Test
    fun `codex model list parsing accepts both array names and ignores unusable entries`() {
        val data = CodexAppServerProtocol.modelsFromResult(
            JSONObject("""{"id":11,"result":{"data":[
                {"model":"gpt-5.1-codex","name":"GPT-5.1 Codex","description":"Flagship"},
                {"id":"gpt-5.1-codex-mini","label":"Mini"},
                {"name":"no id, skipped"}
            ]}}""")
        )
        assertEquals(listOf("gpt-5.1-codex", "gpt-5.1-codex-mini"), data.map { it.id })
        assertEquals("GPT-5.1 Codex", data.first().label)
        assertEquals("Mini", data[1].label)

        val models = CodexAppServerProtocol.modelsFromResult(
            JSONObject("""{"result":{"models":[{"model":"a"}]}}""")
        )
        assertEquals(listOf("a"), models.map { it.id })

        // A response this parser cannot read yields nothing instead of a crash.
        assertTrue(CodexAppServerProtocol.modelsFromResult(JSONObject("""{"result":{}}""")).isEmpty())
        assertTrue(CodexAppServerProtocol.modelsFromResult(JSONObject("""{}""")).isEmpty())
    }

    @Test
    fun `codex reads the displayName app-server actually sends`() {
        // Shape measured against codex-cli 0.172.0 `model/list`.
        val data = CodexAppServerProtocol.modelsFromResult(
            JSONObject(
                """{"result":{"data":[
                {"id":"gpt-6.2-sol","model":"gpt-6.2-sol","displayName":"GPT-6.2-Sol",
                 "description":"Fast, go-to model for coding and everyday work."}
            ]}}""",
            ),
        )
        assertEquals("gpt-6.2-sol", data.single().id)
        assertEquals("GPT-6.2-Sol", data.single().label)
        assertTrue(data.single().description.orEmpty().startsWith("Fast"))
    }

    @Test
    fun `claude model list uses the list_models control subtype`() {
        val request = JSONObject(ClaudeStreamJsonProtocol.listModelsRequest("models-1"))
        assertEquals("control_request", request.getString("type"))
        assertEquals("models-1", request.getString("request_id"))
        assertEquals("list_models", request.getJSONObject("request").getString("subtype"))

        // Shape measured against Claude Code 2.1.289.
        val models = ClaudeStreamJsonProtocol.modelsFromControl(
            JSONObject(
                """{"subtype":"success","request_id":"models-1","response":{"models":[
                {"value":"default","resolvedModel":"claude-opus-5-5",
                 "displayName":"Default (recommended)","description":"Use the default model"},
                {"value":"sonnet","displayName":"Sonnet"},
                {"value":"bare"},
                {"displayName":"no value, skipped"}
            ]}}""",
            ),
        )
        assertEquals(listOf("default", "sonnet", "bare"), models.map { it.value })
        assertEquals("Default (recommended)", models.first().label)
        assertEquals("Sonnet", models[1].label)
        assertNull(models[2].label)

        // An empty catalogue is an empty list, and so is a response without one.
        assertTrue(
            ClaudeStreamJsonProtocol.modelsFromControl(
                JSONObject("""{"subtype":"success","response":{"models":[]}}"""),
            ).isEmpty(),
        )
        assertTrue(
            ClaudeStreamJsonProtocol.modelsFromControl(JSONObject("""{"subtype":"success"}""")).isEmpty(),
        )
    }

    @Test
    fun `codex model list is bounded`() {
        val entries = (1..400).joinToString(",") { """{"model":"m$it"}""" }
        val parsed = CodexAppServerProtocol.modelsFromResult(
            JSONObject("""{"result":{"data":[$entries]}}""")
        )
        assertTrue(parsed.size < 400)
        assertTrue(parsed.isNotEmpty())
    }

    // ---- Claude stream-json ----------------------------------------------

    @Test
    fun `claude model switch is a set_model control request`() {
        val request = JSONObject(ClaudeStreamJsonProtocol.setModelRequest("req-1", "claude-sonnet-4.5"))
        assertEquals("control_request", request.getString("type"))
        assertEquals("req-1", request.getString("request_id"))
        val inner = request.getJSONObject("request")
        assertEquals("set_model", inner.getString("subtype"))
        assertEquals("claude-sonnet-4.5", inner.getString("model"))
    }

    @Test
    fun `claude permission switch is a set_permission_mode control request`() {
        val request = JSONObject(
            ClaudeStreamJsonProtocol.setPermissionModeRequest("req-2", "acceptEdits")
        )
        val inner = request.getJSONObject("request")
        assertEquals("set_permission_mode", inner.getString("subtype"))
        assertEquals("acceptEdits", inner.getString("mode"))
    }

    @Test
    fun `claude mode words map to the wire names the SDK expects`() {
        assertEquals("default", ClaudeStreamJsonProtocol.claudeModeOf("default"))
        // The app's own word for the same mode.
        assertEquals("default", ClaudeStreamJsonProtocol.claudeModeOf("ask"))
        assertEquals("plan", ClaudeStreamJsonProtocol.claudeModeOf("PLAN"))
        assertEquals("acceptEdits", ClaudeStreamJsonProtocol.claudeModeOf("acceptEdits"))
        assertEquals("acceptEdits", ClaudeStreamJsonProtocol.claudeModeOf("accept edits"))
        // An invented mode is refused rather than sent.
        assertNull(ClaudeStreamJsonProtocol.claudeModeOf("yolo"))
    }

    // ---- OpenCode HTTP ----------------------------------------------------

    @Test
    fun `opencode command routes follow the detected api line`() {
        assertEquals(
            "/config/providers",
            OpenCodeProtocol.modelsPath(OpenCodeApiVersion.V1),
        )
        assertEquals(
            "/api/model?types=chat",
            OpenCodeProtocol.modelsPath(OpenCodeApiVersion.V2),
        )
        assertEquals(
            "/config/providers",
            OpenCodeProtocol.modelsFallbackPath(OpenCodeApiVersion.V2),
        )
        assertNull(OpenCodeProtocol.modelsFallbackPath(OpenCodeApiVersion.V1))

        assertEquals(
            "/session/ses%201/summarize",
            OpenCodeProtocol.compactPath(OpenCodeApiVersion.V1, "ses 1"),
        )
        // Measured on opencode v2.4.2: compaction is `compact`, and the v2 API has
        // no `summarize` route at all - calling the v1 name is the 405 this replaces.
        assertEquals(
            "/api/session/ses_1/compact",
            OpenCodeProtocol.compactPath(OpenCodeApiVersion.V2, "ses_1"),
        )
        assertEquals(
            "/session/ses_1/summarize",
            OpenCodeProtocol.compactFallbackPath(OpenCodeApiVersion.V2, "ses_1"),
        )
        assertNull(OpenCodeProtocol.compactFallbackPath(OpenCodeApiVersion.V1, "ses_1"))
        // v2 asks nothing of the caller; v1 needs to know which model summarizes.
        assertEquals(false, OpenCodeProtocol.compactNeedsModel(OpenCodeApiVersion.V2))
        assertEquals(true, OpenCodeProtocol.compactNeedsModel(OpenCodeApiVersion.V1))
        // Measured against the live v2.4.2 server: the route **requires a JSON object**
        // and answers `400 {"_tag":"InvalidRequestError","message":"Expected object"}`
        // to a body-less POST, so "no arguments" still has to send `{}`.
        assertEquals("{}", OpenCodeProtocol.compactBody(OpenCodeApiVersion.V2))
        assertNull(OpenCodeProtocol.compactBody(OpenCodeApiVersion.V1))
        assertEquals(
            listOf("modelID", "providerID"),
            JSONObject(
                OpenCodeProtocol.compactBody(OpenCodeApiVersion.V1, "anthropic/claude-sonnet-4.5")!!
            ).keys().asSequence().sorted().toList(),
        )
        assertEquals(
            "/session/ses_1/share",
            OpenCodeProtocol.sharePath(OpenCodeApiVersion.V1, "ses_1"),
        )
        assertEquals(
            "/session/ses_1/diff",
            OpenCodeProtocol.diffFallbackPath(OpenCodeApiVersion.V2, "ses_1"),
        )
    }

    @Test
    fun `opencode side questions use the transient generate route`() {
        // session.generate is documented by the server as "generate transient text
        // from the current session context without modifying the session", which is
        // exactly the `/btw` contract; v1 has no such route, so it is refused
        // rather than guessed at.
        assertEquals(
            "/api/session/ses_1/generate",
            OpenCodeProtocol.asidePath(OpenCodeApiVersion.V2, "ses_1"),
        )
        assertNull(OpenCodeProtocol.asidePath(OpenCodeApiVersion.V1, "ses_1"))

        val body = JSONObject(OpenCodeProtocol.asideBody("what did we change?"))
        val prompt = body.getString("prompt")
        // The instruction the harness's own client sends: answer from context, take
        // no action. Without it a side question becomes a real turn.
        assertTrue(prompt.contains("Do not call any tools and do not take any actions."))
        assertTrue(prompt.contains("quick side question"))
        assertTrue(prompt.endsWith("what did we change?"))

        assertEquals(
            "an aside answer",
            OpenCodeProtocol.asideText(JSONObject("""{"data":{"text":"an aside answer"}}""")),
        )
        assertEquals(
            "bare shape",
            OpenCodeProtocol.asideText(JSONObject("""{"text":"bare shape"}""")),
        )
        assertNull(OpenCodeProtocol.asideText(JSONObject("""{"data":{"text":" "}}""")))
    }

    @Test
    fun `opencode summarize names the model as providerID and modelID`() {
        val body = JSONObject(OpenCodeProtocol.summarizeBody("anthropic/claude-sonnet-4.5")!!)
        assertEquals("anthropic", body.getString("providerID"))
        assertEquals("claude-sonnet-4.5", body.getString("modelID"))
        // A ref this server cannot address is refused before the request.
        assertNull(OpenCodeProtocol.summarizeBody("claude-sonnet-4.5"))
        assertNull(OpenCodeProtocol.summarizeBody(""))
    }

    @Test
    fun `opencode model switch body uses the v2 id field`() {
        val body = JSONObject(OpenCodeProtocol.modelSwitchBody("mock/mock-mini")!!)
        val model = body.getJSONObject("model")
        assertEquals("mock", model.getString("providerID"))
        assertEquals("mock-mini", model.getString("id"))
        assertNull(OpenCodeProtocol.modelSwitchBody("mock-mini"))
    }

    @Test
    fun `opencode share url is read from the shapes the server sends`() {
        assertEquals(
            "https://example/share",
            OpenCodeProtocol.shareUrlFromResponse(
                JSONObject("""{"share":{"url":"https://example/share"}}""")
            ),
        )
        assertEquals(
            "https://example/share",
            OpenCodeProtocol.shareUrlFromResponse(
                JSONObject("""{"data":{"share":{"url":"https://example/share"}}}""")
            ),
        )
        assertEquals(
            "https://example/share",
            OpenCodeProtocol.shareUrlFromResponse(
                JSONObject("""{"shareUrl":"https://example/share"}""")
            ),
        )
        // No link is reported as none; the transcript says the server gave none.
        assertNull(OpenCodeProtocol.shareUrlFromResponse(JSONObject("""{"ok":true}""")))
    }

    @Test
    fun `opencode diff entries keep a patch or a summary`() {
        val diffs = OpenCodeProtocol.diffsFromResponse(
            JSONObject("""{"data":[
                {"file":"a.kt","patch":"--- a\n+++ b"},
                {"file":"b.kt","additions":3,"deletions":1},
                {"patch":"no path"}
            ]}}""")
        )
        assertEquals(3, diffs.size)
        assertEquals("a.kt", diffs[0].path)
        assertEquals("--- a\n+++ b", diffs[0].patch)
        assertEquals("+3 additions, -1 deletions", diffs[1].patch)
        assertNull(diffs[2].path)
        // A changed file the server sent no detail for is still a changed file:
        // it is listed with an empty patch rather than dropped or invented.
        val withNoDetail = OpenCodeProtocol.diffsFromResponse(
            JSONObject("""{"data":[{"file":"c.kt"}]}""")
        )
        assertEquals(1, withNoDetail.size)
        assertEquals("c.kt", withNoDetail.single().path)
        assertEquals("", withNoDetail.single().patch)
        assertTrue(OpenCodeProtocol.diffsFromResponse(JSONObject("""{}""")).isEmpty())
    }

    @Test
    fun `opencode models come from provider model maps and arrays`() {
        val fromMap = OpenCodeProtocol.modelsFromProviders(
            JSONObject("""{"providers":[
                {"id":"mock","name":"Mock","models":{
                    "mock":{"name":"Mock Model"},
                    "mock-mini":{}
                }}
            ]}""")
        )
        assertEquals(listOf("mock/mock", "mock/mock-mini"), fromMap.map { it.ref })
        assertEquals("Mock Model", fromMap.first().label)
        assertNull(fromMap[1].label)

        val fromArray = OpenCodeProtocol.modelsFromProviders(
            JSONObject("""{"data":[{"id":"p","models":[{"id":"m1","name":"One"}]}]}""")
        )
        assertEquals(listOf("p/m1"), fromArray.map { it.ref })

        // A provider without an id cannot form a usable ref.
        assertTrue(
            OpenCodeProtocol.modelsFromProviders(
                JSONObject("""{"providers":[{"models":{"m":{}}}]}""")
            ).isEmpty()
        )
    }

    @Test
    fun `opencode reads the v2 flat model catalogue`() {
        val models = OpenCodeProtocol.modelsFromResponse(
            JSONObject("""{"location":{"directory":"/x"},"data":[
                {"id":"gpt","modelID":"gpt","providerID":"acme","name":"Acme GPT"},
                {"id":"mini","providerID":"acme"},
                {"id":"dup","providerID":"acme","name":"Dup"},
                {"id":"dup","providerID":"acme","name":"Dup"}
            ]}""")
        )
        assertEquals(listOf("acme/dup", "acme/gpt", "acme/mini"), models.map { it.ref })
        assertEquals("Acme GPT", models[1].label)
        assertNull(models[2].label)
        // Nothing here carries variants, so every entry offers none.
        assertTrue(models.all { it.variants.isEmpty() })
    }

    @Test
    fun `effort variants ride the v2 flat catalogue entry`() {
        // Measured shape on `opencode v2.4.2`: each variant is
        // `{id, settings: {reasoningEffort}}`; the id is what the session's
        // model ref carries.
        val models = OpenCodeProtocol.modelsFromResponse(
            JSONObject("""{"data":[
                {"id":"deep","providerID":"homelab","variants":[
                    {"id":"low","settings":{"reasoningEffort":"low"}},
                    {"id":"medium","settings":{"reasoningEffort":"medium"}},
                    {"id":"high","settings":{"reasoningEffort":"high"}}
                ]},
                {"id":"flat","providerID":"homelab"},
                {"id":"broken","providerID":"homelab","variants":[
                    {"settings":{"reasoningEffort":"high"}},
                    {"id":"high"},
                    "not-an-object"
                ]}
            ]}""")
        )
        val deep = models.first { it.ref == "homelab/deep" }
        assertEquals(listOf("low", "medium", "high"), deep.variants)
        // A malformed variant is dropped, not guessed at.
        assertEquals(listOf("high"), models.first { it.ref == "homelab/broken" }.variants)
        assertTrue(models.first { it.ref == "homelab/flat" }.variants.isEmpty())
    }

    @Test
    fun `the effort variant check only answers what the catalogue offers`() {
        val model = OpenCodeProtocol.OpenCodeModel(
            ref = "homelab/qwen",
            label = null,
            variants = listOf("low", "medium", "high"),
        )
        assertEquals("high", OpenCodeProtocol.effortVariant(model, AgentThinkingEffort.HIGH))
        assertNull(OpenCodeProtocol.effortVariant(model, AgentThinkingEffort.XHIGH))
        assertNull(OpenCodeProtocol.effortVariant(model, AgentThinkingEffort.MAX))
        // A model without variants offers nothing, at any level.
        val bare = OpenCodeProtocol.OpenCodeModel(ref = "acme/gpt", label = null)
        for (level in AgentThinkingEffort.offered) {
            assertNull(OpenCodeProtocol.effortVariant(bare, level))
        }
    }

    @Test
    fun `variant refs and switch bodies carry the variant only when given`() {
        val ref = OpenCodeProtocol.modelRef("homelab/qwen", "high")
        assertEquals("homelab", ref?.getString("providerID"))
        assertEquals("qwen", ref?.getString("id"))
        assertEquals("high", ref?.getString("variant"))
        // No variant means the key is absent, so a plain switch drops whatever
        // variant the session carried - measured, not assumed.
        assertFalse(OpenCodeProtocol.modelRef("homelab/qwen")?.has("variant") ?: true)
        assertFalse(OpenCodeProtocol.modelRef("homelab/qwen", "  ")?.has("variant") ?: true)

        val body = JSONObject(OpenCodeProtocol.modelSwitchBody("homelab/qwen", "medium")!!)
        assertEquals("medium", body.getJSONObject("model").getString("variant"))
        val bare = JSONObject(OpenCodeProtocol.modelSwitchBody("homelab/qwen")!!)
        assertFalse(bare.getJSONObject("model").has("variant"))
    }

    @Test
    fun `an empty catalogue is an empty list, not a parse failure`() {
        assertTrue(OpenCodeProtocol.modelsFromResponse(JSONObject("""{"location":{},"data":[]}""")).isEmpty())
        assertTrue(OpenCodeProtocol.modelsFromResponse(JSONObject()).isEmpty())
    }

    @Test
    fun `opencode model list is bounded`() {
        val models = (1..400).joinToString(",") { """"m$it":{}""" }
        val parsed = OpenCodeProtocol.modelsFromProviders(
            JSONObject("""{"providers":[{"id":"p","models":{$models}}]}""")
        )
        assertTrue(parsed.size < 400)
        assertNotNull(parsed.firstOrNull())
    }
}
