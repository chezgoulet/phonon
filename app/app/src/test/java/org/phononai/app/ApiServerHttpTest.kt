package org.phononai.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Drives the real ApiServer over loopback sockets. Component tests covered the
 * gate and Prometheus renderer, but not the HTTP auth/content-type wiring or
 * the 429 header/body contract — which is where a harness break could hide.
 */
class ApiServerHttpTest {

    private data class Reply(val status: Int, val headers: Map<String, String>, val body: String)

    private class FakeConfig(
        override val apiKey: String = "",
        override val backendPort: Int = 0,
        override val rateLimitPerMin: Int = 0,
        override val modelPath: String = "/nonexistent/model.gguf",
    ) : ApiServerSettings {
        override val configLock = Any()
        override fun backendHost(): String = "127.0.0.1"
    }

    private class FakeHandler : ApiHandler {
        @Volatile var ready = true
        @Volatile var restarting = false
        @Volatile var metrics = ""
        @Volatile var restartRetry = 1
        @Volatile var health: () -> String = { """{"state":"ready"}""" }
        val firstTokens = CopyOnWriteArrayList<Double>()
        val responseBodies = CopyOnWriteArrayList<String>()
        val started = AtomicLong()
        val finished = AtomicLong()

        override fun healthJson(): String = health()
        override fun isReady(): Boolean = ready
        override fun logs(): String = ""
        override fun downloadJson(): String = "{}"
        override fun startDownload(url: String?, force: Boolean): String = "{}"
        override fun startCatalogDownload(id: String, force: Boolean): String = "{}"
        override fun startServer(): String = "{}"
        override fun stopServer() {}
        override fun settingsJson(): String = "{}"
        override fun updateSettings(body: String): String = "{}"
        override fun recordResponseBody(body: String) { responseBodies += body }
        override fun requestStarted(path: String) { started.incrementAndGet() }
        override fun requestFinished(path: String) { finished.incrementAndGet() }
        override fun recordFirstToken(seconds: Double) { firstTokens += seconds }
        override fun metricsText(): String = metrics
        override fun restartRetryAfterSeconds(): Int = restartRetry
        override fun servedModel() = OllamaCompat.ServedModel(
            name = "stub-model",
            digest = "sha256:" + "0".repeat(64),
            sizeBytes = 1L,
            family = "stub",
            parameterSize = "0B",
            quantization = "Q0",
            contextLength = 1024,
            modifiedAt = "2026-01-01T00:00:00Z",
            displayName = "Stub",
        )
        override fun isRestarting(): Boolean = restarting
        override fun refuseUnsafeExposure(message: String) {}
    }

    private inner class FakeBackend(private val handler: (Int, Socket) -> Unit) : Closeable {
        private val server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("127.0.0.1", 0), 16)
        }
        private val connections = AtomicLong()
        @Volatile private var running = true

        val port: Int get() = server.localPort

        init {
            thread(isDaemon = true, name = "fake-backend") {
                while (running) {
                    val socket = try {
                        server.accept()
                    } catch (_: Throwable) {
                        return@thread
                    }
                    val index = connections.incrementAndGet().toInt()
                    thread(isDaemon = true, name = "fake-backend-$index") {
                        try {
                            socket.use { s ->
                                val input = BufferedInputStream(s.getInputStream())
                                val line = readLine(input) ?: return@use
                                var contentLength = 0
                                while (true) {
                                    val header = readLine(input) ?: break
                                    if (header.isEmpty()) break
                                    if (header.lowercase().startsWith("content-length:")) {
                                        contentLength = header.substringAfter(':').trim().toIntOrNull() ?: 0
                                    }
                                }
                                if (contentLength > 0) readBytes(input, contentLength)
                                handler(index, s)
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }

        override fun close() {
            running = false
            try {
                server.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun start(
        handler: FakeHandler,
        config: FakeConfig,
        gate: QueueGate = QueueGate(),
        nowMs: () -> Long = { System.currentTimeMillis() },
    ): Pair<ApiServer, Int> {
        val port = freePort()
        val server = ApiServer(
            config,
            handler,
            "127.0.0.1",
            port,
            queueGate = gate,
            nowMs = nowMs,
        )
        check(server.bind()) { "could not bind test server" }
        server.startAccepting()
        return server to port
    }

    private fun request(
        port: Int,
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: String = "",
        timeoutMs: Int = 10_000,
    ): Reply {
        Socket().use { socket ->
            socket.soTimeout = timeoutMs
            socket.connect(InetSocketAddress("127.0.0.1", port), 3_000)
            val payload = body.toByteArray(Charsets.UTF_8)
            val out = socket.getOutputStream()
            val head = buildString {
                append("$method $path HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$port\r\n")
                append("Connection: close\r\n")
                if (payload.isNotEmpty() || method == "POST") {
                    append("Content-Length: ${payload.size}\r\n")
                }
                for ((k, v) in headers) append("$k: $v\r\n")
                append("\r\n")
            }
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            if (payload.isNotEmpty()) out.write(payload)
            out.flush()
            val raw = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            val split = raw.indexOf("\r\n\r\n")
            val headText = if (split >= 0) raw.substring(0, split) else raw
            val bodyText = if (split >= 0) raw.substring(split + 4) else ""
            val lines = headText.split("\r\n")
            val status = lines.firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: 0
            val replyHeaders = LinkedHashMap<String, String>()
            for (line in lines.drop(1)) {
                val colon = line.indexOf(':')
                if (colon > 0) {
                    replyHeaders[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }
            return Reply(status, replyHeaders, bodyText)
        }
    }

    private fun respondJson(socket: Socket, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().let {
            it.write(head.toByteArray(Charsets.ISO_8859_1))
            it.write(bytes)
            it.flush()
        }
    }

    private fun respondSse(socket: Socket, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().let {
            it.write(head.toByteArray(Charsets.ISO_8859_1))
            it.write(bytes)
            it.flush()
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString("ISO-8859-1")
            if (b == '\n'.code) return out.toString("ISO-8859-1").removeSuffix("\r")
            out.write(b)
        }
    }

    private fun readBytes(input: BufferedInputStream, count: Int) {
        val buffer = ByteArray(4096)
        var remaining = count
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (n < 0) break
            remaining -= n
        }
    }

    private fun awaitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(5)
        }
        return condition()
    }

    @Test
    fun `metrics requires the key and answers prometheus text with the key`() {
        val handler = FakeHandler()
        handler.metrics = "# HELP phonon_requests_total test\n# TYPE phonon_requests_total counter\nphonon_requests_total 3\n"
        val (server, port) = start(handler, FakeConfig(apiKey = "secret-key"))
        try {
            val unauthenticated = request(port, "GET", "/metrics")
            assertEquals(401, unauthenticated.status)
            assertTrue(unauthenticated.body.contains("unauthorized"))

            val authenticated = request(
                port, "GET", "/metrics",
                headers = mapOf("Authorization" to "Bearer secret-key"),
            )
            assertEquals(200, authenticated.status)
            assertEquals(
                "text/plain; version=0.0.4; charset=utf-8",
                authenticated.headers["content-type"],
            )
            assertEquals(handler.metrics, authenticated.body)

            // /health stays open without the key while /metrics does not.
            val health = request(port, "GET", "/health")
            assertEquals(200, health.status)
            assertFalse(health.body.contains("unauthorized"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `health reports queue fields under concurrency and the third request gets 429 matching Retry-After`() {
        val clock = AtomicLong(1_000L)
        val gate = QueueGate(
            defaultEstimateMs = 30_000L,
            maxQueueWaitMs = 120_000L,
            clockMs = { clock.get() },
        )
        val handler = FakeHandler()
        handler.health = {
            val state = gate.state()
            JSONObject().apply {
                put("state", "ready")
                put("requests_in_flight", handler.started.get() - handler.finished.get())
                put("queue_depth", state.queueDepth)
                put("queue_wait_estimate_s", state.estimatedWaitSeconds)
            }.toString()
        }
        val firstArrived = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val backend = FakeBackend { index, socket ->
            if (index == 1) {
                firstArrived.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
                respondJson(socket, """{"usage":{"prompt_tokens":1,"completion_tokens":0}}""")
            } else {
                respondJson(socket, """{"usage":{"prompt_tokens":1,"completion_tokens":0}}""")
            }
        }
        val (server, port) = start(
            handler,
            FakeConfig(apiKey = "secret-key", backendPort = backend.port),
            gate,
            nowMs = { clock.get() },
        )
        try {
            val auth = mapOf("Authorization" to "Bearer secret-key")
            val firstResult = AtomicReference<Reply?>()
            val first = thread(isDaemon = true) {
                firstResult.set(
                    request(port, "POST", "/v1/chat/completions", auth, """{"stream":false}"""),
                )
            }
            assertTrue("first request did not reach backend", firstArrived.await(3, TimeUnit.SECONDS))

            val secondResult = AtomicReference<Reply?>()
            val second = thread(isDaemon = true) {
                secondResult.set(
                    request(port, "POST", "/v1/chat/completions", auth, """{"stream":false}"""),
                )
            }
            assertTrue("second request did not queue", awaitUntil(3_000) { gate.state().queueDepth == 1 })

            // 5 s of the active request elapsed, 25 s remain, plus 30 s for the
            // queued request ahead of any new arrival -> 55 s estimate.
            clock.set(6_000L)
            val health = request(port, "GET", "/health")
            assertEquals(200, health.status)
            val healthJson = JSONObject(health.body)
            assertEquals("ready", healthJson.getString("state"))
            assertEquals(1, healthJson.getInt("queue_depth"))
            assertEquals(1, healthJson.getInt("requests_in_flight"))
            assertEquals(55.0, healthJson.getDouble("queue_wait_estimate_s"), 0.001)

            val rejected = request(
                port, "POST", "/v1/chat/completions", auth, """{"stream":false}""",
            )
            assertEquals(429, rejected.status)
            val rejectedJson = JSONObject(rejected.body)
            val bodyRetry = rejectedJson.getInt("retry_after_s")
            assertEquals("server busy", rejectedJson.getString("error"))
            assertEquals(55.0, rejectedJson.getDouble("estimated_wait_s"), 0.001)
            assertEquals(bodyRetry.toString(), rejected.headers["retry-after"])
            assertEquals(55, bodyRetry)

            releaseFirst.countDown()
            first.join(5_000)
            second.join(5_000)
            assertFalse("first request hung", first.isAlive)
            assertFalse("second request hung", second.isAlive)
            assertEquals(200, firstResult.get()?.status)
            assertEquals(200, secondResult.get()?.status)

            assertTrue("queue did not drain", awaitUntil(2_000) { gate.state().queueDepth == 0 })
            val settled = request(port, "GET", "/health")
            val settledJson = JSONObject(settled.body)
            assertEquals(0, settledJson.getInt("queue_depth"))
            assertEquals(0.0, settledJson.getDouble("queue_wait_estimate_s"), 0.001)
        } finally {
            releaseFirst.countDown()
            server.stop()
            backend.close()
        }
    }

    @Test
    fun `queued streaming request measures TTFT from slot admission, not queue wait`() {
        val clock = AtomicLong(0L)
        val gate = QueueGate(
            defaultEstimateMs = 30_000L,
            maxQueueWaitMs = 120_000L,
            clockMs = { clock.get() },
        )
        val handler = FakeHandler()
        val firstArrived = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondArrived = CountDownLatch(1)
        val releaseSecondToken = CountDownLatch(1)
        val backend = FakeBackend { index, socket ->
            if (index == 1) {
                firstArrived.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
                respondJson(socket, """{"usage":{"prompt_tokens":1,"completion_tokens":0}}""")
            } else {
                secondArrived.countDown()
                releaseSecondToken.await(5, TimeUnit.SECONDS)
                val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\ndata: [DONE]\n\n"
                respondSse(socket, sse)
            }
        }
        val (server, port) = start(
            handler,
            FakeConfig(backendPort = backend.port),
            gate,
            nowMs = { clock.get() },
        )
        try {
            val firstResult = AtomicReference<Reply?>()
            val first = thread(isDaemon = true) {
                firstResult.set(
                    request(port, "POST", "/v1/chat/completions", body = """{"stream":false}"""),
                )
            }
            assertTrue("first request did not reach backend", firstArrived.await(3, TimeUnit.SECONDS))

            val secondResult = AtomicReference<Reply?>()
            val second = thread(isDaemon = true) {
                secondResult.set(
                    request(port, "POST", "/v1/chat/completions", body = """{"stream":true}"""),
                )
            }
            assertTrue("second request did not queue", awaitUntil(3_000) { gate.state().queueDepth == 1 })

            // The second request waits 10 s in the slot queue before admission.
            clock.set(10_000L)
            releaseFirst.countDown()
            assertTrue("second request was not admitted", secondArrived.await(3, TimeUnit.SECONDS))
            // 250 ms after admission, not 10.25 s after it arrived, the first token flows.
            clock.set(10_250L)
            releaseSecondToken.countDown()

            first.join(5_000)
            second.join(5_000)
            assertFalse("first request hung", first.isAlive)
            assertFalse("second request hung", second.isAlive)
            assertEquals(200, firstResult.get()?.status)
            assertEquals(200, secondResult.get()?.status)

            assertEquals(1, handler.firstTokens.size)
            assertEquals(0.25, handler.firstTokens[0], 0.0001)
        } finally {
            releaseFirst.countDown()
            releaseSecondToken.countDown()
            server.stop()
            backend.close()
        }
    }

    @Test
    fun `restarting control route returns matching computed Retry-After`() {
        val handler = FakeHandler()
        handler.restarting = true
        handler.restartRetry = 7
        val (server, port) = start(handler, FakeConfig())
        try {
            val reply = request(port, "GET", "/settings")
            assertEquals(503, reply.status)
            val json = JSONObject(reply.body)
            assertEquals("server restarting", json.getString("error"))
            assertEquals(7, json.getInt("retry_after_s"))
            assertEquals("7", reply.headers["retry-after"])
        } finally {
            server.stop()
        }
    }
}
