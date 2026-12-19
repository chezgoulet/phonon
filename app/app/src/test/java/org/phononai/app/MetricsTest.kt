package org.phononai.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * /metrics is Prometheus text exposition, and every engine-derived number is
 * taken from a real llama-server field. Before a field has been observed its
 * metric family is omitted rather than rendered as a hard-coded zero.
 */
class MetricsTest {

    private fun resource(name: String): String =
        javaClass.getResourceAsStream("/ollama/$name")!!.bufferedReader().readText()

    @Test
    fun `prometheus text renders help type and plain decimal samples`() {
        val text = PrometheusText.render(
            PrometheusSnapshot(
                requestsCompleted = 3,
                requestsInFlight = 1,
                queueDepth = 1,
                estimatedWaitSeconds = 12.5,
                tokensInTotal = 120,
                tokensOutTotal = 45,
                ttftSeconds = 0.302,
                ttftSamples = 2,
                decodeTps = 19.778816,
                promptTps = 89.261805,
                slotCacheHitsTotal = 1,
                slotCacheTokensTotal = 27,
                batteryTemperatureC = 33.2,
                batteryStateOfChargePercent = 80.0,
                thermalStatus = 0,
                thermalPaused = false,
            ),
        )
        val lines = text.trimEnd().split('\n')
        assertTrue(lines.any { it == "# HELP phonon_requests_total Client requests finished by this node (OpenAI /v1 proxy and Ollama /api/chat)." })
        assertTrue(lines.contains("# TYPE phonon_requests_total counter"))
        assertTrue(lines.contains("phonon_requests_total 3"))
        assertTrue(lines.contains("# TYPE phonon_requests_in_flight gauge"))
        assertTrue(lines.contains("phonon_requests_in_flight 1"))
        assertTrue(lines.contains("phonon_queue_depth 1"))
        assertTrue(lines.contains("phonon_queue_estimated_wait_seconds 12.5"))
        assertTrue(lines.contains("phonon_tokens_in_total 120"))
        assertTrue(lines.contains("phonon_tokens_out_total 45"))
        assertTrue(lines.contains("phonon_ttft_seconds 0.302"))
        assertTrue(lines.contains("phonon_decode_tokens_per_second 19.778816"))
        assertTrue(lines.contains("phonon_slot_cache_hits_total 1"))
        assertTrue(lines.contains("phonon_slot_cache_tokens_total 27"))
        assertTrue(lines.contains("phonon_battery_temperature_celsius 33.2"))
        assertTrue(lines.contains("phonon_battery_state_of_charge_percent 80"))
        assertTrue(lines.contains("phonon_thermal_status 0"))
        assertTrue(lines.contains("phonon_thermal_paused 0"))
        // Every sample line is a name followed by a plain decimal number.
        for (line in lines) {
            if (line.startsWith("#") || line.isEmpty()) continue
            val parts = line.split(' ')
            assertEquals("bad sample line: $line", 2, parts.size)
            assertTrue("non-decimal sample: $line", Regex("-?[0-9]+(\\.[0-9]+)?").matches(parts[1]))
        }
    }

    @Test
    fun `unmeasured engine and battery fields are omitted, not zero`() {
        val text = PrometheusText.render(
            PrometheusSnapshot(
                requestsCompleted = 0,
                requestsInFlight = 0,
                queueDepth = 0,
                estimatedWaitSeconds = 0.0,
            ),
        )
        // The app itself measured zero requests and an empty queue.
        assertTrue(text.contains("phonon_requests_total 0"))
        assertTrue(text.contains("phonon_queue_depth 0"))
        // Nothing from llama-server or the battery has been observed yet.
        for (name in listOf(
            "phonon_tokens_in_total",
            "phonon_tokens_out_total",
            "phonon_ttft_seconds",
            "phonon_decode_tokens_per_second",
            "phonon_slot_cache_hits_total",
            "phonon_battery_temperature_celsius",
            "phonon_battery_state_of_charge_percent",
            "phonon_thermal_status",
        )) {
            assertFalse("$name must be omitted before observation", text.contains(name))
        }
    }

    @Test
    fun `non-streaming json response yields usage and engine timings`() {
        val body = """
            {"id":"chatcmpl-1","choices":[{"message":{"content":"hi"}}],
             "usage":{"prompt_tokens":54,"completion_tokens":128},
             "timings":{"prompt_n":54,"prompt_ms":3329.0,"prompt_per_second":16.23,
                        "predicted_n":128,"predicted_per_second":5.92,
                        "cache_n":12}}
        """.trimIndent()
        val sample = EngineResponseMetrics.parse(body)
        assertEquals(54, sample.promptTokens)
        assertEquals(128, sample.completionTokens)
        assertEquals(5.92, sample.decodeTps!!, 0.0001)
        assertEquals(16.23, sample.promptTps!!, 0.0001)
        assertEquals(12, sample.cacheN)
        assertEquals(3329.0, sample.promptMs!!, 0.0001)
    }

    @Test
    fun `recorded SSE stream yields the final usage and timings chunk`() {
        val sample = EngineResponseMetrics.parse(resource("chat-stream.sse"))
        assertEquals(27, sample.promptTokens)
        assertEquals(8, sample.completionTokens)
        assertNotNull(sample.decodeTps)
        assertTrue(sample.decodeTps!! > 19.0)
        assertEquals(0, sample.cacheN)
        assertEquals(302.481, sample.promptMs!!, 0.001)
        assertTrue(sample.promptTps!! > 89.0)
    }

    @Test
    fun `missing fields stay null instead of being invented`() {
        val sample = EngineResponseMetrics.parse("""{"id":"x","choices":[{"message":{"content":"hi"}}]}""")
        assertNull(sample.promptTokens)
        assertNull(sample.completionTokens)
        assertNull(sample.decodeTps)
        assertNull(sample.cacheN)
        val registry = MetricsRegistry()
        registry.observeResponse(sample)
        val snapshot = registry.snapshot()
        assertNull(snapshot.tokensInTotal)
        assertNull(snapshot.decodeTps)
        assertNull(snapshot.slotCacheHitsTotal)
    }

    @Test
    fun `registry accumulates tokens counters and cache hits`() {
        val registry = MetricsRegistry()
        registry.observeResponse(
            EngineMetricsSample(
                promptTokens = 20,
                completionTokens = 5,
                decodeTps = 12.0,
                promptTps = 50.0,
                cacheN = 10,
                promptMs = 400.0,
            ),
        )
        registry.observeResponse(
            EngineMetricsSample(
                promptTokens = 30,
                completionTokens = 7,
                decodeTps = 14.5,
                cacheN = 0,
                promptMs = 250.0,
            ),
        )
        val snapshot = registry.snapshot()
        assertEquals(50L, snapshot.tokensInTotal)
        assertEquals(12L, snapshot.tokensOutTotal)
        assertEquals(1L, snapshot.slotCacheHitsTotal)
        assertEquals(10L, snapshot.slotCacheTokensTotal)
        assertEquals(14.5, snapshot.decodeTps!!, 0.0001)
        assertEquals(0.25, snapshot.ttftSeconds!!, 0.0001)
        assertEquals(2L, snapshot.ttftSamples)
    }

    @Test
    fun `proxy-measured first token is kept over engine prompt_ms`() {
        val registry = MetricsRegistry()
        registry.observeFirstToken(0.75)
        registry.observeResponse(
            EngineMetricsSample(promptTokens = 10, completionTokens = 2, promptMs = 900.0),
            measuredFirstToken = true,
        )
        val snapshot = registry.snapshot()
        assertEquals(0.75, snapshot.ttftSeconds!!, 0.0001)
        assertEquals(1L, snapshot.ttftSamples)
    }

    @Test
    fun `sse scanner fires on the first content delta, not the role-only chunk`() {
        var fired = 0
        val scanner = SseFirstTokenScanner { fired++ }
        val roleOnly = "data: {\"choices\":[{\"delta\":{\"role\":\"assistant\",\"content\":null}}]}\n\n"
        val firstToken = "data: {\"choices\":[{\"delta\":{\"content\":\"Blue\"}}]}\n\n"
        val bytes = (roleOnly + firstToken).toByteArray()
        scanner.feed(bytes, 0, bytes.size)
        assertEquals(1, fired)
        val rest = firstToken.toByteArray()
        scanner.feed(rest, 0, rest.size)
        assertEquals(1, fired)
    }

    @Test
    fun `non-finite samples are omitted instead of rendered as zero`() {
        val text = PrometheusText.render(
            PrometheusSnapshot(
                requestsCompleted = 1,
                requestsInFlight = 0,
                queueDepth = 0,
                estimatedWaitSeconds = Double.NaN,
                ttftSeconds = Double.POSITIVE_INFINITY,
                decodeTps = Double.NEGATIVE_INFINITY,
                promptTps = Double.NaN,
                batteryTemperatureC = Double.NaN,
                batteryStateOfChargePercent = Double.POSITIVE_INFINITY,
            ),
        )
        for (name in listOf(
            "phonon_queue_estimated_wait_seconds",
            "phonon_ttft_seconds",
            "phonon_decode_tokens_per_second",
            "phonon_prompt_tokens_per_second",
            "phonon_battery_temperature_celsius",
            "phonon_battery_state_of_charge_percent",
        )) {
            assertFalse("$name must be omitted when non-finite", text.contains(name))
        }
        assertTrue(text.contains("phonon_requests_total 1"))
    }

    @Test
    fun `non-finite engine samples are not recorded`() {
        val registry = MetricsRegistry()
        registry.observeFirstToken(Double.NaN)
        registry.observeResponse(
            EngineMetricsSample(
                decodeTps = Double.POSITIVE_INFINITY,
                promptTps = Double.NaN,
                promptMs = Double.POSITIVE_INFINITY,
            ),
        )
        val snapshot = registry.snapshot()
        assertNull(snapshot.ttftSeconds)
        assertNull(snapshot.decodeTps)
        assertNull(snapshot.promptTps)
    }
}
