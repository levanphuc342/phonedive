package app.phonedive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class CustomProtocol(val id: String, val title: String) {
    CHAT_COMPLETIONS("chat_completions", "Chat Completions"),
    RESPONSES("responses", "Responses");

    companion object {
        fun fromId(id: String): CustomProtocol = entries.firstOrNull { it.id == id } ?: CHAT_COMPLETIONS
    }
}

enum class CustomReasoningEffort(val id: String) {
    DEFAULT("default"),
    LOW("low"),
    MEDIUM("medium"),
    HIGH("high");

    companion object {
        fun fromId(id: String): CustomReasoningEffort = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

data class CustomProviderConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val protocol: CustomProtocol,
    val reasoningEffort: CustomReasoningEffort = CustomReasoningEffort.DEFAULT,
) {
    fun validated(): CustomProviderConfig {
        val url = baseUrl.trim().toHttpUrlOrNull()
            ?: throw PlannerError("Custom: enter a valid Base URL, such as https://station.example/v1.")
        if (url.scheme != "https" && !(url.scheme == "http" && url.host in setOf("127.0.0.1", "localhost"))) {
            throw PlannerError("Custom: use HTTPS. HTTP is supported only for 127.0.0.1 or localhost.")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) {
            throw PlannerError("Custom: Base URL must not contain credentials, a query, or a fragment.")
        }
        val path = url.encodedPath.trimEnd('/')
        if (path.endsWith("/chat/completions") || path.endsWith("/responses")) {
            throw PlannerError("Custom: enter the API base, such as https://station.example/v1, without /chat/completions or /responses.")
        }
        val key = apiKey.trim()
        if (key.isEmpty()) throw PlannerError("Custom: enter an API key.")
        if (key.length > 8192 || key.any { it !in '!'..'~' }) {
            throw PlannerError("Custom: API key must contain only printable ASCII characters without spaces.")
        }
        val modelId = model.trim()
        if (modelId.isEmpty()) throw PlannerError("Custom: enter the exact model name supplied by the station.")
        if (modelId.length > 256 || modelId.any { it.isISOControl() }) {
            throw PlannerError("Custom: model name is too long or contains control characters.")
        }
        return copy(baseUrl = url.toString().trimEnd('/'), apiKey = key, model = modelId)
    }

    fun endpoint(): HttpUrl {
        val config = validated()
        val base = config.baseUrl.toHttpUrlOrNull() ?: throw PlannerError("Custom: invalid Base URL.")
        val suffix = if (protocol == CustomProtocol.RESPONSES) "responses" else "chat/completions"
        return base.newBuilder().addPathSegments(suffix).build()
    }

    // Configuration can appear in debugger output; never include credentials or user-entered URLs.
    override fun toString(): String = "CustomProviderConfig(protocol=${protocol.id}, credentials=redacted)"
}

/** Uses the existing PhoneDive command-text executor; native JSON function calls are unsupported. */
class CustomPlanner(config: CustomProviderConfig, client: OkHttpClient = Http.cloud) : Planner {
    private val config = config.validated()
    private val client = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        // Slow stations may take a minute to send headers or the first token.
        // Keep a finite read timeout for idle streams and a total generation budget.
        .readTimeout(180, TimeUnit.SECONDS)
        .callTimeout(300, TimeUnit.SECONDS)
        .build()

    override val name: String = "custom:${config.protocol.id}"

    override suspend fun stream(turn: Turn, onText: (String) -> Unit) {
        request(turn, onText = onText)
    }

    /** A small text inference only. It sends no screen data and never executes returned commands. */
    suspend fun testConnection(): String {
        request(
            Turn("custom-connection-test", "You are testing an API connection. Reply with the single word ready.", "Reply with the single word ready.", null),
            onText = {},
        )
        return "Connected: model returned text using ${config.protocol.title}. Vision and phone actions were not tested."
    }

    private fun requestBody(turn: Turn): JSONObject {
        val body = JSONObject().put("model", config.model).put("stream", true)
        if (config.protocol == CustomProtocol.CHAT_COMPLETIONS) {
            val content: Any = turn.image?.let { image ->
                JSONArray()
                    .put(JSONObject().put("type", "text").put("text", turn.text))
                    .put(JSONObject().put("type", "image_url").put("image_url",
                        JSONObject().put("url", "data:image/jpeg;base64,$image")))
            } ?: turn.text
            body.put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", turn.system))
                .put(JSONObject().put("role", "user").put("content", content)))
        } else {
            val content = JSONArray().put(JSONObject().put("type", "input_text").put("text", turn.text))
            turn.image?.let { content.put(JSONObject().put("type", "input_image").put("image_url", "data:image/jpeg;base64,$it")) }
            body.put("store", false).put("instructions", turn.system)
                .put("input", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
        }
        if (config.reasoningEffort != CustomReasoningEffort.DEFAULT) {
            if (config.protocol == CustomProtocol.RESPONSES) {
                body.put("reasoning", JSONObject().put("effort", config.reasoningEffort.id))
            } else {
                body.put("reasoning_effort", config.reasoningEffort.id)
            }
        }
        return body
    }

    private suspend fun request(turn: Turn, onText: (String) -> Unit): Unit =
        suspendCancellableCoroutine { continuation ->
            val request = Request.Builder()
                .url(config.endpoint())
                .header("Authorization", "Bearer ${config.apiKey}")
                .header("Accept", "text/event-stream, application/json")
                .header("User-Agent", "PhoneDive/${BuildConfig.VERSION_NAME} (+https://github.com/levanphuc342/phonedive)")
                .header("X-Title", "PhoneDive Custom")
                .header("HTTP-Referer", "https://github.com/levanphuc342/phonedive")
                .post(requestBody(turn).toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(safeError(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { res ->
                            if (!res.isSuccessful) throw httpError(res.code)
                            val body = res.body ?: throw PlannerError("Custom: station returned an empty response.")
                            val parser = OutputParser(config.protocol) { text ->
                                if (!continuation.isActive) throw CancellationException()
                                onText(text)
                            }
                            body.charStream().buffered().use { reader ->
                                when (body.contentType()?.subtype?.lowercase()) {
                                    "event-stream" -> readEvents(reader, parser) { continuation.isActive }
                                    "json" -> parser.json(readBounded(reader))
                                    else -> throw PlannerError("Custom: expected text/event-stream or application/json. Check Base URL and protocol; the station may have returned an HTML page.")
                                }
                            }
                            parser.finish()
                        }
                        if (continuation.isActive) continuation.resume(Unit)
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(safeError(e))
                    }
                }
            })
        }

    private class OutputParser(private val protocol: CustomProtocol, private val onText: (String) -> Unit) {
        private var emitted = false
        private var completed = false
        private var outputChars = 0

        private fun emit(text: String?) {
            if (text.isNullOrEmpty()) return
            outputChars += text.length
            if (outputChars > MAX_RESPONSE_CHARS) throw PlannerError("Custom: station response exceeded the size limit.")
            emitted = true
            onText(text)
        }

        fun event(data: String): Boolean {
            if (data == "[DONE]") {
                if (protocol == CustomProtocol.CHAT_COMPLETIONS) completed = true
                return true
            }
            val event = JSONObject(data)
            rejectError(event)
            if (protocol == CustomProtocol.CHAT_COMPLETIONS) {
                val choice = event.optJSONArray("choices")?.optJSONObject(0) ?: return false
                val delta = choice.optJSONObject("delta")
                delta?.let {
                    rejectChatTools(it)
                    if (!it.optStringOrNull("refusal").isNullOrEmpty()) throw PlannerError("Custom: the model refused the request.")
                    emit(it.optStringOrNull("content"))
                }
                finishReason(choice.optStringOrNull("finish_reason"))
            } else {
                when (event.optString("type")) {
                    "response.output_text.delta" -> emit(event.optStringOrNull("delta"))
                    "response.completed" -> {
                        val response = event.optJSONObject("response")
                        if (response != null) {
                            rejectError(response)
                            checkResponseStatus(response)
                            val finalText = responseText(response)
                            if (!emitted) emit(finalText)
                        }
                        completed = true
                    }
                    "error", "response.failed" -> throw PlannerError("Custom: the station reported a generation error. Check the model and station status.")
                    "response.incomplete" -> throw PlannerError("Custom: model output was incomplete. Increase the station output limit or use another model.")
                    "response.refusal.delta", "response.refusal.done" -> throw PlannerError("Custom: the model refused the request.")
                    "response.output_item.added", "response.output_item.done" -> event.optJSONObject("item")?.let(::rejectResponseTool)
                    "response.function_call_arguments.delta", "response.function_call_arguments.done" -> throw toolsError()
                }
            }
            return false
        }

        fun json(raw: String) {
            val response = JSONObject(raw)
            rejectError(response)
            if (protocol == CustomProtocol.CHAT_COMPLETIONS) {
                val choice = response.optJSONArray("choices")?.optJSONObject(0)
                    ?: throw PlannerError("Custom: response has no Chat Completions choice. Check protocol.")
                val message = choice.optJSONObject("message")
                    ?: throw PlannerError("Custom: response has no assistant message.")
                rejectChatTools(message)
                if (!message.optStringOrNull("refusal").isNullOrEmpty()) throw PlannerError("Custom: the model refused the request.")
                finishReason(choice.optStringOrNull("finish_reason"))
                emit(message.optStringOrNull("content"))
            } else {
                checkResponseStatus(response)
                emit(responseText(response))
            }
            completed = true
        }

        private fun finishReason(reason: String?) {
            when (reason) {
                "stop" -> completed = true
                "tool_calls", "function_call" -> throw toolsError()
                "length" -> throw PlannerError("Custom: model output reached the station token limit. Increase its output limit or use another model.")
                "content_filter" -> throw PlannerError("Custom: station content filtering stopped the response.")
            }
        }

        fun finish() {
            if (!completed) throw PlannerError("Custom: stream ended before completion. Check station streaming support and connection.")
            if (!emitted) throw PlannerError("Custom: model returned no text. PhoneDive requires command-text output; native JSON tool calls and reasoning-only output are unsupported.")
        }

        private fun checkResponseStatus(response: JSONObject) {
            val status = response.optStringOrNull("status")
            if (status != null && status != "completed") {
                throw PlannerError("Custom: Responses output was not completed. Check the station output limit and model.")
            }
        }

        private fun responseText(response: JSONObject): String = buildString {
            val output = response.optJSONArray("output") ?: return@buildString
            for (i in 0 until output.length()) {
                val item = output.optJSONObject(i) ?: continue
                rejectResponseTool(item)
                val content = item.optJSONArray("content") ?: continue
                for (j in 0 until content.length()) {
                    val part = content.optJSONObject(j) ?: continue
                    when (part.optString("type")) {
                        "output_text" -> append(part.optStringOrNull("text").orEmpty())
                        "refusal" -> throw PlannerError("Custom: the model refused the request.")
                    }
                }
            }
        }

        private fun rejectResponseTool(item: JSONObject) {
            if (item.optString("type").endsWith("_call")) throw toolsError()
        }

        private fun rejectChatTools(message: JSONObject) {
            if ((message.optJSONArray("tool_calls")?.length() ?: 0) > 0 || !message.isNull("function_call")) throw toolsError()
        }

        private fun rejectError(response: JSONObject) {
            if (!response.isNull("error")) throw PlannerError("Custom: the station reported an API error. Check the key, model, protocol, and station status.")
        }
    }

    companion object {
        private const val MAX_EVENT_CHARS = 262144
        private const val MAX_RESPONSE_CHARS = 2097152

        private fun toolsError() = PlannerError("Custom: native JSON tool calls are unsupported. Choose a model that emits PhoneDive command text. Changing protocol does not enable native tools.")

        private fun readEvents(reader: BufferedReader, parser: OutputParser, active: () -> Boolean) {
            val data = StringBuilder()
            var total = 0
            fun dispatch(): Boolean {
                if (data.isEmpty()) return false
                val event = data.toString().trimEnd('\n')
                data.setLength(0)
                return parser.event(event)
            }
            while (true) {
                if (!active()) throw CancellationException()
                val line = readLineBounded(reader) ?: break
                total += line.length + 1
                if (total > MAX_RESPONSE_CHARS) throw PlannerError("Custom: station response exceeded the size limit.")
                if (line.isEmpty()) {
                    if (dispatch()) return
                } else if (line.startsWith("data:")) {
                    data.append(line.substring(5).removePrefix(" ")).append('\n')
                    if (data.length > MAX_EVENT_CHARS) throw PlannerError("Custom: station stream event exceeded the size limit.")
                }
            }
            dispatch()
        }

        private fun readLineBounded(reader: BufferedReader): String? {
            val line = StringBuilder()
            while (true) {
                val c = reader.read()
                if (c < 0) return if (line.isEmpty()) null else line.toString().trimEnd('\r')
                if (c == '\n'.code) return line.toString().trimEnd('\r')
                line.append(c.toChar())
                if (line.length > MAX_EVENT_CHARS) throw PlannerError("Custom: station stream line exceeded the size limit.")
            }
        }

        private fun readBounded(reader: BufferedReader): String {
            val result = StringBuilder()
            val chunk = CharArray(4096)
            while (true) {
                val count = reader.read(chunk)
                if (count < 0) return result.toString()
                if (result.length + count > MAX_RESPONSE_CHARS) throw PlannerError("Custom: station response exceeded the size limit.")
                result.append(chunk, 0, count)
            }
        }

        private fun safeError(error: Exception): Exception = when (error) {
            is CancellationException -> error
            is PlannerError -> error
            is SocketTimeoutException -> PlannerError("Custom: request timed out. Check the station connection and streaming support.")
            is UnknownHostException -> PlannerError("Custom: could not resolve the station host. Check Base URL and DNS.")
            is SSLException -> PlannerError("Custom: TLS connection failed. Check the station HTTPS certificate.")
            is ConnectException -> PlannerError("Custom: could not connect to the station. Check Base URL, port, and network.")
            is JSONException -> PlannerError("Custom: station returned invalid JSON. Check protocol and streaming compatibility.")
            is IOException -> PlannerError("Custom: station connection failed or was interrupted. Check network and station status.")
            else -> PlannerError("Custom: could not process the station response. Check protocol and model compatibility.")
        }

        private fun httpError(code: Int): PlannerError {
            val reason = when (code) {
                400, 422 -> "request rejected. Check model, protocol, and image support; disable screenshots for text-only models."
                401 -> "API key rejected. Check the saved key and station."
                403 -> "station denied access. It may restrict clients or models; PhoneDive does not bypass station restrictions."
                404 -> "endpoint or model not found. Check Base URL, model name, and protocol."
                429 -> "rate limit or quota reached. Check station balance and retry later."
                in 300..399 -> "redirect refused. Enter the station's direct HTTPS API base."
                in 500..599 -> "station or upstream service failed. Retry later or contact the station."
                else -> "request failed. Check station configuration."
            }
            return PlannerError("Custom HTTP $code: $reason")
        }
    }
}
