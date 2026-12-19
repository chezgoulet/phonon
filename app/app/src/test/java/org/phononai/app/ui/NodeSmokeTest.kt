package org.phononai.app.ui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeSmokeTest {

    @Test
    fun `prompt matches the release-gate size and shape deterministically`() {
        val a = AgentTurnSmoke.buildPrompt()
        val b = AgentTurnSmoke.buildPrompt()
        assertEquals(a, b)
        assertTrue(a.startsWith(AgentTurnSmoke.PROMPT_PREFIX))
        val body = a.removePrefix(AgentTurnSmoke.PROMPT_PREFIX)
        // The generator stops once the parts exceed target * 4 characters.
        assertTrue("length ${a.length}", a.length >= AgentTurnSmoke.TARGET_PROMPT_TOKENS * 4)
        val words = body.split(Regex("\\s+"))
        assertTrue(words.isNotEmpty())
        val vocab = setOf(
            "lattice", "meadow", "harbour", "lantern", "orchard", "cellar",
            "prairie", "copper", "willow", "granite", "cipher", "tundra",
            "falcon", "marrow", "quartz", "beacon", "thicket", "hollow",
            "raven", "summit", "bramble",
        )
        assertTrue(words.all { it in vocab })
    }

    @Test
    fun `request body uses 128 greedy tokens and one user message`() {
        val body = AgentTurnSmoke.requestJson("qwen", "hello")
        assertEquals("qwen", body.getString("model"))
        assertEquals(128, body.getInt("max_tokens"))
        assertEquals(0, body.getInt("temperature"))
        assertEquals(true, body.getBoolean("ignore_eos"))
        assertEquals(false, body.getBoolean("stream"))
        val messages = body.getJSONArray("messages")
        assertEquals(1, messages.length())
        assertEquals("user", messages.getJSONObject(0).getString("role"))
        assertEquals("hello", messages.getJSONObject(0).getString("content"))
    }

    @Test
    fun `in-flight client request refuses before queueing`() {
        val health = JSONObject()
            .put("state", "ready")
            .put("requests_in_flight", 1)
        assertEquals(AgentTurnSmoke.IN_FLIGHT_MESSAGE, AgentTurnSmoke.refusalReason(health))
        val idle = JSONObject()
            .put("state", "ready")
            .put("requests_in_flight", 0)
        assertNull(AgentTurnSmoke.refusalReason(idle))
        val starting = JSONObject()
            .put("state", "loading")
            .put("requests_in_flight", 0)
        assertTrue(AgentTurnSmoke.refusalReason(starting)!!.contains("not ready"))
    }

    @Test
    fun `response timings become wall clock and prefill decode split`() {
        val raw = """
            {
              "choices": [{"message": {"role": "assistant", "content": "ok"}}],
              "usage": {"prompt_tokens": 2512, "completion_tokens": 128},
              "timings": {
                "prompt_n": 2512,
                "prompt_ms": 26000.0,
                "prompt_per_second": 96.615,
                "predicted_n": 128,
                "predicted_ms": 18000.0,
                "predicted_per_second": 7.111
              }
            }
        """.trimIndent()
        val result = AgentTurnSmoke.parseResult(
            timestamp = "2026-12-19T08:00:00Z",
            wallMs = 44_000,
            rawBody = raw,
            model = "qwen",
        )!!
        assertEquals(44_000, result.wallMs)
        assertEquals(2512, result.promptTokens)
        assertEquals(128, result.completionTokens)
        assertEquals(96.615, result.prefillTps, 1e-6)
        assertEquals(7.111, result.decodeTps, 1e-6)
        assertEquals(26_000.0, result.prefillMs!!, 1e-6)
        assertEquals(18_000.0, result.decodeMs!!, 1e-6)
        val stored = AgentTurnSmoke.parseStored(result.toJson().toString())!!
        assertEquals(result, stored)
    }

    @Test
    fun `missing timings is not stored as a result`() {
        val raw = """{"choices":[{"message":{"content":"ok"}}],"usage":{"prompt_tokens":10}}"""
        assertNull(AgentTurnSmoke.parseResult("t", 1, raw))
    }
}
