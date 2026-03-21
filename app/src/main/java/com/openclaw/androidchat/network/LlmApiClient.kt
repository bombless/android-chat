package com.openclaw.androidchat.network

import android.util.Log
import com.openclaw.androidchat.data.ChatMessage
import com.openclaw.androidchat.data.ChatRole
import com.openclaw.androidchat.data.ModelOption
import com.openclaw.androidchat.data.ProviderConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

data class HttpProbeResult(
    val endpoint: String,
    val statusCode: Int,
    val contentType: String,
    val body: String,
    val curl: String
)

class LlmApiClient(
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .build()
) {
    private companion object {
        const val TAG = "OpenClawHttp"
        const val MAX_LOG_BODY = 6000
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }

    suspend fun sendMessage(option: ModelOption, history: List<ChatMessage>): String = withContext(Dispatchers.IO) {
        when (option.provider.api.lowercase()) {
            "openai-completions", "ollama" -> sendOpenAiCompletions(option, history)
            "openai-responses" -> sendOpenAiResponses(option, history)
            "anthropic-messages" -> sendAnthropicMessages(option, history)
            else -> throw IllegalArgumentException("暂不支持接口类型: ${option.provider.api}")
        }
    }

    suspend fun streamMessage(
        option: ModelOption,
        history: List<ChatMessage>,
        onDelta: (String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        when (option.provider.api.lowercase()) {
            "openai-completions", "ollama" -> streamOpenAiCompletions(option, history, onDelta)
            "openai-responses" -> streamOpenAiResponses(option, history, onDelta)
            "anthropic-messages" -> streamAnthropicMessages(option, history, onDelta)
            else -> sendMessage(option, history)
        }
    }

    suspend fun probeScriptStyleRequest(option: ModelOption, question: String = "你好，返回ok"): HttpProbeResult =
        withContext(Dispatchers.IO) {
            val endpoint = endpointOf(option.provider.baseUrl, "chat/completions")
            val payload = buildJsonObject {
                put("model", option.model.id)
                put(
                    "messages",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("role", "user")
                                put("content", question)
                            }
                        )
                    }
                )
                put("stream", false)
            }

            val payloadRaw = json.encodeToString(JsonObject.serializer(), payload)
            val body = jsonRequestBody(payloadRaw)

            val builder = Request.Builder()
                .url(endpoint)
                .post(body)
                .header("Content-Type", "application/json")

            option.provider.headers.forEach { (key, value) ->
                builder.header(key, value)
            }
            applyAuthHeaders(builder, option.provider, option.provider.api)
            val request = builder.build()
            val curl = buildCurlCommand(request, payloadRaw)

            client.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                return@withContext HttpProbeResult(
                    endpoint = endpoint,
                    statusCode = response.code,
                    contentType = response.header("Content-Type").orEmpty(),
                    body = raw.take(MAX_LOG_BODY),
                    curl = curl
                )
            }
        }

    private fun sendOpenAiCompletions(option: ModelOption, history: List<ChatMessage>): String {
        val payload = buildOpenAiCompletionsPayload(option, history, stream = false)
        val endpoint = endpointOf(option.provider.baseUrl, "chat/completions")
        val response = postJson(endpoint, payload, option.provider, option.provider.api)
        return extractOpenAiCompletionText(response)
    }

    private suspend fun streamOpenAiCompletions(
        option: ModelOption,
        history: List<ChatMessage>,
        onDelta: (String) -> Unit
    ): String {
        val payload = buildOpenAiCompletionsPayload(option, history, stream = true)
        val endpoint = endpointOf(option.provider.baseUrl, "chat/completions")
        return streamSse(
            endpoint = endpoint,
            payload = payload,
            provider = option.provider,
            apiType = option.provider.api,
            deltaExtractor = ::extractOpenAiCompletionDelta,
            finalExtractor = ::extractOpenAiCompletionText,
            onDelta = onDelta
        )
    }

    private fun sendOpenAiResponses(option: ModelOption, history: List<ChatMessage>): String {
        val payload = buildOpenAiResponsesPayload(option, history, stream = false)
        val endpoint = endpointOf(option.provider.baseUrl, "responses")
        val response = postJson(endpoint, payload, option.provider, option.provider.api)
        return extractOpenAiResponsesText(response)
    }

    private suspend fun streamOpenAiResponses(
        option: ModelOption,
        history: List<ChatMessage>,
        onDelta: (String) -> Unit
    ): String {
        val payload = buildOpenAiResponsesPayload(option, history, stream = true)
        val endpoint = endpointOf(option.provider.baseUrl, "responses")
        return streamSse(
            endpoint = endpoint,
            payload = payload,
            provider = option.provider,
            apiType = option.provider.api,
            deltaExtractor = ::extractOpenAiResponsesDelta,
            finalExtractor = ::extractOpenAiResponsesText,
            onDelta = onDelta
        )
    }

    private fun sendAnthropicMessages(option: ModelOption, history: List<ChatMessage>): String {
        val payload = buildAnthropicPayload(option, history, stream = false)
        val endpoint = endpointOf(option.provider.baseUrl, "v1/messages")
        val response = postJson(endpoint, payload, option.provider, option.provider.api)
        return extractAnthropicText(response)
    }

    private suspend fun streamAnthropicMessages(
        option: ModelOption,
        history: List<ChatMessage>,
        onDelta: (String) -> Unit
    ): String {
        val payload = buildAnthropicPayload(option, history, stream = true)
        val endpoint = endpointOf(option.provider.baseUrl, "v1/messages")
        return streamSse(
            endpoint = endpoint,
            payload = payload,
            provider = option.provider,
            apiType = option.provider.api,
            deltaExtractor = ::extractAnthropicDelta,
            finalExtractor = ::extractAnthropicText,
            onDelta = onDelta
        )
    }

    private fun buildOpenAiCompletionsPayload(
        option: ModelOption,
        history: List<ChatMessage>,
        stream: Boolean
    ): JsonObject {
        return buildJsonObject {
            put("model", option.model.id)
            put("messages", buildOpenAiMessages(history, option.supportsImage, responsesApi = false))
            if (stream) put("stream", true)
            option.model.maxTokens?.let { put("max_tokens", it.coerceAtMost(8192)) }
        }
    }

    private fun buildOpenAiResponsesPayload(
        option: ModelOption,
        history: List<ChatMessage>,
        stream: Boolean
    ): JsonObject {
        return buildJsonObject {
            put("model", option.model.id)
            put("input", buildOpenAiMessages(history, option.supportsImage, responsesApi = true))
            if (stream) put("stream", true)
            option.model.maxTokens?.let { put("max_output_tokens", it.coerceAtMost(8192)) }
        }
    }

    private fun buildAnthropicPayload(
        option: ModelOption,
        history: List<ChatMessage>,
        stream: Boolean
    ): JsonObject {
        val systemText = history.firstOrNull { it.role == ChatRole.System }?.text?.takeIf { it.isNotBlank() }
        val anthropicMessages = buildJsonArray {
            history
                .filter { it.role == ChatRole.User || it.role == ChatRole.Assistant }
                .forEach { message ->
                    add(
                        buildJsonObject {
                            put("role", roleName(message.role))
                            put("content", buildAnthropicContent(message, option.supportsImage))
                        }
                    )
                }
        }

        return buildJsonObject {
            put("model", option.model.id)
            put("messages", anthropicMessages)
            put("max_tokens", (option.model.maxTokens ?: 4096).coerceAtMost(8192))
            if (stream) put("stream", true)
            systemText?.let { put("system", it) }
        }
    }

    private fun buildOpenAiMessages(
        history: List<ChatMessage>,
        supportsImage: Boolean,
        responsesApi: Boolean
    ): JsonArray {
        return buildJsonArray {
            history.forEach { message ->
                val role = roleName(message.role)
                val hasImage = supportsImage && !message.imageDataUri.isNullOrBlank() && message.role == ChatRole.User

                val contentElement: JsonElement = if (hasImage) {
                    if (responsesApi) {
                        buildJsonArray {
                            if (message.text.isNotBlank()) {
                                add(
                                    buildJsonObject {
                                        put("type", "input_text")
                                        put("text", message.text)
                                    }
                                )
                            }
                            add(
                                buildJsonObject {
                                    put("type", "input_image")
                                    put("image_url", message.imageDataUri)
                                }
                            )
                        }
                    } else {
                        buildJsonArray {
                            if (message.text.isNotBlank()) {
                                add(
                                    buildJsonObject {
                                        put("type", "text")
                                        put("text", message.text)
                                    }
                                )
                            }
                            add(
                                buildJsonObject {
                                    put("type", "image_url")
                                    put(
                                        "image_url",
                                        buildJsonObject {
                                            put("url", message.imageDataUri)
                                        }
                                    )
                                }
                            )
                        }
                    }
                } else if (responsesApi && role == "assistant") {
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("type", "output_text")
                                put("text", message.text)
                            }
                        )
                    }
                } else if (responsesApi) {
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("type", "input_text")
                                put("text", message.text)
                            }
                        )
                    }
                } else {
                    JsonPrimitive(message.text)
                }

                add(
                    buildJsonObject {
                        put("role", role)
                        put("content", contentElement)
                    }
                )
            }
        }
    }

    private fun buildAnthropicContent(message: ChatMessage, supportsImage: Boolean): JsonArray {
        if (message.role != ChatRole.User || !supportsImage || message.imageDataUri.isNullOrBlank()) {
            return buildJsonArray {
                add(
                    buildJsonObject {
                        put("type", "text")
                        put("text", message.text)
                    }
                )
            }
        }

        val parsed = parseDataUri(message.imageDataUri)
        return buildJsonArray {
            if (message.text.isNotBlank()) {
                add(
                    buildJsonObject {
                        put("type", "text")
                        put("text", message.text)
                    }
                )
            } else {
                add(
                    buildJsonObject {
                        put("type", "text")
                        put("text", "请描述这张图片。")
                    }
                )
            }

            add(
                buildJsonObject {
                    put("type", "image")
                    put(
                        "source",
                        buildJsonObject {
                            put("type", "base64")
                            put("media_type", parsed.first)
                            put("data", parsed.second)
                        }
                    )
                }
            )
        }
    }

    private suspend fun streamSse(
        endpoint: String,
        payload: JsonObject,
        provider: ProviderConfig,
        apiType: String,
        deltaExtractor: (JsonObject) -> String?,
        finalExtractor: (JsonObject) -> String,
        onDelta: (String) -> Unit
    ): String {
        val payloadRaw = json.encodeToString(JsonObject.serializer(), payload)
        val requestBody = payloadRaw
            .let(::jsonRequestBody)

        val builder = Request.Builder()
            .url(endpoint)
            .post(requestBody)
            .header("Content-Type", "application/json")

        provider.headers.forEach { (key, value) -> builder.header(key, value) }
        applyAuthHeaders(builder, provider, apiType)
        val request = builder.build()
        logRequest(request, payloadRaw)

        val call = client.newCall(request)
        val parentJob = currentCoroutineContext()[Job]
        val cancelHandle = parentJob?.invokeOnCompletion {
            if (parentJob.isCancelled) call.cancel()
        }

        try {
            call.execute().use { response ->
                val body = response.body ?: throw IllegalStateException("响应体为空")
                logResponseMeta(response)
                if (!response.isSuccessful) {
                    val raw = body.string()
                    logResponseBody(raw)
                    throw IllegalStateException("HTTP ${response.code}: ${raw.take(500)}")
                }

                val contentType = body.contentType()?.toString().orEmpty()
                if (!contentType.contains("text/event-stream", ignoreCase = true)) {
                    val raw = body.string()
                    logResponseBody(raw)
                    val parsed = parseJsonObject(raw)
                    return finalExtractor(parsed).ifBlank { "模型返回了空响应。" }
                }

                val source = body.source()
                val collected = StringBuilder()
                Log.d(TAG, "SSE stream connected.")

                while (true) {
                    if (!currentCoroutineContext().isActive) {
                        throw CancellationException("流式请求已取消")
                    }

                    val line = source.readUtf8Line() ?: break
                    if (line.isBlank() || !line.startsWith("data:")) continue

                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break

                    val event = parseJsonObjectOrNull(data) ?: continue
                    val delta = deltaExtractor(event).orEmpty()
                    if (delta.isNotEmpty()) {
                        collected.append(delta)
                        onDelta(delta)
                    }
                }

                return collected.toString().ifBlank { "模型返回了空响应。" }
            }
        } catch (io: IOException) {
            Log.e(TAG, "Network IO error: ${io.message}", io)
            if (parentJob?.isCancelled == true) {
                throw CancellationException("流式请求已取消", io)
            }
            throw io
        } finally {
            cancelHandle?.dispose()
        }
    }

    private fun postJson(
        endpoint: String,
        payload: JsonObject,
        provider: ProviderConfig,
        apiType: String
    ): JsonObject {
        val payloadRaw = json.encodeToString(JsonObject.serializer(), payload)
        val body = payloadRaw
            .let(::jsonRequestBody)

        val builder = Request.Builder()
            .url(endpoint)
            .post(body)
            .header("Content-Type", "application/json")

        provider.headers.forEach { (key, value) ->
            builder.header(key, value)
        }
        applyAuthHeaders(builder, provider, apiType)
        val request = builder.build()
        logRequest(request, payloadRaw)

        client.newCall(request).execute().use { response ->
            logResponseMeta(response)
            val raw = response.body?.string().orEmpty()
            logResponseBody(raw)
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}: ${raw.take(500)}")
            }
            return parseJsonObject(raw)
        }
    }

    private fun applyAuthHeaders(builder: Request.Builder, provider: ProviderConfig, apiType: String) {
        val apiKey = provider.apiKey?.trim().orEmpty()
        if (apiKey.isEmpty()) return

        if (apiType.equals("anthropic-messages", ignoreCase = true)) {
            builder.header("x-api-key", apiKey)
            builder.header("anthropic-version", "2023-06-01")
            return
        }

        when {
            provider.authHeader == true -> builder.header("Authorization", "Bearer $apiKey")
            provider.auth.equals("api-key", ignoreCase = true) -> builder.header("x-api-key", apiKey)
            provider.authHeader == false -> builder.header("x-api-key", apiKey)
            else -> builder.header("Authorization", "Bearer $apiKey")
        }
    }

    private fun extractOpenAiCompletionDelta(event: JsonObject): String? {
        val choice = event["choices"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
        val content = choice["delta"]?.jsonObject?.get("content") ?: choice["text"]

        return when (content) {
            is JsonPrimitive -> content.contentOrNull
            is JsonArray -> content.joinToString(separator = "") { chunk ->
                when (chunk) {
                    is JsonPrimitive -> chunk.contentOrNull.orEmpty()
                    is JsonObject -> chunk["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    else -> ""
                }
            }
            else -> null
        }
    }

    private fun extractOpenAiResponsesDelta(event: JsonObject): String? {
        val type = event["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (type.contains("output_text.delta")) {
            return event["delta"]?.jsonPrimitive?.contentOrNull
                ?: event["text"]?.jsonPrimitive?.contentOrNull
        }

        return event["delta"]?.jsonPrimitive?.contentOrNull
            ?: event["output_text"]?.jsonPrimitive?.contentOrNull
    }

    private fun extractAnthropicDelta(event: JsonObject): String? {
        val type = event["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (type != "content_block_delta") return null
        return event["delta"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
    }

    private fun extractOpenAiCompletionText(response: JsonObject): String {
        val content = response["choices"]
            ?.jsonArray
            ?.firstOrNull()
            ?.jsonObject
            ?.get("message")
            ?.jsonObject
            ?.get("content")

        return when (content) {
            is JsonPrimitive -> content.contentOrNull.orEmpty()
            is JsonArray -> content.joinToString("\n") {
                when (it) {
                    is JsonPrimitive -> it.contentOrNull.orEmpty()
                    is JsonObject -> it["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    else -> ""
                }
            }.trim()
            else -> ""
        }.ifBlank { "模型返回了空响应。" }
    }

    private fun extractOpenAiResponsesText(response: JsonObject): String {
        response["output_text"]?.jsonPrimitive?.contentOrNull?.let { text ->
            if (text.isNotBlank()) return text
        }

        val output = response["output"]?.jsonArray.orEmpty()
        val chunks = mutableListOf<String>()
        output.forEach { part ->
            val content = part.jsonObject["content"]?.jsonArray.orEmpty()
            content.forEach { chunk ->
                val obj = chunk.jsonObject
                obj["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let(chunks::add)
            }
        }

        return chunks.joinToString("\n").ifBlank { "模型返回了空响应。" }
    }

    private fun extractAnthropicText(response: JsonObject): String {
        val content = response["content"]?.jsonArray.orEmpty()
        val text = content.joinToString("\n") { block ->
            block.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }
        return text.ifBlank { "模型返回了空响应。" }
    }

    private fun parseJsonObject(raw: String): JsonObject {
        val parsed = json.parseToJsonElement(raw)
        return parsed as? JsonObject
            ?: throw IllegalStateException("响应不是 JSON 对象")
    }

    private fun parseJsonObjectOrNull(raw: String): JsonObject? {
        return runCatching { parseJsonObject(raw) }.getOrNull()
    }

    private fun parseDataUri(dataUri: String): Pair<String, String> {
        if (!dataUri.startsWith("data:")) return "image/jpeg" to dataUri
        val commaIndex = dataUri.indexOf(',')
        if (commaIndex <= 0) return "image/jpeg" to dataUri

        val metadata = dataUri.substring(5, commaIndex)
        val data = dataUri.substring(commaIndex + 1)
        val mime = metadata.substringBefore(';').ifBlank { "image/jpeg" }
        return mime to data
    }

    private fun roleName(role: ChatRole): String = when (role) {
        ChatRole.User -> "user"
        ChatRole.Assistant -> "assistant"
        ChatRole.System -> "system"
    }

    private fun endpointOf(baseUrl: String, suffix: String): String {
        val trimmedBase = baseUrl.trim().trimEnd('/')
        val trimmedSuffix = suffix.trim().trimStart('/')
        return if (trimmedBase.endsWith(trimmedSuffix)) {
            trimmedBase
        } else {
            "$trimmedBase/$trimmedSuffix"
        }
    }

    private fun logRequest(request: Request, payloadRaw: String) {
        val bodyContentType = request.body?.contentType()?.toString().orEmpty()
        val headerLines = request.headers.names()
            .sorted()
            .joinToString(separator = "\n") { name ->
                val value = request.header(name).orEmpty()
                "$name: ${maskHeader(name, value)}"
            }
        val curl = buildCurlCommand(request, payloadRaw)

        Log.d(
            TAG,
            "HTTP REQUEST\n${request.method} ${request.url}\nBody-Content-Type: $bodyContentType\nHeaders:\n$headerLines\nBody:\n${payloadRaw.take(MAX_LOG_BODY)}\nCURL EQUIVALENT:\n$curl"
        )
    }

    private fun logResponseMeta(response: Response) {
        val contentType = response.header("Content-Type").orEmpty()
        Log.d(TAG, "HTTP RESPONSE ${response.code} ${response.message} Content-Type=$contentType")
    }

    private fun logResponseBody(raw: String) {
        Log.d(TAG, "HTTP RESPONSE BODY:\n${raw.take(MAX_LOG_BODY)}")
    }

    private fun maskHeader(name: String, value: String): String {
        val sensitive = name.equals("authorization", ignoreCase = true) ||
            name.equals("x-api-key", ignoreCase = true) ||
            name.equals("api-key", ignoreCase = true)
        if (!sensitive) return value
        if (value.length <= 10) return "***"
        return value.take(4) + "***" + value.takeLast(4)
    }

    private fun buildCurlCommand(request: Request, payloadRaw: String): String {
        val parts = mutableListOf<String>()
        parts += "curl -X ${request.method} '${shellEscapeSingleQuotes(request.url.toString())}'"

        request.headers.names().sorted().forEach { name ->
            val value = request.header(name).orEmpty()
            val masked = maskHeader(name, value)
            parts += "-H '${shellEscapeSingleQuotes("$name: $masked")}'"
        }

        if (payloadRaw.isNotBlank()) {
            parts += "--data-raw '${shellEscapeSingleQuotes(payloadRaw.take(MAX_LOG_BODY))}'"
        }

        return parts.joinToString(separator = " \\\n")
    }

    private fun shellEscapeSingleQuotes(value: String): String {
        return value.replace("'", "'\"'\"'")
    }

    private fun jsonRequestBody(payloadRaw: String): RequestBody {
        return payloadRaw.toByteArray(Charsets.UTF_8).toRequestBody(JSON_MEDIA_TYPE)
    }
}
