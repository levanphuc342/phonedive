package app.phonedive

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class CustomProviderTest {
    private val key = "unit-test-dummy-key-DO-NOT-USE"
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()

    private fun config(
        base: String = "https://station.example/api/v1/",
        protocol: CustomProtocol = CustomProtocol.CHAT_COMPLETIONS,
        reasoningEffort: CustomReasoningEffort = CustomReasoningEffort.DEFAULT,
    ) = CustomProviderConfig(base, key, "vendor/model-name", protocol, reasoningEffort)

    private fun turn(image: String? = null) = Turn("test-task", "PhoneDive command system prompt", "Current screen and request", image)

    @Test fun validatesConfigAndPreservesApiBasePath() {
        assertEquals("https://station.example/api/v1/chat/completions", config().endpoint().toString())
        assertEquals("https://station.example/api/v1/responses", config(protocol = CustomProtocol.RESPONSES).endpoint().toString())
        assertEquals("https://station.example/chat/completions", config("https://station.example").endpoint().toString())
        assertEquals("https://station.example/api/v1", config().validated().baseUrl)
        assertEquals("trimmed", config().copy(apiKey = " trimmed ").validated().apiKey)
        assertEquals(CustomProtocol.CHAT_COMPLETIONS, CustomProtocol.fromId("unknown"))
        assertEquals(CustomProtocol.RESPONSES, CustomProtocol.fromId("responses"))
        assertEquals(CustomReasoningEffort.DEFAULT, config().validated().reasoningEffort)
        assertEquals(CustomReasoningEffort.DEFAULT, CustomReasoningEffort.fromId(""))
        assertEquals(CustomReasoningEffort.DEFAULT, CustomReasoningEffort.fromId("unknown"))
        for (effort in CustomReasoningEffort.entries) {
            assertEquals(effort, CustomReasoningEffort.fromId(effort.id))
            assertEquals(effort, config(reasoningEffort = effort).validated().reasoningEffort)
        }
        assertFalse(config().toString().contains(key))
    }

    @Test fun rejectsUnsafeOrIncompleteConfigWithoutEchoingValues() {
        val invalid = listOf(
            config("not-a-url-$key"),
            config("http://station.example/v1"),
            config("http://192.168.1.9/v1"),
            config("https://$key@station.example/v1"),
            config("https://station.example/v1?key=$key"),
            config("https://station.example/v1#$key"),
            config("https://station.example/v1/chat/completions"),
            config("https://station.example/v1/responses/"),
            config().copy(apiKey = ""),
            config().copy(apiKey = "key with space"),
            config().copy(apiKey = "bad\r\nInjected: true"),
            config().copy(model = ""),
            config().copy(model = "bad\nmodel"),
            config().copy(model = "x".repeat(257)),
        )
        invalid.forEach { value ->
            val error = error { value.validated() }
            assertFalse(error.message.orEmpty().contains(key))
            assertTrue(error.message.orEmpty().startsWith("Custom:"))
        }
        assertTrue(config("http://localhost:8000/v1").endpoint().toString().startsWith("http://localhost:8000"))
    }

    @Test fun chatStreamingSendsVisionAndHonestIdentity() {
        Station(body = events(
            """{"choices":[{"delta":{"role":"assistant","content":null},"finish_reason":null}]}""",
            """{"choices":[{"delta":{"content":"tap #2\n"},"finish_reason":null}]}""",
            """{"choices":[{"delta":{"content":"done\n"},"finish_reason":"stop"}]}""",
            "[DONE]",
        )).use { station ->
            val output = StringBuilder()
            runBlocking { CustomPlanner(config(station.base), client).stream(turn("aGVsbG8="), output::append) }
            assertEquals("tap #2\ndone\n", output.toString())
            val request = station.takeRequest()
            assertEquals("/api/v1/chat/completions", request.path)
            assertEquals("Bearer $key", request.authorization)
            assertTrue(request.userAgent.startsWith("PhoneDive/"))
            assertTrue(request.userAgent.contains("github.com/levanphuc342/phonedive"))
            assertEquals("PhoneDive Custom", request.title)
            assertEquals("https://github.com/levanphuc342/phonedive", request.referer)
            val body = JSONObject(request.body)
            assertEquals("vendor/model-name", body.getString("model"))
            assertTrue(body.getBoolean("stream"))
            assertFalse(body.has("tools"))
            assertFalse(body.has("provider"))
            assertFalse(body.has("thinking"))
            val messages = body.getJSONArray("messages")
            assertEquals("PhoneDive command system prompt", messages.getJSONObject(0).getString("content"))
            val content = messages.getJSONObject(1).getJSONArray("content")
            assertEquals("Current screen and request", content.getJSONObject(0).getString("text"))
            assertEquals("data:image/jpeg;base64,aGVsbG8=", content.getJSONObject(1).getJSONObject("image_url").getString("url"))
        }
    }

    @Test fun responsesStreamingSendsVisionAndInstructions() {
        Station(body = events(
            """{"type":"response.output_text.delta","delta":"look\n"}""",
            """{"type":"response.output_text.done","text":"look\n"}""",
            """{"type":"response.completed","response":{"status":"completed","output":[]}}""",
        )).use { station ->
            val output = StringBuilder()
            runBlocking { CustomPlanner(config(station.base, CustomProtocol.RESPONSES), client).stream(turn("aGVsbG8="), output::append) }
            assertEquals("look\n", output.toString())
            val request = station.takeRequest()
            assertEquals("/api/v1/responses", request.path)
            val body = JSONObject(request.body)
            assertFalse(body.getBoolean("store"))
            assertEquals("PhoneDive command system prompt", body.getString("instructions"))
            val content = body.getJSONArray("input").getJSONObject(0).getJSONArray("content")
            assertEquals("input_text", content.getJSONObject(0).getString("type"))
            assertEquals("input_image", content.getJSONObject(1).getString("type"))
            assertEquals("data:image/jpeg;base64,aGVsbG8=", content.getJSONObject(1).getString("image_url"))
            assertFalse(body.has("tools"))
        }
    }

    @Test fun acceptsMultilineSseWithCommentsAndCrLf() {
        val sse = ": keepalive\r\nevent: message\r\ndata: {\r\ndata: \"choices\": [{\"delta\": {\"content\": \"done\\n\"}, \"finish_reason\": \"stop\"}]}\r\n\r\ndata: [DONE]\r\n\r\n"
        Station(body = sse).use { station ->
            val output = StringBuilder()
            runBlocking { CustomPlanner(config(station.base), client).stream(turn(), output::append) }
            assertEquals("done\n", output.toString())
            val body = JSONObject(station.takeRequest().body)
            assertEquals("Current screen and request", body.getJSONArray("messages").getJSONObject(1).getString("content"))
        }
    }

    @Test fun acceptsChatJsonFallback() {
        Station(type = "application/json", body = """{"choices":[{"message":{"content":"done\n"},"finish_reason":"stop"}]}""").use { station ->
            val output = StringBuilder()
            runBlocking { CustomPlanner(config(station.base), client).stream(turn(), output::append) }
            assertEquals("done\n", output.toString())
        }
    }

    @Test fun acceptsResponsesJsonFallback() {
        Station(type = "application/json", body = """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"done\n"}]}]}""").use { station ->
            val output = StringBuilder()
            runBlocking { CustomPlanner(config(station.base, CustomProtocol.RESPONSES), client).stream(turn(), output::append) }
            assertEquals("done\n", output.toString())
        }
    }

    @Test fun responsesCompletionCanSupplyFinalTextWithoutDelta() {
        Station(body = events("""{"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"done\n"}]}]}}""")).use { station ->
            val output = StringBuilder()
            runBlocking { CustomPlanner(config(station.base, CustomProtocol.RESPONSES), client).stream(turn(), output::append) }
            assertEquals("done\n", output.toString())
        }
    }

    @Test fun validatesResponsesFinalItemsEvenAfterTextWasStreamed() {
        val finalItems = listOf(
            """{"type":"function_call","name":"tap"}""",
            """{"type":"message","content":[{"type":"refusal","refusal":"station refusal"}]}""",
        )
        finalItems.forEach { item ->
            Station(body = events(
                """{"type":"response.output_text.delta","delta":"look\n"}""",
                """{"type":"response.completed","response":{"status":"completed","output":[$item]}}""",
            )).use { station ->
                val failure = error { runBlocking { CustomPlanner(config(station.base, CustomProtocol.RESPONSES), client).stream(turn()) {} } }
                assertTrue(failure.message.orEmpty().startsWith("Custom:"))
            }
        }
    }

    @Test fun connectionTestDoesNotSendScreensOrExecuteReturnedCommands() {
        Station(body = events("""{"choices":[{"delta":{"content":"ready"},"finish_reason":"stop"}]}""", "[DONE]")).use { station ->
            val result = runBlocking { CustomPlanner(config(station.base), client).testConnection() }
            assertTrue(result.contains("Connected"))
            assertTrue(result.contains("Vision and phone actions were not tested"))
            val request = station.takeRequest()
            val content = JSONObject(request.body).getJSONArray("messages").getJSONObject(1).get("content")
            assertTrue(content is String)
            assertFalse(request.body.contains("image_url"))
            assertFalse(request.body.contains("Current screen"))
        }
    }

    @Test fun reasoningEffortIsProtocolSpecificForInferenceAndConnectionTest() {
        for (protocol in CustomProtocol.entries) {
            for (effort in CustomReasoningEffort.entries) {
                for (connectionTest in listOf(false, true)) {
                    Station(body = readyEvents(protocol)).use { station ->
                        val planner = CustomPlanner(config(station.base, protocol, effort), client)
                        runBlocking {
                            if (connectionTest) assertTrue(planner.testConnection().startsWith("Connected:"))
                            else planner.stream(turn()) {}
                        }
                        val body = JSONObject(station.takeRequest().body)
                        assertFalse(body.has("effort"))
                        if (effort == CustomReasoningEffort.DEFAULT) {
                            assertFalse(body.has("reasoning"))
                            assertFalse(body.has("reasoning_effort"))
                        } else if (protocol == CustomProtocol.RESPONSES) {
                            assertEquals(1, body.getJSONObject("reasoning").length())
                            assertEquals(effort.id, body.getJSONObject("reasoning").getString("effort"))
                            assertFalse(body.has("reasoning_effort"))
                        } else {
                            assertEquals(effort.id, body.getString("reasoning_effort"))
                            assertFalse(body.has("reasoning"))
                        }
                        if (connectionTest) {
                            assertFalse(body.toString().contains("image_url"))
                            assertFalse(body.toString().contains("input_image"))
                        }
                    }
                }
            }
        }
    }

    @Test fun customTimeoutsApplyToBothProtocolsAndRequestPathsWithoutChangingSharedClient() {
        val sharedClient = client.newBuilder()
            .connectTimeout(1, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS)
            .build()
        for (protocol in CustomProtocol.entries) {
            for (connectionTest in listOf(false, true)) {
                var requests = 0
                val observedClient = sharedClient.newBuilder().addInterceptor { chain ->
                    requests++
                    assertEquals(8_000, chain.connectTimeoutMillis())
                    assertEquals(15_000, chain.writeTimeoutMillis())
                    assertEquals(180_000, chain.readTimeoutMillis())
                    assertEquals(TimeUnit.SECONDS.toNanos(300), chain.call().timeout().timeoutNanos())
                    chain.proceed(chain.request())
                }.build()
                Station(body = readyEvents(protocol)).use { station ->
                    val planner = CustomPlanner(config(station.base, protocol), observedClient)
                    runBlocking {
                        if (connectionTest) assertTrue(planner.testConnection().startsWith("Connected:"))
                        else planner.stream(turn()) {}
                    }
                    assertEquals(1, requests)
                }
            }
        }
        assertEquals(1_000, sharedClient.connectTimeoutMillis)
        assertEquals(2_000, sharedClient.writeTimeoutMillis)
        assertEquals(3_000, sharedClient.readTimeoutMillis)
        assertEquals(4_000, sharedClient.callTimeoutMillis)
    }

    @Test fun slowStationCanDelayHeadersOrFirstBodyBytesBeyondThirtySeconds() = runBlocking {
        withTimeout(50_000) {
            CustomProtocol.entries.flatMap { protocol ->
                listOf(false, true).map { connectionTest ->
                    async(Dispatchers.IO) {
                        Station(
                            body = readyEvents(protocol),
                            headersDelayMillis = if (connectionTest) 35_000L else 0L,
                            bodyDelayMillis = if (connectionTest) 0L else 35_000L,
                        ).use { station ->
                            val planner = CustomPlanner(config(station.base, protocol), client)
                            if (connectionTest) {
                                assertTrue(planner.testConnection().startsWith("Connected:"))
                            } else {
                                val output = StringBuilder()
                                planner.stream(turn(), output::append)
                                assertEquals("ready", output.toString())
                            }
                            assertEquals(1, station.requests.size)
                        }
                    }
                }
            }.awaitAll()
        }
        Unit
    }

    @Test fun errorsNeverEchoStationBodyOrSecret() {
        for (code in listOf(400, 401, 403, 404, 422, 429, 500, 503)) {
            Station(status = code, type = "application/json", body = """{"error":{"message":"Bearer $key server-secret"}}""").use { station ->
                val failure = error { runBlocking { CustomPlanner(config(station.base), client).stream(turn()) {} } }
                assertTrue(failure.message.orEmpty().contains("HTTP $code"))
                assertFalse(failure.message.orEmpty().contains(key))
                assertFalse(failure.message.orEmpty().contains("server-secret"))
                val diagnostic = failure.stackTraceToString()
                assertFalse(diagnostic.contains(key))
                assertFalse(diagnostic.contains("server-secret"))
            }
        }
    }

    @Test fun redirectsAreNotFollowed() {
        Station(status = 307, body = "redirect", location = "https://redirect.example/steal").use { station ->
            val failure = error { runBlocking { CustomPlanner(config(station.base), client).stream(turn()) {} } }
            assertTrue(failure.message.orEmpty().contains("redirect refused"))
            assertEquals(1, station.requests.size)
        }
    }

    @Test fun rejectsMalformedHtmlEmptyAndTruncatedOutput() {
        val cases = listOf(
            Triple(CustomProtocol.CHAT_COMPLETIONS, "text/event-stream", events("bad-json-$key")),
            Triple(CustomProtocol.CHAT_COMPLETIONS, "text/html", "<html>$key</html>"),
            Triple(CustomProtocol.CHAT_COMPLETIONS, "text/event-stream", events("[DONE]")),
            Triple(CustomProtocol.CHAT_COMPLETIONS, "text/event-stream", events("""{"choices":[{"delta":{"content":"tap #2\n"}}]}""")),
            Triple(CustomProtocol.RESPONSES, "text/event-stream", events("""{"type":"response.output_text.delta","delta":"done\n"}""", "[DONE]")),
            Triple(CustomProtocol.RESPONSES, "text/event-stream", events("""{"type":"response.completed","response":{"status":"completed","output":[]}}""")),
        )
        cases.forEach { (protocol, type, body) ->
            Station(type = type, body = body).use { station ->
                val failure = error { runBlocking { CustomPlanner(config(station.base, protocol), client).stream(turn()) {} } }
                assertFalse(failure.message.orEmpty().contains(key))
                assertTrue(failure.message.orEmpty().startsWith("Custom:"))
            }
        }
    }

    @Test fun rejectsNativeToolCallsAndGenerationFailures() {
        val cases = listOf(
            CustomProtocol.CHAT_COMPLETIONS to """{"choices":[{"delta":{"content":null,"tool_calls":[{"function":{"name":"tap"}}]},"finish_reason":"tool_calls"}]}""",
            CustomProtocol.CHAT_COMPLETIONS to """{"choices":[{"delta":{},"finish_reason":"length"}]}""",
            CustomProtocol.CHAT_COMPLETIONS to """{"error":{"message":"$key"}}""",
            CustomProtocol.RESPONSES to """{"type":"response.output_item.added","item":{"type":"function_call","name":"tap"}}""",
            CustomProtocol.RESPONSES to """{"type":"response.failed","response":{"error":{"message":"$key"}}}""",
            CustomProtocol.RESPONSES to """{"type":"response.incomplete"}""",
        )
        cases.forEach { (protocol, data) ->
            Station(body = events(data)).use { station ->
                val failure = error { runBlocking { CustomPlanner(config(station.base, protocol), client).stream(turn()) {} } }
                assertFalse(failure.message.orEmpty().contains(key))
                assertTrue(failure.message.orEmpty().startsWith("Custom:"))
            }
        }
    }

    @Test fun refusesUnboundedSseLines() {
        Station(body = "data: " + "x".repeat(262145) + "\n\n").use { station ->
            val failure = error { runBlocking { CustomPlanner(config(station.base), client).stream(turn()) {} } }
            assertTrue(failure.message.orEmpty().contains("size limit"))
        }
    }

    @Test fun cancellingBlockedStreamReturnsPromptly() {
        val release = CountDownLatch(1)
        Station(body = "", holdOpen = release).use { station ->
            runBlocking {
                val job = launch(Dispatchers.Default) { CustomPlanner(config(station.base), client).stream(turn()) {} }
                assertNotNull(station.requests.poll(5, TimeUnit.SECONDS))
                try {
                    withTimeout(2000) { job.cancelAndJoin() }
                    assertTrue(job.isCancelled)
                } finally {
                    release.countDown()
                }
            }
        }
    }

    private fun error(block: () -> Unit): PlannerError {
        try {
            block()
        } catch (failure: PlannerError) {
            return failure
        }
        throw AssertionError("Expected PlannerError")
    }

    private fun events(vararg events: String) = events.joinToString("") { "data: $it\n\n" }

    private fun readyEvents(protocol: CustomProtocol): String = when (protocol) {
        CustomProtocol.CHAT_COMPLETIONS -> events(
            """{"choices":[{"delta":{"content":"ready"},"finish_reason":"stop"}]}""",
            "[DONE]",
        )
        CustomProtocol.RESPONSES -> events(
            """{"type":"response.output_text.delta","delta":"ready"}""",
            """{"type":"response.completed","response":{"status":"completed","output":[]}}""",
        )
    }

    private data class CapturedRequest(
        val path: String,
        val authorization: String,
        val userAgent: String,
        val title: String,
        val referer: String,
        val body: String,
    )

    private class Station(
        private val status: Int = 200,
        private val type: String = "text/event-stream",
        private val body: String,
        private val location: String? = null,
        private val holdOpen: CountDownLatch? = null,
        private val headersDelayMillis: Long = 0L,
        private val bodyDelayMillis: Long = 0L,
    ) : AutoCloseable {
        val requests = LinkedBlockingQueue<CapturedRequest>()
        private val executor = Executors.newCachedThreadPool { runnable -> Thread(runnable).apply { isDaemon = true } }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = this@Station.executor
            createContext("/") { exchange ->
                exchange.use {
                    requests.put(CapturedRequest(
                        exchange.requestURI.path,
                        exchange.requestHeaders.getFirst("Authorization").orEmpty(),
                        exchange.requestHeaders.getFirst("User-Agent").orEmpty(),
                        exchange.requestHeaders.getFirst("X-Title").orEmpty(),
                        exchange.requestHeaders.getFirst("HTTP-Referer").orEmpty(),
                        exchange.requestBody.bufferedReader().use { it.readText() },
                    ))
                    exchange.responseHeaders.add("Content-Type", type)
                    location?.let { exchange.responseHeaders.add("Location", it) }
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    if (headersDelayMillis > 0) Thread.sleep(headersDelayMillis)
                    exchange.sendResponseHeaders(status, if (holdOpen != null) 0 else bytes.size.toLong())
                    exchange.responseBody.use { output ->
                        output.flush()
                        if (bodyDelayMillis > 0) Thread.sleep(bodyDelayMillis)
                        output.write(bytes)
                        output.flush()
                        holdOpen?.await(10, TimeUnit.SECONDS)
                    }
                }
            }
            start()
        }
        val base: String get() = "http://127.0.0.1:${server.address.port}/api/v1"

        fun takeRequest(): CapturedRequest = requests.poll(5, TimeUnit.SECONDS)
            ?: throw AssertionError("Mock station received no request")

        override fun close() {
            holdOpen?.countDown()
            server.stop(0)
            executor.shutdownNow()
        }
    }
}
