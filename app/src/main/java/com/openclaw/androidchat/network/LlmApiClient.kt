package com.openclaw.androidchat.network

import com.openclaw.androidchat.data.ChatMessage
import com.openclaw.androidchat.data.ChatRole
import com.openclaw.androidchat.data.ModelOption
import com.openclaw.androidchat.data.ProviderConfig
import kotlinx.coroutines.Dispatchers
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
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

class LlmApiClient(
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .build()
) {
    suspend fun sendMessage(option: ModelOption, history: List<ChatMessage>): String = withContext(Dispatchers.IO) {
        val apiType = option.provider.api.lowercase()
        when (apiType) {
            "openai-completions", "ollama" -> sendOpenAiCompletions(option, history)
            "openai-responses" -> sendOpenAiResponses(option, history)
            "anthropic-messages" -> sendAnthropicMessages(option, history)
            else -> throw IllegalArgumentException("暂不支持接口类型: ${option.provider.api}")
        }
    }

    private fun sendOpenAiCompletions(option: ModelOption, history: List<ChatMessage>): String {
        val payload = buildJsonObject {
            put("model", option.model.id)
            put("messages", buildOpenAiMessages(history, option.supportsImage, responsesApi = false))
            option.model.maxTokens?.let { put("max_tokens", it.coerceAtMost(8192)) }
        }

        val endpoint = endpointOf(option.provider.baseUrl, "chat/completions")
        val response = postJson(endpoint, payload, option.provider, apiType = option.provider.api)
        return extractOpenAiCompletionText(response)
    }

    private fun sendOpenAiResponses(option: ModelOption, history: List<ChatMessage>): String {
        val payload = buildJsonObject {
            put("model", option.model.id)
            put("input", buildOpenAiMessages(history, option.supportsImage, responsesApi = true))
            option.model.maxTokens?.let { put("max_output_tokens", it.coerceAtMost(8192)) }
        }

        val endpoint = endpointOf(option.provider.baseUrl, "responses")
        val response = postJson(endpoint, payload, option.provider, apiType = option.provider.api)
        return extractOpenAiResponsesText(response)
    }

    private fun sendAnthropicMessages(option: ModelOption, history: List<ChatMessage>): String {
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

        val payload = buildJsonObject {
            put("model", option.model.id)
            put("messages", anthropicMessages)
            put("max_tokens", (option.model.maxTokens ?: 4096).coerceAtMost(8192))
            systemText?.let { put("system", it) }
        }

        val endpoint = endpointOf(option.provider.baseUrl, "v1/messages")
        val response = postJson(endpoint, payload, option.provider, apiType = option.provider.api)
        return extractAnthropicText(response)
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

    private fun postJson(
        endpoint: String,
        payload: JsonObject,
        provider: ProviderConfig,
        apiType: String
    ): JsonObject {
        val body = json.encodeToString(JsonObject.serializer(), payload)
            .toRequestBody("application/json; charset=utf-8".toMediaType())

        val builder = Request.Builder()
            .url(endpoint)
            .post(body)
            .header("Content-Type", "application/json")

        provider.headers.forEach { (key, value) ->
            builder.header(key, value)
        }

        val apiKey = provider.apiKey?.trim().orEmpty()
        if (apiKey.isNotEmpty()) {
            if (apiType.equals("anthropic-messages", ignoreCase = true)) {
                builder.header("x-api-key", apiKey)
                builder.header("anthropic-version", "2023-06-01")
            } else {
                when {
                    provider.authHeader == true -> builder.header("Authorization", "Bearer $apiKey")
                    provider.auth.equals("api-key", ignoreCase = true) -> builder.header("x-api-key", apiKey)
                    provider.authHeader == false -> builder.header("x-api-key", apiKey)
                    else -> builder.header("Authorization", "Bearer $apiKey")
                }
            }
        }

        client.newCall(builder.build()).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}: ${raw.take(500)}")
            }
            val parsed = json.parseToJsonElement(raw)
            return parsed as? JsonObject
                ?: throw IllegalStateException("响应不是 JSON 对象")
        }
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
                it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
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
}
