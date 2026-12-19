package org.phononai.app.ui

import org.json.JSONArray
import org.json.JSONObject
import org.phononai.app.Settings
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant

/**
 * "Test this node": the same long agent-turn smoke the release gate runs,
 * measured through this phone's own /v1/chat/completions.
 *
 * The gate sends a roughly 2,500-token prompt and asks for 128 generated
 * tokens (tools/smoke-long-prompt.sh). This runner builds the same prompt
 * shape locally, refuses while another client request is in flight, and stores
 * the wall-clock time plus the prefill/decode split from the response's own
 * `timings` block.
 */
data class SmokeResult(
    val timestamp: String,
    val wallMs: Long,
    val promptTokens: Int,
    val completionTokens: Int,
    val prefillTps: Double,
    val decodeTps: Double,
    val prefillMs: Double?,
    val decodeMs: Double?,
    val model: String,
    val promptTargetTokens: Int,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("timestamp", timestamp)
        put("wall_ms", wallMs)
        put("prompt_tokens", promptTokens)
        put("completion_tokens", completionTokens)
        put("prefill_tps", prefillTps)
        put("decode_tps", decodeTps)
        put("prefill_ms", prefillMs ?: JSONObject.NULL)
        put("decode_ms", decodeMs ?: JSONObject.NULL)
        put("model", model)
        put("prompt_target_tokens", promptTargetTokens)
    }
}

sealed class SmokeOutcome {
    data class Success(val result: SmokeResult) : SmokeOutcome()
    data class Refused(val message: String) : SmokeOutcome()
    data class Failed(val message: String) : SmokeOutcome()
}

object AgentTurnSmoke {
    const val TARGET_PROMPT_TOKENS = 2500
    const val MAX_TOKENS = 128
    const val PROMPT_PREFIX = "Summarise the following in one sentence: "
    const val IN_FLIGHT_MESSAGE =
        "A client request is in flight. Wait for it to finish before testing this node."

    // Same vocabulary and seed as tools/smoke-long-prompt.sh, so the prompt is
    // the same size and shape without shipping a 10 KB literal.
    private val WORDS = listOf(
        "lattice", "meadow", "harbour", "lantern", "orchard", "cellar",
        "prairie", "copper", "willow", "granite", "cipher", "tundra",
        "falcon", "marrow", "quartz", "beacon", "thicket", "hollow",
        "raven", "summit", "bramble",
    )

    /**
     * Deterministic ~2,500-token prompt: twelve-word runs until the character
     * budget reaches four characters per target token, matching the release
     * gate's generator.
     */
    fun buildPrompt(
        targetTokens: Int = TARGET_PROMPT_TOKENS,
        seed: Long = 11L,
    ): String {
        val targetChars = targetTokens.coerceAtLeast(1) * 4
        var state = seed
        fun nextWord(): String {
            // 64-bit LCG; deterministic across JVMs and Android versions.
            state = state * 6364136223846793005L + 1442695040888963407L
            val index = ((state ushr 33) % WORDS.size).toInt().let { if (it < 0) -it else it }
            return WORDS[index % WORDS.size]
        }
        val parts = ArrayList<String>()
        var chars = 0
        while (chars < targetChars) {
            val part = (0 until 12).joinToString(" ") { nextWord() }
            parts.add(part)
            chars += part.length + 1
        }
        return PROMPT_PREFIX + parts.joinToString(" ")
    }

    fun requestJson(
        model: String,
        prompt: String,
        maxTokens: Int = MAX_TOKENS,
    ): JSONObject = JSONObject().apply {
        put("model", model)
        put(
            "messages",
            JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("content", prompt)
            }),
        )
        put("max_tokens", maxTokens)
        put("temperature", 0)
        // Always generate the full 128-token turn so decode is comparable.
        put("ignore_eos", true)
        put("stream", false)
    }

    /** Non-null when the health snapshot says the node must not be tested yet. */
    fun refusalReason(health: JSONObject): String? {
        if (health.optInt("requests_in_flight", 0) > 0) return IN_FLIGHT_MESSAGE
        val state = health.optString("state", "loading")
        if (state != "ready") {
            return "The server is not ready yet ($state). Wait until it is serving, then run the test."
        }
        return null
    }

    /**
     * Read `timings` from the non-streaming response. Returns null when the
     * response has no completion or either prefill/decode rate is missing.
     */
    fun parseResult(
        timestamp: String,
        wallMs: Long,
        rawBody: String,
        model: String = "",
        promptTargetTokens: Int = TARGET_PROMPT_TOKENS,
    ): SmokeResult? {
        val root = try {
            JSONObject(rawBody)
        } catch (_: Throwable) {
            return null
        }
        val choices = root.optJSONArray("choices")
        if (choices == null || choices.length() == 0) return null
        val timings = root.optJSONObject("timings") ?: return null
        val prefillTps = timings.optDouble("prompt_per_second", 0.0).takeIf { it > 0.0 } ?: return null
        val decodeTps = timings.optDouble("predicted_per_second", 0.0).takeIf { it > 0.0 } ?: return null
        val usage = root.optJSONObject("usage")
        val promptTokens = timings.optInt("prompt_n", 0)
            .takeIf { it > 0 }
            ?: usage?.optInt("prompt_tokens", 0)
            ?: 0
        val completionTokens = timings.optInt("predicted_n", 0)
            .takeIf { it > 0 }
            ?: usage?.optInt("completion_tokens", 0)
            ?: 0
        val prefillMs = timings.optDouble("prompt_ms", 0.0).takeIf { it > 0.0 }
        val decodeMs = timings.optDouble("predicted_ms", 0.0).takeIf { it > 0.0 }
        return SmokeResult(
            timestamp = timestamp,
            wallMs = wallMs,
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            prefillTps = prefillTps,
            decodeTps = decodeTps,
            prefillMs = prefillMs,
            decodeMs = decodeMs,
            model = model,
            promptTargetTokens = promptTargetTokens,
        )
    }

    /** Parse the stored JSON row back into a result for the Serve card. */
    fun parseStored(raw: String?): SmokeResult? {
        if (raw.isNullOrBlank()) return null
        return try {
            val j = JSONObject(raw)
            val prefill = j.optDouble("prefill_tps", 0.0)
            val decode = j.optDouble("decode_tps", 0.0)
            if (prefill <= 0.0 || decode <= 0.0) return null
            SmokeResult(
                timestamp = j.optString("timestamp", ""),
                wallMs = j.optLong("wall_ms", 0),
                promptTokens = j.optInt("prompt_tokens", 0),
                completionTokens = j.optInt("completion_tokens", 0),
                prefillTps = prefill,
                decodeTps = decode,
                prefillMs = if (j.isNull("prefill_ms")) null else j.optDouble("prefill_ms"),
                decodeMs = if (j.isNull("decode_ms")) null else j.optDouble("decode_ms"),
                model = j.optString("model", ""),
                promptTargetTokens = j.optInt("prompt_target_tokens", TARGET_PROMPT_TOKENS),
            )
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Run the test against the app's own API. Blocking: call from IO.
     */
    fun run(settings: Settings): SmokeOutcome {
        val base = "http://${settings.apiHost()}:${settings.port}"
        val health = try {
            requestJson("GET", "$base/health", settings, null, 5_000)
        } catch (t: Throwable) {
            return SmokeOutcome.Failed(
                "Could not read /health: ${t.javaClass.simpleName}: ${t.message}",
            )
        }
        refusalReason(health)?.let { return SmokeOutcome.Refused(it) }

        val prompt = buildPrompt()
        val payload = requestJson(settings.alias, prompt)
        val startedAtMs = System.currentTimeMillis()
        val startNs = System.nanoTime()
        val response = try {
            postJson("$base/v1/chat/completions", settings, payload.toString())
        } catch (t: Throwable) {
            return SmokeOutcome.Failed(
                "Test request failed: ${t.javaClass.simpleName}: ${t.message}",
            )
        }
        val wallMs = (System.nanoTime() - startNs) / 1_000_000L
        if (response.first != 200) {
            val detail = response.second.trim().take(240)
            return SmokeOutcome.Failed(
                "HTTP ${response.first}" + if (detail.isBlank()) "" else ": $detail",
            )
        }
        val result = parseResult(
            timestamp = Instant.ofEpochMilli(startedAtMs).toString(),
            wallMs = wallMs,
            rawBody = response.second,
            model = settings.alias,
        ) ?: return SmokeOutcome.Failed(
            "The response carried no prefill/decode timings. Is the server running this build?",
        )
        settings.appendNodeSmoke(result.toJson())
        return SmokeOutcome.Success(result)
    }

    private fun requestJson(
        method: String,
        url: String,
        settings: Settings,
        body: String?,
        readTimeoutMs: Int,
    ): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 5_000
            conn.readTimeout = readTimeoutMs
            if (settings.apiKey.isNotBlank() && !url.endsWith("/health")) {
                conn.setRequestProperty("Authorization", "Bearer ${settings.apiKey}")
            }
            val text = if (method == "GET") {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            } else {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Accept", "application/json")
                conn.outputStream.use { it.write(body.orEmpty().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            }
            return JSONObject(text)
        } finally {
            try {
                conn.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun postJson(
        url: String,
        settings: Settings,
        body: String,
    ): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 5_000
            conn.readTimeout = 900_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json")
            if (settings.apiKey.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer ${settings.apiKey}")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            return code to text
        } finally {
            try {
                conn.disconnect()
            } catch (_: Throwable) {
            }
        }
    }
}
