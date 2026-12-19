package org.phononai.app

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * android.util.Log is a stub that throws under JVM unit tests (and is a no-op
 * in the desktop harness). Keep logging safe there without changing what the
 * device logs.
 */
private object Log {
    fun i(tag: String, message: String) {
        try {
            android.util.Log.i(tag, message)
        } catch (_: Throwable) {
        }
    }

    fun w(tag: String, message: String) {
        try {
            android.util.Log.w(tag, message)
        } catch (_: Throwable) {
        }
    }

    fun e(tag: String, message: String) {
        try {
            android.util.Log.e(tag, message)
        } catch (_: Throwable) {
        }
    }
}

interface ApiHandler {
    fun healthJson(): String
    fun isReady(): Boolean
    fun logs(): String
    fun downloadJson(): String
    /**
     * Start a download. [force] accepts a transient memory warning; the hard
     * refusal for a model too large for the phone is never overridable.
     */
    fun startDownload(url: String?, force: Boolean = false): String

    /** Start a catalog download by entry id: the only path that carries a hash. */
    fun startCatalogDownload(id: String, force: Boolean = false): String
    fun startServer(): String
    fun stopServer()
    fun settingsJson(): String
    fun updateSettings(body: String): String
    fun recordResponseBody(body: String)
    fun requestStarted(path: String)
    fun requestFinished(path: String)

    /** One observed time to first token, in seconds, measured by the proxy. */
    fun recordFirstToken(seconds: Double) {}

    /** Prometheus text exposition for `GET /metrics`. */
    fun metricsText(): String = ""

    /** Seconds a client should wait before retrying during a server reload. */
    fun restartRetryAfterSeconds(): Int = 1

    /**
     * The one model this node serves, described for the Ollama-compatible
     * surface (`/api/tags`, `/api/show`, and the name echoed by `/api/chat`).
     * Read from the same settings the engine is launched with, so a model
     * switch moves the advertised name with it.
     */
    fun servedModel(): OllamaCompat.ServedModel

    /** A serialized reload is in flight; control endpoints answer 503. */
    fun isRestarting(): Boolean

    /** The bind-time invariant failed; refuse to listen and report it. */
    fun refuseUnsafeExposure(message: String)
}

/**
 * Bounded admission for completion requests. llama-server has one slot, so
 * one completion runs while at most [maxQueued] wait behind it; a request past
 * that is refused with a measured-estimate retry hint instead of parking on a
 * socket. [clockMs] is injectable so the wait estimate is testable off-device.
 */
class QueueGate(
    private val maxActive: Int = 1,
    private val maxQueued: Int = 1,
    private val defaultEstimateMs: Long = 30_000L,
    private val maxQueueWaitMs: Long = 120_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    sealed class Admission {
        data class Admitted(val lease: Lease, val queued: Boolean) : Admission()
        data class Rejected(
            val retryAfterSeconds: Int,
            val estimatedWaitSeconds: Double,
        ) : Admission()
    }

    class Lease internal constructor(
        private val gate: QueueGate,
        private val startedAtMs: Long,
    ) : AutoCloseable {
        private val released = AtomicBoolean(false)

        override fun close() = release()

        fun release() {
            if (released.compareAndSet(false, true)) gate.releaseActive(startedAtMs)
        }
    }

    data class State(
        val active: Int,
        val queueDepth: Int,
        val estimatedWaitSeconds: Double,
    )

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val activeStarts = ArrayList<Long>()
    private val durationsMs = ArrayDeque<Long>()
    private var queued = 0

    /** Block until this request owns the slot or is refused. */
    fun acquire(): Admission {
        lock.lock()
        try {
            if (activeStarts.size < maxActive && queued == 0) {
                val started = clockMs()
                activeStarts.add(started)
                return Admission.Admitted(Lease(this, started), queued = false)
            }
            if (queued >= maxQueued) return rejectedLocked()
            queued++
            val deadlineNs = System.nanoTime() + maxQueueWaitMs * 1_000_000L
            try {
                while (true) {
                    if (activeStarts.size < maxActive) {
                        queued--
                        val started = clockMs()
                        activeStarts.add(started)
                        return Admission.Admitted(Lease(this, started), queued = true)
                    }
                    val remainingNs = deadlineNs - System.nanoTime()
                    if (remainingNs <= 0L) {
                        queued--
                        return rejectedLocked()
                    }
                    changed.awaitNanos(remainingNs)
                }
            } catch (_: InterruptedException) {
                queued = (queued - 1).coerceAtLeast(0)
                Thread.currentThread().interrupt()
                return rejectedLocked()
            }
        } finally {
            lock.unlock()
        }
    }

    private fun releaseActive(startedAtMs: Long) {
        lock.withLock {
            val idx = activeStarts.indexOfFirst { it == startedAtMs }
            if (idx >= 0) activeStarts.removeAt(idx)
            val duration = (clockMs() - startedAtMs).coerceAtLeast(1L)
            durationsMs.addLast(duration)
            while (durationsMs.size > MAX_DURATION_SAMPLES) durationsMs.removeFirst()
            changed.signalAll()
        }
    }

    private fun estimateWaitMsLocked(nowMs: Long): Double {
        val sampleMs = durationsMs.takeIf { it.isNotEmpty() }?.average() ?: defaultEstimateMs.toDouble()
        if (activeStarts.isEmpty() && queued == 0) return 0.0
        val activeWait = if (activeStarts.size >= maxActive) {
            activeStarts.maxOfOrNull { start ->
                (sampleMs - (nowMs - start)).coerceAtLeast(0.0)
            } ?: 0.0
        } else {
            0.0
        }
        val queueWait = queued.coerceAtLeast(0) * sampleMs
        return activeWait + queueWait
    }

    private fun rejectedLocked(): Admission.Rejected {
        val waitMs = estimateWaitMsLocked(clockMs())
        val seconds = waitMs / 1000.0
        val retry = kotlin.math.ceil(seconds).toInt().coerceAtLeast(1)
        return Admission.Rejected(retry, seconds)
    }

    fun state(): State = lock.withLock {
        val now = clockMs()
        State(
            active = activeStarts.size,
            queueDepth = queued,
            estimatedWaitSeconds = estimateWaitMsLocked(now) / 1000.0,
        )
    }

    fun retryAfterSeconds(): Int = lock.withLock {
        val waitMs = estimateWaitMsLocked(clockMs())
        kotlin.math.ceil(waitMs / 1000.0).toInt().coerceAtLeast(1)
    }

    private companion object {
        const val MAX_DURATION_SAMPLES = 16
    }
}

/** One engine-measured sample extracted from a llama-server response. */
data class EngineMetricsSample(
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val decodeTps: Double? = null,
    val promptTps: Double? = null,
    val cacheN: Int? = null,
    val promptMs: Double? = null,
)

/**
 * Minimal recursive-descent JSON reader for the response fields we inspect.
 * Kept local so the desktop proxy harness (whose org.json stub is tiny) can
 * compile and run the same parsing code as the app.
 */
private object MiniJson {
    @Suppress("UNCHECKED_CAST")
    fun parseObject(text: String): Map<String, Any?>? = try {
        Parser(text).parseDocument() as? Map<String, Any?>
    } catch (_: Throwable) {
        null
    }

    private class Parser(private val s: String) {
        private var i = 0

        fun parseDocument(): Any? {
            val value = parseValue()
            skipWs()
            return value
        }

        private fun skipWs() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        private fun parseValue(): Any? {
            skipWs()
            if (i >= s.length) throw IllegalArgumentException("unexpected end of JSON")
            return when (val c = s[i]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> {
                    expect("true")
                    true
                }
                'f' -> {
                    expect("false")
                    false
                }
                'n' -> {
                    expect("null")
                    null
                }
                else -> parseNumber()
            }
        }

        private fun expect(word: String) {
            if (!s.startsWith(word, i)) throw IllegalArgumentException("bad JSON token")
            i += word.length
        }

        private fun parseObject(): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            i++ // {
            skipWs()
            if (i < s.length && s[i] == '}') {
                i++
                return out
            }
            while (true) {
                skipWs()
                if (i >= s.length || s[i] != '"') throw IllegalArgumentException("bad JSON key")
                val key = parseString()
                skipWs()
                if (i >= s.length || s[i] != ':') throw IllegalArgumentException("missing colon")
                i++
                out[key] = parseValue()
                skipWs()
                if (i >= s.length) throw IllegalArgumentException("unterminated JSON object")
                when (s[i]) {
                    ',' -> i++
                    '}' -> {
                        i++
                        return out
                    }
                    else -> throw IllegalArgumentException("bad JSON separator")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            val out = ArrayList<Any?>()
            i++ // [
            skipWs()
            if (i < s.length && s[i] == ']') {
                i++
                return out
            }
            while (true) {
                out.add(parseValue())
                skipWs()
                if (i >= s.length) throw IllegalArgumentException("unterminated JSON array")
                when (s[i]) {
                    ',' -> i++
                    ']' -> {
                        i++
                        return out
                    }
                    else -> throw IllegalArgumentException("bad JSON separator")
                }
            }
        }

        private fun parseString(): String {
            val out = StringBuilder()
            i++ // opening quote
            while (i < s.length) {
                val c = s[i++]
                when (c) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (i >= s.length) throw IllegalArgumentException("bad JSON escape")
                        when (val e = s[i++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) throw IllegalArgumentException("bad unicode escape")
                                val hex = s.substring(i, i + 4)
                                i += 4
                                out.append(hex.toInt(16).toChar())
                            }
                            else -> throw IllegalArgumentException("bad JSON escape")
                        }
                    }
                    else -> out.append(c)
                }
            }
            throw IllegalArgumentException("unterminated JSON string")
        }

        private fun parseNumber(): Double {
            val start = i
            if (i < s.length && (s[i] == '-' || s[i] == '+')) i++
            while (i < s.length) {
                val c = s[i]
                if (c.isDigit() || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') i++ else break
            }
            if (i == start) throw IllegalArgumentException("bad JSON number")
            return s.substring(start, i).toDoubleOrNull()
                ?: throw IllegalArgumentException("bad JSON number")
        }
    }
}

/**
 * Reads only fields llama-server actually reported: `usage` / `timings` in a
 * JSON response, or the same objects on the `data:` lines of an SSE stream.
 * Missing fields stay null; nothing is synthesized.
 */
object EngineResponseMetrics {
    fun parse(body: String): EngineMetricsSample {
        val trimmed = body.trimStart()
        if (trimmed.startsWith("{")) return parseObject(trimmed, EngineMetricsSample())
        var sample = EngineMetricsSample()
        for (line in body.lineSequence()) {
            val text = line.trim()
            if (!text.startsWith("data:")) continue
            val payload = text.substring(5).trim()
            if (payload.isEmpty() || payload == "[DONE]" || !payload.startsWith("{")) continue
            sample = parseObject(payload, sample)
        }
        return sample
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseObject(text: String, base: EngineMetricsSample): EngineMetricsSample {
        val obj = MiniJson.parseObject(text) ?: return base
        var out = base
        (obj["usage"] as? Map<String, Any?>)?.let { usage ->
            out = out.copy(
                promptTokens = usage.intOrNull("prompt_tokens") ?: out.promptTokens,
                completionTokens = usage.intOrNull("completion_tokens") ?: out.completionTokens,
            )
        }
        (obj["timings"] as? Map<String, Any?>)?.let { timings ->
            out = out.copy(
                promptTokens = out.promptTokens ?: timings.intOrNull("prompt_n"),
                completionTokens = out.completionTokens ?: timings.intOrNull("predicted_n"),
                decodeTps = timings.doubleOrNull("predicted_per_second") ?: out.decodeTps,
                promptTps = timings.doubleOrNull("prompt_per_second") ?: out.promptTps,
                cacheN = timings.intOrNull("cache_n") ?: out.cacheN,
                promptMs = timings.doubleOrNull("prompt_ms") ?: out.promptMs,
            )
        }
        return out
    }

    private fun Map<String, Any?>.intOrNull(key: String): Int? = when (val value = this[key]) {
        is Number -> value.toInt()
        is String -> value.toIntOrNull()
        else -> null
    }

    private fun Map<String, Any?>.doubleOrNull(key: String): Double? = when (val value = this[key]) {
        is Number -> value.toDouble()
        is String -> value.toDoubleOrNull()
        else -> null
    }?.takeIf { it.isFinite() }
}

/** Accumulates response-derived metrics; fields stay null until observed. */
class MetricsRegistry {
    data class EngineMetrics(
        val tokensInTotal: Long? = null,
        val tokensOutTotal: Long? = null,
        val slotCacheHitsTotal: Long? = null,
        val slotCacheTokensTotal: Long? = null,
        val ttftSeconds: Double? = null,
        val ttftSamples: Long? = null,
        val decodeTps: Double? = null,
        val promptTps: Double? = null,
    )

    private val lock = Any()
    private var tokensIn = 0L
    private var tokensOut = 0L
    private var tokenSamples = 0L
    private var cacheHits = 0L
    private var cacheTokens = 0L
    private var cacheSamples = 0L
    private var lastTtftSeconds: Double? = null
    private var ttftSamples = 0L
    private var lastDecodeTps: Double? = null
    private var lastPromptTps: Double? = null

    fun observeResponse(sample: EngineMetricsSample, measuredFirstToken: Boolean = false) {
        synchronized(lock) {
            if (sample.promptTokens != null || sample.completionTokens != null) {
                sample.promptTokens?.let { tokensIn += it.coerceAtLeast(0).toLong() }
                sample.completionTokens?.let { tokensOut += it.coerceAtLeast(0).toLong() }
                tokenSamples++
            }
            sample.decodeTps?.takeIf { it.isFinite() && it > 0.0 }?.let { lastDecodeTps = it }
            sample.promptTps?.takeIf { it.isFinite() && it > 0.0 }?.let { lastPromptTps = it }
            sample.cacheN?.let { raw ->
                val n = raw.coerceAtLeast(0)
                cacheSamples++
                cacheTokens += n.toLong()
                if (n > 0) cacheHits++
            }
            if (!measuredFirstToken) {
                sample.promptMs?.takeIf { it.isFinite() && it > 0.0 }?.let { recordTtftLocked(it / 1000.0) }
            }
        }
    }

    fun observeFirstToken(seconds: Double) {
        if (!seconds.isFinite() || seconds <= 0.0) return
        synchronized(lock) { recordTtftLocked(seconds) }
    }

    private fun recordTtftLocked(seconds: Double) {
        lastTtftSeconds = seconds
        ttftSamples++
    }

    fun snapshot(): EngineMetrics = synchronized(lock) {
        EngineMetrics(
            tokensInTotal = if (tokenSamples > 0) tokensIn else null,
            tokensOutTotal = if (tokenSamples > 0) tokensOut else null,
            slotCacheHitsTotal = if (cacheSamples > 0) cacheHits else null,
            slotCacheTokensTotal = if (cacheSamples > 0) cacheTokens else null,
            ttftSeconds = lastTtftSeconds,
            ttftSamples = if (ttftSamples > 0) ttftSamples else null,
            decodeTps = lastDecodeTps,
            promptTps = lastPromptTps,
        )
    }
}

/** The scalar values rendered into the Prometheus text exposition. */
data class PrometheusSnapshot(
    val requestsCompleted: Long,
    val requestsInFlight: Int,
    val queueDepth: Int,
    val estimatedWaitSeconds: Double?,
    val tokensInTotal: Long? = null,
    val tokensOutTotal: Long? = null,
    val ttftSeconds: Double? = null,
    val ttftSamples: Long? = null,
    val decodeTps: Double? = null,
    val promptTps: Double? = null,
    val slotCacheHitsTotal: Long? = null,
    val slotCacheTokensTotal: Long? = null,
    val batteryTemperatureC: Double? = null,
    val batteryStateOfChargePercent: Double? = null,
    val thermalStatus: Int? = null,
    val thermalPaused: Boolean? = null,
)

/** Prometheus text exposition format (version 0.0.4). */
object PrometheusText {
    fun render(snapshot: PrometheusSnapshot): String = buildString {
        family(
            "phonon_requests_total",
            "Client requests finished by this node (OpenAI /v1 proxy and Ollama /api/chat).",
            "counter",
            snapshot.requestsCompleted.toString(),
        )
        family(
            "phonon_requests_in_flight",
            "Client requests currently being proxied to llama-server.",
            "gauge",
            snapshot.requestsInFlight.toString(),
        )
        family(
            "phonon_queue_depth",
            "Completion requests waiting for the single llama-server slot.",
            "gauge",
            snapshot.queueDepth.toString(),
        )
        snapshot.estimatedWaitSeconds?.takeIf { it.isFinite() }?.let {
            family(
                "phonon_queue_estimated_wait_seconds",
                "Estimated wait before a new completion can start, from observed request durations.",
                "gauge",
                decimal(it),
            )
        }
        snapshot.tokensInTotal?.let {
            family(
                "phonon_tokens_in_total",
                "Prompt tokens reported by llama-server responses.",
                "counter",
                it.toString(),
            )
        }
        snapshot.tokensOutTotal?.let {
            family(
                "phonon_tokens_out_total",
                "Completion tokens reported by llama-server responses.",
                "counter",
                it.toString(),
            )
        }
        snapshot.ttftSeconds?.takeIf { it.isFinite() }?.let {
            family(
                "phonon_ttft_seconds",
                "Most recent time to first token measured by the proxy or reported as prompt_ms.",
                "gauge",
                decimal(it),
            )
        }
        snapshot.ttftSamples?.let {
            family(
                "phonon_ttft_samples_total",
                "Time-to-first-token observations recorded.",
                "counter",
                it.toString(),
            )
        }
        snapshot.decodeTps?.takeIf { it.isFinite() }?.let {
            family(
                "phonon_decode_tokens_per_second",
                "Most recent decode rate reported by llama-server timings.",
                "gauge",
                decimal(it),
            )
        }
        snapshot.promptTps?.takeIf { it.isFinite() }?.let {
            family(
                "phonon_prompt_tokens_per_second",
                "Most recent prefill rate reported by llama-server timings.",
                "gauge",
                decimal(it),
            )
        }
        snapshot.slotCacheHitsTotal?.let {
            family(
                "phonon_slot_cache_hits_total",
                "Responses whose llama-server timings reported cache_n > 0 (prompt tokens reused from cache).",
                "counter",
                it.toString(),
            )
        }
        snapshot.slotCacheTokensTotal?.let {
            family(
                "phonon_slot_cache_tokens_total",
                "Prompt tokens reused from llama-server's slot cache (timings.cache_n).",
                "counter",
                it.toString(),
            )
        }
        snapshot.batteryTemperatureC?.takeIf { it.isFinite() }?.let {
            family(
                "phonon_battery_temperature_celsius",
                "Battery temperature sampled on the thermal monitor tick.",
                "gauge",
                decimal(it),
            )
        }
        snapshot.batteryStateOfChargePercent?.takeIf { it.isFinite() }?.let {
            family(
                "phonon_battery_state_of_charge_percent",
                "Battery state of charge from the platform battery broadcast.",
                "gauge",
                decimal(it),
            )
        }
        snapshot.thermalStatus?.let {
            family(
                "phonon_thermal_status",
                "Android PowerManager thermal status (0 none .. 6 shutdown).",
                "gauge",
                it.toString(),
            )
        }
        snapshot.thermalPaused?.let {
            family(
                "phonon_thermal_paused",
                "1 while the server is paused by the thermal policy, else 0.",
                "gauge",
                if (it) "1" else "0",
            )
        }
    }

    private fun StringBuilder.family(
        name: String,
        help: String,
        type: String,
        value: String,
    ) {
        append("# HELP ").append(name).append(' ').append(help).append("\n")
        append("# TYPE ").append(name).append(' ').append(type).append("\n")
        append(name).append(' ').append(value).append("\n")
    }

    private fun decimal(value: Double): String {
        // Callers omit non-finite samples; never turn one into a fake zero.
        check(value.isFinite()) { "non-finite Prometheus sample" }
        return BigDecimal.valueOf(value)
            .setScale(6, RoundingMode.HALF_UP)
            .stripTrailingZeros()
            .toPlainString()
    }
}

/**
 * Scans an SSE response until the first content/reasoning/tool-call token
 * arrives, so the proxy can record a real time to first token.
 */
class SseFirstTokenScanner(private val onFirstToken: () -> Unit) {
    private val line = StringBuilder()
    private var fired = false

    fun feed(buffer: ByteArray, offset: Int, length: Int) {
        if (fired) return
        val end = offset + length
        for (i in offset until end) {
            val b = buffer[i]
            if (b == '\n'.code.toByte()) {
                processLine(line.toString())
                line.setLength(0)
                if (fired) return
            } else if (line.length < MAX_LINE_CHARS) {
                line.append(b.toInt().toChar())
            }
        }
    }

    private fun processLine(raw: String) {
        val text = raw.trim()
        if (!text.startsWith("data:")) return
        val payload = text.substring(5).trim()
        if (payload.isEmpty() || payload == "[DONE]" || !payload.startsWith("{")) return
        val obj = MiniJson.parseObject(payload) ?: return
        if (!carriesToken(obj)) return
        fired = true
        onFirstToken()
    }

    @Suppress("UNCHECKED_CAST")
    private fun carriesToken(chunk: Map<String, Any?>): Boolean {
        val choices = chunk["choices"] as? List<*> ?: return false
        for (item in choices) {
            val choice = item as? Map<String, Any?> ?: continue
            val delta = choice["delta"] as? Map<String, Any?>
            if (delta != null && (
                    hasText(delta["content"]) ||
                        hasText(delta["reasoning_content"]) ||
                        ((delta["tool_calls"] as? List<*>)?.isNotEmpty() == true)
                    )
            ) {
                return true
            }
            if (hasText(choice["text"])) return true
        }
        return false
    }

    private fun hasText(value: Any?): Boolean = when (value) {
        null -> false
        is String -> value.isNotEmpty()
        else -> true
    }

    private companion object {
        const val MAX_LINE_CHARS = 1_048_576
    }
}

/**
 * One port for operators: /health, /logs, /model/download,
 * /server/{start,stop}, /settings and a transparent proxy for everything
 * under /v1/.
 *
 * The proxy deliberately speaks raw HTTP rather than re-implementing the
 * OpenAI schema. It relays chunked responses as they arrive (SSE streaming
 * works), and it fails with 503/502 instead of hanging when the backend is
 * not there.
 */
/** The settings surface ApiServer needs; allows HTTP tests without Android. */
interface ApiServerSettings {
    val apiKey: String
    val backendPort: Int
    val rateLimitPerMin: Int
    val modelPath: String
    val configLock: Any
    fun backendHost(): String
}

private class SettingsApiConfig(private val settings: Settings) : ApiServerSettings {
    override val apiKey: String get() = settings.apiKey
    override val backendPort: Int get() = settings.backendPort
    override val rateLimitPerMin: Int get() = settings.rateLimitPerMin
    override val modelPath: String get() = settings.modelPath
    override val configLock: Any get() = settings.configLock
    override fun backendHost(): String = settings.backendHost()
}

class ApiServer(
    private val settings: ApiServerSettings,
    private val api: ApiHandler,
    private val bindAddress: String,
    private val port: Int,
    /** Key to check at bind time; the settings value is committed after bind. */
    private val bindKey: String? = null,
    /** Shared admission state so /health and /metrics can report queue depth. */
    private val queueGate: QueueGate = QueueGate(),
    /** Injectable clock for deterministic TTFT timing tests. */
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    constructor(
        settings: Settings,
        api: ApiHandler,
        bindAddress: String,
        port: Int,
        bindKey: String? = null,
        queueGate: QueueGate = QueueGate(),
        nowMs: () -> Long = { System.currentTimeMillis() },
    ) : this(SettingsApiConfig(settings), api, bindAddress, port, bindKey, queueGate, nowMs)
    @Volatile private var running = false
    @Volatile private var stopped = false
    @Volatile private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var retryThread: Thread? = null
    /**
     * Bounded on purpose: a cached pool grows one thread per accepted
     * connection without limit, so a burst of stalled readers could exhaust
     * the process. Past the queue the pool rejects and the connection is
     * answered 503 and closed instead.
     */
    private val clients = ThreadPoolExecutor(
        MAX_WORKERS,
        MAX_WORKERS,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(MAX_QUEUED),
        { r -> Thread(r, "phonon-http-client").apply { isDaemon = true } },
    )

    /** Drops a connection whose reader has stopped draining our writes. */
    private val stallWatchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "phonon-http-stall").apply { isDaemon = true }
    }

    /** Shared budget for the control routes and /v1; see [RateLimiter]. */
    private val rateLimiter = RateLimiter({ settings.rateLimitPerMin }, Settings.RATE_LIMIT_BURST)

    /**
     * Bind synchronously without accepting. The caller closes the old
     * listener and opens this one inside the settings request, before its
     * response is written, so no client that observes the response can find
     * the port unbound. Any failure is reported to the caller rather than
     * being retried in the background.
     */
    fun bind(): Boolean {
        if (serverSocket != null) return true
        if (stopped) return false
        val socket = synchronized(settings.configLock) {
            if (stopped) return false
            val key = bindKey ?: settings.apiKey
            // Assert the invariant at the last possible moment, and hold the
            // settings lock across check+bind so a concurrent key change
            // cannot race the listener onto the LAN. The socket is not bound
            // before this check passes.
            if (!Settings.isLoopbackBind(bindAddress) && key.isBlank()) {
                val message = "bind_address requires api_key"
                Log.e(TAG, "refusing to bind $bindAddress:$port: $message")
                api.refuseUnsafeExposure(message)
                return false
            }
            // The port was just released by stop(). On a busy port the
            // kernel can take a moment to make it reusable, so retry briefly
            // instead of losing the settings change.
            var bound: ServerSocket? = null
            var last: Throwable? = null
            for (attempt in 0 until BIND_ATTEMPTS) {
                if (stopped) return false
                try {
                    bound = openSocket()
                    break
                } catch (t: Throwable) {
                    last = t
                    if (attempt + 1 < BIND_ATTEMPTS) {
                        try {
                            Thread.sleep(BIND_RETRY_MS)
                        } catch (_: InterruptedException) {
                        }
                    }
                }
            }
            if (bound == null) {
                Log.e(
                    TAG,
                    "could not bind $bindAddress:$port: ${last?.message} [$instanceTag]",
                )
                return false
            }
            // stop() may have won the race while the bind was in progress.
            if (stopped) {
                try {
                    bound.close()
                } catch (_: Throwable) {
                }
                return false
            }
            bound
        }
        serverSocket = socket
        Log.i(TAG, "API listening on $bindAddress:$port [$instanceTag]")
        return true
    }

    private val instanceTag: String
        get() = Integer.toHexString(System.identityHashCode(this))

    private fun openSocket(): ServerSocket {
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
        } catch (_: Throwable) {
        }
        try {
            socket.bind(InetSocketAddress(InetAddress.getByName(bindAddress), port), 50)
        } catch (t: Throwable) {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
            throw t
        }
        return socket
    }

    /** Start accepting on a socket that [bind] already opened. */
    fun startAccepting() {
        if (stopped || serverSocket == null) return
        running = true
        if (acceptThread?.isAlive == true) return
        acceptThread = thread(name = "phonon-api", isDaemon = true) { acceptLoop() }
    }

    /** Boot path: bind and accept, retrying if the address is not up yet. */
    fun start() {
        if (running || stopped) return
        running = true
        if (bind()) {
            startAccepting()
            return
        }
        retryThread = thread(name = "phonon-api-retry", isDaemon = true) {
            while (running && !stopped) {
                try {
                    Thread.sleep(5_000)
                } catch (_: InterruptedException) {
                    return@thread
                }
                if (!running || stopped) return@thread
                if (bind()) {
                    startAccepting()
                    return@thread
                }
            }
        }
    }

    fun stop() {
        stopped = true
        running = false
        val closing = serverSocket
        serverSocket = null
        try {
            closing?.close()
            Log.i(TAG, "API stopped $bindAddress:$port [$instanceTag]")
        } catch (t: Throwable) {
            Log.w(TAG, "API stop failed $bindAddress:$port: ${t.message} [$instanceTag]")
        }
        acceptThread?.interrupt()
        acceptThread = null
        retryThread?.interrupt()
        retryThread = null
        // Not shutdownNow: the request that triggered a rebind is still
        // running on this instance and must be able to write its response.
        clients.shutdown()
        stallWatchdog.shutdownNow()
    }

    private fun acceptLoop() {
        while (running) {
            val socket = serverSocket ?: break
            val client = try {
                socket.accept()
            } catch (t: Throwable) {
                if (running) Log.e(TAG, "accept failed: ${t.message}")
                break
            }
            try {
                clients.execute { handle(client) }
            } catch (_: RejectedExecutionException) {
                // The pool is bounded; refuse politely rather than park the
                // connection in an unbounded wait for a worker. The retry hint
                // is the queue gate's estimate, not a constant.
                val retry = queueGate.retryAfterSeconds()
                try {
                    respond(
                        BufferedOutputStream(client.getOutputStream()), 429,
                        "application/json; charset=utf-8",
                        JSONObject().apply {
                            put("error", "server busy")
                            put("retry_after_s", retry)
                        }.toString().toByteArray(),
                        mapOf("Retry-After" to retry.toString()),
                    )
                } catch (_: Throwable) {
                }
                try {
                    client.close()
                } catch (_: Throwable) {
                }
            } catch (_: Throwable) {
                try {
                    client.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            s.soTimeout = CLIENT_READ_TIMEOUT_MS
            val guard = GuardedOutput(s.getOutputStream())
            val watchdog = armStallGuard(s, guard)
            try {
                val input = BufferedInputStream(s.getInputStream())
                val output = BufferedOutputStream(guard)
                // Only the request head is read before the rate limit and the
                // key check. The body is read in route(), after both pass, so
                // an unauthenticated client cannot make us buffer anything
                // larger than a header block.
                val head = readHead(input, s, s.inetAddress.hostAddress ?: "") ?: return
                s.soTimeout = CLIENT_READ_TIMEOUT_MS
                route(head, input, output, s)
                output.flush()
            } catch (t: Throwable) {
                Log.w(TAG, "request failed: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                watchdog?.cancel(false)
            }
        }
    }

    /**
     * A socket has no write timeout: a reader that stops reading parks the
     * worker in write() until the kernel gives up, which can be long enough to
     * matter. This closes the connection once a single write has been blocked
     * for [WRITE_STALL_MS].
     *
     * The test is a *blocked write*, not a quiet socket. A quiet socket is the
     * normal state during prefill: llama-server sends no bytes, not even
     * response headers, until the first token exists, and on a phone that can
     * take many minutes. An idle-since-last-byte rule drops exactly those
     * requests (0.1.4 dropped every request whose prefill exceeded 120 s).
     */
    private fun armStallGuard(socket: Socket, guard: GuardedOutput): ScheduledFuture<*>? = try {
        stallWatchdog.scheduleWithFixedDelay(
            {
                val since = guard.blockedSinceMs
                if (since != 0L && System.currentTimeMillis() - since > WRITE_STALL_MS) {
                    Log.w(TAG, "dropping stalled client $socket")
                    try {
                        socket.close()
                    } catch (_: Throwable) {
                    }
                }
            },
            STALL_CHECK_MS,
            STALL_CHECK_MS,
            TimeUnit.MILLISECONDS,
        )
    } catch (_: Throwable) {
        null
    }

    /**
     * Records when the current write or flush started, so the stall watchdog
     * can tell a reader that stopped draining from a backend that has not
     * produced anything yet. Zero means no write is in progress.
     */
    private class GuardedOutput(private val out: OutputStream) : OutputStream() {
        @Volatile
        var blockedSinceMs = 0L
            private set

        private inline fun timed(block: () -> Unit) {
            blockedSinceMs = System.currentTimeMillis()
            try {
                block()
            } finally {
                blockedSinceMs = 0L
            }
        }

        override fun write(b: Int) = timed { out.write(b) }

        override fun write(b: ByteArray, off: Int, len: Int) = timed { out.write(b, off, len) }

        override fun flush() = timed { out.flush() }

        override fun close() = out.close()
    }

    private fun route(head: Head, input: BufferedInputStream, out: OutputStream, client: Socket) {
        // Per source address, shared by the control routes and /v1. Checked
        // before auth and before the body is read, so a flood can reach
        // neither the key comparison nor the body buffer; a configured
        // rate_limit_per_min of 0 disables it.
        if (head.path != "/health") {
            val decision = rateLimiter.check(head.remoteAddress)
            if (!decision.allowed) {
                val retry = decision.retryAfterSeconds
                respond(
                    out, 429, "application/json; charset=utf-8",
                    JSONObject().apply {
                        put("error", "rate limit exceeded")
                        put("retry_after_s", retry)
                    }.toString().toByteArray(),
                    mapOf("Retry-After" to retry.toString()),
                )
                return
            }
        }
        // /health stays unauthenticated so a liveness probe works without the
        // key. Everything else on the operator port requires the key when one
        // is configured. With no key and loopback binding this is unchanged.
        if (head.path != "/health" && !authorized(head.headers)) {
            respond(
                out, 401, "application/json; charset=utf-8",
                """{"error":"unauthorized"}""".toByteArray(),
                mapOf("WWW-Authenticate" to "Bearer"),
            )
            return
        }
        val tooLarge = {
            respond(
                out, 413, "application/json; charset=utf-8",
                ("""{"error":"request body too large","max_bytes":""" +
                    MAX_REQUEST_BODY + "}").toByteArray(),
            )
        }
        // Refuse a declared oversize body before inviting it.
        val declared = head.headers["content-length"]?.toLongOrNull()
        if (declared != null && declared > MAX_REQUEST_BODY) {
            tooLarge()
            return
        }
        // Only an authorized client is invited to send its body.
        if (head.headers["expect"]?.lowercase()?.contains("100-continue") == true) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }
        val body = try {
            readBody(input, head.headers)
        } catch (_: BodyTooLarge) {
            tooLarge()
            return
        }
        routeAuthorized(
            Request(head.method, head.path, head.query, head.headers, body, head.remoteAddress),
            out,
            client,
        )
    }

    private fun routeAuthorized(req: Request, out: OutputStream, client: Socket) {
        // A reload owns the listener for a moment while the backend is
        // replaced. Control requests must not race it: answer with a body and
        // a retry hint instead of disappearing with the old socket.
        if (isControlPath(req.path) && api.isRestarting()) {
            val retry = api.restartRetryAfterSeconds().coerceAtLeast(1)
            respond(
                out, 503, "application/json; charset=utf-8",
                JSONObject().apply {
                    put("error", "server restarting")
                    put("retry_after_s", retry)
                }.toString().toByteArray(),
                mapOf("Retry-After" to retry.toString()),
            )
            return
        }
        when {
            req.method == "GET" && req.path == "/health" -> {
                val body = api.healthJson()
                val status = if (api.isReady()) 200 else 503
                respond(out, status, "application/json; charset=utf-8", body.toByteArray())
            }

            req.method == "GET" && req.path == "/metrics" -> {
                respond(
                    out, 200, "text/plain; version=0.0.4; charset=utf-8",
                    api.metricsText().toByteArray(Charsets.UTF_8),
                )
            }

            req.method == "GET" && req.path == "/logs" -> {
                respond(out, 200, "text/plain; charset=utf-8", api.logs().toByteArray())
            }

            req.method == "GET" && req.path == "/model/download" -> {
                respond(out, 200, "application/json; charset=utf-8", api.downloadJson().toByteArray())
            }

            req.method == "POST" && req.path == "/model/download" -> {
                val text = req.body.toString(Charsets.UTF_8)
                val body = try {
                    if (text.isBlank()) JSONObject() else JSONObject(text)
                } catch (t: Throwable) {
                    respond(
                        out, 400, "application/json",
                        """{"error":"invalid JSON body"}""".toByteArray(),
                    )
                    return
                }
                val url = body.optString("url").ifBlank { null }
                val id = body.optString("id").ifBlank { null }
                // Explicit consent only: `?force=1` or {"force":true}. A caller
                // that ignores a memory warning must have meant to.
                val force = body.optBoolean("force", false) || queryFlag(req.query, "force")
                val result = if (id != null) {
                    api.startCatalogDownload(id, force)
                } else {
                    api.startDownload(url, force)
                }
                // A warning is neither accepted nor failed: 200 with the body so
                // a client can show it and re-POST with force.
                val status = when {
                    hasError(result) -> 409
                    hasWarning(result) -> 200
                    else -> 202
                }
                respond(out, status, "application/json; charset=utf-8", result.toByteArray())
            }

            req.method == "POST" && req.path == "/server/start" -> {
                val result = api.startServer()
                val status = if (hasError(result)) 409 else 202
                respond(out, status, "application/json; charset=utf-8", result.toByteArray())
            }

            req.method == "POST" && req.path == "/server/stop" -> {
                api.stopServer()
                respond(out, 202, "application/json", """{"accepted":true}""".toByteArray())
            }

            req.method == "GET" && req.path == "/settings" -> {
                respond(out, 200, "application/json; charset=utf-8", api.settingsJson().toByteArray())
            }

            req.method == "POST" && req.path == "/settings" -> {
                val result = api.updateSettings(req.body.toString(Charsets.UTF_8))
                val status = if (hasError(result)) 400 else 200
                respond(out, status, "application/json; charset=utf-8", result.toByteArray())
            }

            // Debug-only test instrument, not a feature. Asks the kernel to
            // drop the model file's clean page cache. Release builds fall
            // through to the 404 below because BuildConfig.DEBUG is false.
            req.method == "POST" && req.path == "/debug/evict" && BuildConfig.DEBUG -> {
                val (status, body) = evictModelCache()
                respond(out, status, "application/json; charset=utf-8", body.toByteArray())
            }

            // --- Ollama-compatible surface, for Home Assistant's built-in
            // `ollama` integration. The routes live in OllamaApi, which has no
            // Android dependency so the same code can be exercised off-device.
            req.path.startsWith("/api/") -> {
                val handleApi = {
                    val ollama = OllamaApi(
                        backendHost = settings.backendHost(),
                        backendPort = settings.backendPort,
                        servedModel = { api.servedModel() },
                        ready = { api.isReady() },
                        onRequestStarted = { api.requestStarted(it) },
                        onRequestFinished = { api.requestFinished(it) },
                    )
                    if (!ollama.handle(req.method, req.path, req.body, out)) {
                        respond(
                            out, 404, "application/json; charset=utf-8",
                            OllamaCompat.errorJson("not found: ${req.path}").toByteArray(),
                        )
                    }
                }
                if (req.method == "POST" && req.path == "/api/chat" && api.isReady()) {
                    runWithCompletionSlot(out) { handleApi() }
                } else {
                    handleApi()
                }
            }

            req.path == "/v1" || req.path.startsWith("/v1/") -> {
                if (!api.isReady()) {
                    val body = JSONObject().apply {
                        put("error", "llama-server not ready")
                        put("state", JSONObject(api.healthJson()).optString("state"))
                    }.toString()
                    respond(out, 503, "application/json; charset=utf-8", body.toByteArray())
                } else {
                    val deliver = {
                        // Captured inside the slot block, so streaming TTFT starts
                        // at admission rather than including queue wait, matching
                        // llama-server's admission-relative timings.prompt_ms.
                        val startedAtMs = nowMs()
                        api.requestStarted(req.path)
                        try {
                            proxy(req, out, client, startedAtMs)
                        } finally {
                            api.requestFinished(req.path)
                        }
                    }
                    if (isCompletionPath(req.path)) {
                        runWithCompletionSlot(out) { deliver() }
                    } else {
                        deliver()
                    }
                }
            }

            else -> respond(
                out, 404, "application/json; charset=utf-8",
                """{"error":"not found"}""".toByteArray(),
            )
        }
    }

    /**
     * One completion slot with a bounded single-request queue. A request past
     * the queue gets 429 + Retry-After (the gate's estimate) instead of waiting
     * indefinitely; queued requests are admitted as soon as the slot frees.
     */
    private fun runWithCompletionSlot(out: OutputStream, block: () -> Unit) {
        when (val admission = queueGate.acquire()) {
            is QueueGate.Admission.Rejected -> {
                val retry = admission.retryAfterSeconds
                respond(
                    out, 429, "application/json; charset=utf-8",
                    JSONObject().apply {
                        put("error", "server busy")
                        put("retry_after_s", retry)
                        put("estimated_wait_s", admission.estimatedWaitSeconds)
                    }.toString().toByteArray(),
                    mapOf("Retry-After" to retry.toString()),
                )
            }
            is QueueGate.Admission.Admitted -> {
                try {
                    block()
                } finally {
                    admission.lease.release()
                }
            }
        }
    }

    private fun isCompletionPath(path: String): Boolean =
        path.endsWith("/completions") || path.endsWith("/embeddings")

    /** Routes that change or report operator state; they answer 503 mid-reload. */
    private fun isControlPath(path: String): Boolean =
        path == "/settings" || path == "/logs" ||
            path.startsWith("/model/") || path.startsWith("/server/") ||
            path.startsWith("/debug/")

    private fun authorized(headers: Map<String, String>): Boolean {
        val key = settings.apiKey
        if (key.isBlank()) return true
        val header = headers["authorization"] ?: return false
        if (!header.startsWith("Bearer ", ignoreCase = true)) return false
        val presented = header.substring(7).trim()
        if (presented.isEmpty()) return false
        return MessageDigest.isEqual(
            presented.toByteArray(Charsets.UTF_8),
            key.toByteArray(Charsets.UTF_8),
        )
    }

    /**
     * Test instrument for the keep-warm experiment: ask the kernel to drop the
     * clean, file-backed pages of the model the server is using.
     *
     * The call is deliberately fadvise(DONTNEED) and not munmap: it must not
     * disturb the server. Note that Linux skips pages another process has
     * mapped, so against a live mmap this is a no-op for the weights (measured;
     * see docs/app.md). It does drop the unmapped part of the file.
     */
    private fun evictModelCache(): Pair<Int, String> {
        val path = settings.modelPath
        return try {
            val errno = DebugEvict.nativeFadviseDontNeed(path)
            if (errno != 0) throw IOException("posix_fadvise failed: errno $errno")
            Log.i(TAG, "debug evict: posix_fadvise(DONTNEED) accepted for $path")
            200 to JSONObject().apply {
                put("evicted", true)
                put("path", path)
                put("bytes", File(path).length())
            }.toString()
        } catch (t: Throwable) {
            Log.w(TAG, "debug evict failed: ${t.javaClass.simpleName}: ${t.message}")
            500 to JSONObject().apply {
                put("evicted", false)
                put("path", path)
                put("error", "${t.javaClass.simpleName}: ${t.message}")
            }.toString()
        }
    }

    /** The JSON always carries an `error` key; only a non-null value is a failure. */
    private fun hasError(json: String): Boolean = try {
        val obj = JSONObject(json)
        obj.has("error") && !obj.isNull("error")
    } catch (t: Throwable) {
        true
    }

    /** A memory warning: nothing was refused and nothing started. */
    private fun hasWarning(json: String): Boolean = try {
        val obj = JSONObject(json)
        obj.has("warning") && !obj.isNull("warning")
    } catch (t: Throwable) {
        false
    }

    /** `?force`, `?force=1` and `?force=true` all mean yes; anything else no. */
    private fun queryFlag(query: String, key: String): Boolean =
        query.split('&').any { part ->
            val kv = part.split('=', limit = 2)
            kv[0] == key && (kv.size == 1 || kv[1] == "1" || kv[1] == "true")
        }

    private fun proxy(req: Request, out: OutputStream, client: Socket, startedAtMs: Long) {
        val socket = Socket()
        var wroteHeaders = false
        val backendHost = settings.backendHost()
        try {
            try {
                socket.connect(InetSocketAddress(InetAddress.getByName(backendHost), settings.backendPort), 3_000)
            } catch (t: Throwable) {
                respond(
                    out, 502, "application/json; charset=utf-8",
                    ("""{"error":"cannot reach llama-server on """ +
                        backendHost + ":" + settings.backendPort + """"}""").toByteArray(),
                )
                return
            }
            socket.tcpNoDelay = true
            // Prefill sends nothing until the first token: at ~11.6 tok/s a
            // 7K-token prompt is already ten minutes of silence. Match the
            // gateway's request timeout (gateway/litellm.yaml) so the proxy is
            // never the component that gives up first.
            socket.soTimeout = BACKEND_READ_TIMEOUT_MS
            val bin = BufferedInputStream(socket.getInputStream())
            val bout = BufferedOutputStream(socket.getOutputStream())

            val target = if (req.query.isBlank()) req.path else "${req.path}?${req.query}"
            val headers = LinkedHashMap<String, String>()
            for ((k, v) in req.headers) {
                if (k in HOP_BY_HOP) continue
                headers[k] = v
            }
            headers["host"] = "$backendHost:${settings.backendPort}"
            headers["connection"] = "close"
            headers["content-length"] = req.body.size.toString()
            if (settings.apiKey.isNotBlank() && !req.headers.containsKey("authorization")) {
                headers["authorization"] = "Bearer ${settings.apiKey}"
            }

            val head = StringBuilder()
            head.append(req.method).append(' ').append(target).append(" HTTP/1.1\r\n")
            for ((k, v) in headers) head.append(k).append(": ").append(v).append("\r\n")
            head.append("\r\n")
            bout.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            if (req.body.isNotEmpty()) bout.write(req.body)
            bout.flush()

            // If the caller gives up while the phone is still prefilling, the
            // backend keeps working on a request nobody is waiting for and holds
            // the only slot. Watch the client for EOF and close the backend when
            // it goes away; llama-server then abandons the generation.
            val watcher = thread(name = "phonon-client-watch", isDaemon = true) {
                try {
                    client.soTimeout = CLIENT_WATCH_POLL_MS
                    val cin = client.getInputStream()
                    while (!Thread.currentThread().isInterrupted) {
                        val b = try {
                            cin.read()
                        } catch (_: java.net.SocketTimeoutException) {
                            continue
                        }
                        if (b < 0) {
                            Log.i(TAG, "client went away mid-prefill; closing the backend")
                            try {
                                socket.close()
                            } catch (_: Throwable) {
                            }
                            return@thread
                        }
                    }
                } catch (_: Throwable) {
                }
            }

            val statusLine = try {
                readLine(bin)
            } finally {
                // The backend has answered (or the socket is gone); the client
                // is either reading the response or already known to be absent.
                watcher.interrupt()
            }
            if (statusLine == null) {
                respond(out, 502, "application/json", """{"error":"empty response"}""".toByteArray())
                return
            }
            val respHeaders = LinkedHashMap<String, String>()
            while (true) {
                val line = readLine(bin) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                respHeaders[line.substring(0, idx).trim().lowercase()] =
                    line.substring(idx + 1).trim()
            }

            val responseHead = StringBuilder()
            responseHead.append(statusLine).append("\r\n")
            for ((k, v) in respHeaders) {
                if (k == "connection" || k == "keep-alive") continue
                responseHead.append(k).append(": ").append(v).append("\r\n")
            }
            responseHead.append("connection: close\r\n\r\n")
            out.write(responseHead.toString().toByteArray(Charsets.ISO_8859_1))
            out.flush()
            wroteHeaders = true

            val contentType = respHeaders["content-type"] ?: ""
            val capture = if (contentType.startsWith("application/json") ||
                contentType.startsWith("text/event-stream")
            ) {
                ByteArrayOutputStream()
            } else {
                null
            }
            val firstTokenScanner = if (contentType.startsWith("text/event-stream")) {
                SseFirstTokenScanner {
                    val elapsedMs = (nowMs() - startedAtMs).coerceAtLeast(0L)
                    api.recordFirstToken(elapsedMs / 1000.0)
                }
            } else {
                null
            }
            val transferEncoding = respHeaders["transfer-encoding"]?.lowercase() ?: ""
            val contentLength = respHeaders["content-length"]?.toLongOrNull()
            when {
                transferEncoding.contains("chunked") -> relayChunked(bin, out, capture, firstTokenScanner)
                contentLength != null -> copyExact(bin, out, contentLength, capture, firstTokenScanner)
                else -> copyUntilEof(bin, out, capture, firstTokenScanner)
            }
            if (capture != null && capture.size() > 0) {
                api.recordResponseBody(capture.toString(Charsets.UTF_8.name()))
            }
        } catch (t: Throwable) {
            Log.w(TAG, "proxy failed: ${t.javaClass.simpleName}: ${t.message}")
            if (!wroteHeaders) {
                try {
                    respond(
                        out, 502, "application/json; charset=utf-8",
                        """{"error":"proxy failed before response headers"}""".toByteArray(),
                    )
                } catch (_: Throwable) {
                }
            }
        } finally {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun relayChunked(
        input: BufferedInputStream,
        out: OutputStream,
        capture: ByteArrayOutputStream?,
        firstTokenScanner: SseFirstTokenScanner? = null,
    ) {
        val crlf = "\r\n".toByteArray(Charsets.ISO_8859_1)
        while (true) {
            val line = readLine(input) ?: throw EOFException("truncated chunked response")
            out.write(line.toByteArray(Charsets.ISO_8859_1))
            out.write(crlf)
            out.flush()
            val size = line.substringBefore(';').trim().toIntOrNull(16)
                ?: throw IOException("bad chunk size: $line")
            if (size == 0) {
                while (true) {
                    val trailer = readLine(input) ?: break
                    out.write(trailer.toByteArray(Charsets.ISO_8859_1))
                    out.write(crlf)
                    if (trailer.isEmpty()) break
                }
                out.flush()
                return
            }
            copyExact(input, out, size.toLong(), capture, firstTokenScanner)
            val end = ByteArray(2)
            readFully(input, end)
            out.write(end)
            out.flush()
        }
    }

    private fun copyExact(
        input: InputStream,
        out: OutputStream,
        count: Long,
        capture: ByteArrayOutputStream?,
        firstTokenScanner: SseFirstTokenScanner? = null,
    ) {
        val buffer = ByteArray(16 * 1024)
        var remaining = count
        while (remaining > 0) {
            val want = minOf(buffer.size.toLong(), remaining).toInt()
            val n = input.read(buffer, 0, want)
            if (n < 0) throw EOFException("truncated body: $remaining bytes missing")
            out.write(buffer, 0, n)
            out.flush()
            firstTokenScanner?.feed(buffer, 0, n)
            capture?.let { if (it.size() + n <= MAX_CAPTURE) it.write(buffer, 0, n) }
            remaining -= n
        }
    }

    private fun copyUntilEof(
        input: InputStream,
        out: OutputStream,
        capture: ByteArrayOutputStream?,
        firstTokenScanner: SseFirstTokenScanner? = null,
    ) {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return
            out.write(buffer, 0, n)
            out.flush()
            firstTokenScanner?.feed(buffer, 0, n)
            capture?.let { if (it.size() + n <= MAX_CAPTURE) it.write(buffer, 0, n) }
        }
    }

    /**
     * Read the request line and headers only. Everything here happens before
     * the client has proved anything, so it is bounded three ways: total head
     * bytes ([MAX_HEAD_BYTES]), header line count ([MAX_HEADER_LINES]) and
     * wall time ([HEAD_DEADLINE_MS]), the last so a client dripping one byte
     * per read timeout cannot hold a worker indefinitely.
     */
    private fun readHead(
        input: BufferedInputStream,
        socket: Socket,
        remoteAddress: String,
    ): Head? {
        val deadline = System.currentTimeMillis() + HEAD_DEADLINE_MS
        var budget = MAX_HEAD_BYTES
        fun nextLine(): String? {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) throw IOException("request head deadline exceeded")
            socket.soTimeout = remaining.toInt().coerceAtLeast(1)
            val line = readLine(input, budget, deadline) ?: return null
            budget -= line.length + 2
            return line
        }
        val requestLine = nextLine() ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) throw IOException("bad request line")
        val method = parts[0]
        val rawTarget = parts[1]
        val headers = LinkedHashMap<String, String>()
        var headerLines = 0
        while (true) {
            val line = nextLine() ?: break
            if (line.isEmpty()) break
            // A per-line length cap alone still allows an unbounded number of
            // lines; bound the count too and close the connection beyond it.
            if (++headerLines > MAX_HEADER_LINES) throw IOException("too many header lines")
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            headers[line.substring(0, idx).trim().lowercase()] =
                line.substring(idx + 1).trim()
        }
        val q = rawTarget.indexOf('?')
        val path = if (q < 0) rawTarget else rawTarget.substring(0, q)
        val query = if (q < 0) "" else rawTarget.substring(q + 1)
        return Head(method, path, query, headers, remoteAddress)
    }

    private class BodyTooLarge : IOException("request body too large")

    /** Read the body; called only after the rate limit and the key check pass. */
    private fun readBody(input: BufferedInputStream, headers: Map<String, String>): ByteArray =
        when {
            headers["transfer-encoding"]?.lowercase()?.contains("chunked") == true ->
                readChunkedBody(input)
            else -> {
                val len = headers["content-length"]?.toLongOrNull() ?: 0L
                if (len > MAX_REQUEST_BODY) throw BodyTooLarge()
                readBytes(input, len)
            }
        }

    private fun readChunkedBody(input: BufferedInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val line = readLine(input) ?: throw IOException("truncated chunked request")
            val size = line.substringBefore(';').trim().toIntOrNull(16)
                ?: throw IOException("bad chunk size: $line")
            if (size == 0) {
                while (true) {
                    val trailer = readLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                return out.toByteArray()
            }
            if (size < 0 || out.size().toLong() + size > MAX_REQUEST_BODY) throw BodyTooLarge()
            out.write(readBytes(input, size.toLong()))
            readLine(input)
        }
    }

    private fun readBytes(input: InputStream, count: Long): ByteArray {
        if (count <= 0) return ByteArray(0)
        val out = ByteArrayOutputStream(count.toInt().coerceAtMost(1 shl 20))
        val buffer = ByteArray(16 * 1024)
        var remaining = count
        while (remaining > 0) {
            val want = minOf(buffer.size.toLong(), remaining).toInt()
            val n = input.read(buffer, 0, want)
            if (n < 0) throw EOFException("truncated request body")
            out.write(buffer, 0, n)
            remaining -= n
        }
        return out.toByteArray()
    }

    private fun readLine(
        input: InputStream,
        maxBytes: Int = MAX_LINE_BYTES,
        deadlineMs: Long = 0L,
    ): String? {
        val out = ByteArrayOutputStream()
        val cap = minOf(maxBytes, MAX_LINE_BYTES)
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString(Charsets.ISO_8859_1.name())
            if (b == '\n'.code) {
                val s = out.toString(Charsets.ISO_8859_1.name())
                return s.removeSuffix("\r")
            }
            out.write(b)
            if (out.size() > cap) throw IOException("header line too long")
            if (deadlineMs != 0L && System.currentTimeMillis() > deadlineMs) {
                throw IOException("request head deadline exceeded")
            }
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray) {
        var off = 0
        while (off < buffer.size) {
            val n = input.read(buffer, off, buffer.size - off)
            if (n < 0) throw EOFException("unexpected end of stream")
            off += n
        }
    }

    private fun respond(
        out: OutputStream,
        status: Int,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val head = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            for ((k, v) in extraHeaders) append(k).append(": ").append(v).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        202 -> "Accepted"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        409 -> "Conflict"
        413 -> "Payload Too Large"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        else -> "Status"
    }

    private data class Head(
        val method: String,
        val path: String,
        val query: String,
        val headers: Map<String, String>,
        val remoteAddress: String,
    )

    private data class Request(
        val method: String,
        val path: String,
        val query: String,
        val headers: Map<String, String>,
        val body: ByteArray,
        val remoteAddress: String,
    )

    private companion object {
        const val TAG = "Phonon"
        /**
         * 8 MB: a 64K-token prompt is well under 1 MB of JSON, and this leaves
         * room for a few base64 images. It is only reachable after auth.
         */
        const val MAX_REQUEST_BODY = 8L * 1024 * 1024

        /** Whole request line plus headers, read before auth. */
        const val MAX_HEAD_BYTES = 64 * 1024
        const val MAX_LINE_BYTES = 64 * 1024

        /** Wall-clock budget for the request head, read before auth. */
        const val HEAD_DEADLINE_MS = 10_000L
        const val CLIENT_READ_TIMEOUT_MS = 30_000

        /**
         * Read timeout on the llama-server socket. Matches the gateway's
         * 1800 s request timeout so the proxy never gives up first.
         */
        const val BACKEND_READ_TIMEOUT_MS = 1_800_000

        /** How often the proxy checks whether the client is still there. */
        const val CLIENT_WATCH_POLL_MS = 500
        const val MAX_CAPTURE = 4 * 1024 * 1024
        const val BIND_ATTEMPTS = 20
        const val MAX_HEADER_LINES = 100
        const val MAX_WORKERS = 32
        const val MAX_QUEUED = 32

        /** A single write blocked this long means the reader has stopped reading. */
        const val WRITE_STALL_MS = 120_000L
        const val STALL_CHECK_MS = 10_000L

        /** Upper bound on clients the rate limiter remembers at once. */
        const val MAX_TRACKED = 1024
        const val BIND_RETRY_MS = 25L
        /**
         * Token bucket per source address. Control routes and /v1 share one
         * budget so a misbehaving client cannot flood either, and the budget
         * follows the live `rate_limit_per_min` setting. 0 disables the
         * limiter.
         */
        class RateLimiter(
            private val perMinute: () -> Int,
            private val burst: Int,
        ) {
            data class Decision(val allowed: Boolean, val retryAfterSeconds: Int)

            private class Bucket(var tokens: Double, var lastMs: Long)

            private val lock = Any()

            // Insertion-ordered and size-capped: a bound on how many clients
            // the limiter itself can remember. Eviction is oldest-first, not
            // true LRU, which is enough to stop the table growing without
            // limit under spoofed addresses.
            private val buckets = LinkedHashMap<String, Bucket>()

            fun check(client: String): Decision {
                val rate = perMinute()
                if (rate <= 0) return Decision(true, 1)
                val now = System.currentTimeMillis()
                synchronized(lock) {
                    val bucket = buckets[client] ?: Bucket(burst.toDouble(), now).also {
                        if (buckets.size >= MAX_TRACKED) {
                            val oldest = buckets.entries.iterator()
                            if (oldest.hasNext()) {
                                oldest.next()
                                oldest.remove()
                            }
                        }
                        buckets[client] = it
                    }
                    val elapsed = (now - bucket.lastMs).coerceAtLeast(0L)
                    bucket.tokens = (bucket.tokens + elapsed * (rate / 60_000.0))
                        .coerceAtMost(burst.toDouble())
                    bucket.lastMs = now
                    if (bucket.tokens >= 1.0) {
                        bucket.tokens -= 1.0
                        return Decision(true, 1)
                    }
                    val refillPerMs = rate / 60_000.0
                    val waitMs = ((1.0 - bucket.tokens) / refillPerMs).coerceAtLeast(1.0)
                    val retry = kotlin.math.ceil(waitMs / 1000.0).toInt().coerceAtLeast(1)
                    return Decision(false, retry)
                }
            }

            fun allow(client: String): Boolean = check(client).allowed
        }

        val HOP_BY_HOP = setOf(
            "host", "connection", "keep-alive", "proxy-connection", "te", "trailer",
            "transfer-encoding", "upgrade", "expect", "content-length",
        )
    }
}
