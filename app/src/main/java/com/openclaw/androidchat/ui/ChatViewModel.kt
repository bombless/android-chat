package com.openclaw.androidchat.ui

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.openclaw.androidchat.data.ChatMessage
import com.openclaw.androidchat.data.ChatRole
import com.openclaw.androidchat.data.ConfigRepository
import com.openclaw.androidchat.data.ModelOption
import com.openclaw.androidchat.data.flattenModelOptions
import com.openclaw.androidchat.network.LlmApiClient
import com.openclaw.androidchat.util.ImageEncoding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

class ChatViewModel : ViewModel() {
    private companion object {
        const val DEFAULT_MODEL_KEY = "openaix/gpt-5.4"
    }

    private val configRepository = ConfigRepository()
    private val apiClient = LlmApiClient()
    private val idGen = AtomicLong(System.currentTimeMillis())

    private var activeSendJob: Job? = null

    private val _uiState = MutableStateFlow(
        ChatUiState(
            messages = listOf(
                newWelcomeMessage()
            )
        )
    )
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    fun initialize(context: Context) {
        if (_uiState.value.initialized) return

        viewModelScope.launch {
            runCatching {
                configRepository.loadConfig(context).flattenModelOptions()
            }.onSuccess { options ->
                val preferred = options.firstOrNull {
                    it.key.equals(DEFAULT_MODEL_KEY, ignoreCase = true)
                } ?: options.firstOrNull()
                _uiState.update {
                    it.copy(
                        initialized = true,
                        modelOptions = options,
                        selectedModelKey = preferred?.key,
                        status = if (options.isEmpty()) "openclaw.json 里没有可用模型。" else "已加载 ${options.size} 个模型。"
                    )
                }
            }.onFailure { throwable ->
                _uiState.update {
                    it.copy(
                        initialized = true,
                        status = "加载 openclaw.json 失败: ${throwable.message}"
                    )
                }
            }
        }
    }

    fun updateInput(text: String) {
        _uiState.update { it.copy(inputText = text) }
    }

    fun selectModel(key: String) {
        _uiState.update { it.copy(selectedModelKey = key, status = null) }
    }

    fun clearStatus() {
        _uiState.update { it.copy(status = null) }
    }

    fun clearSelectedImage() {
        _uiState.update {
            it.copy(
                selectedImageUri = null,
                selectedImageDataUri = null
            )
        }
    }

    fun setStreamEnabled(enabled: Boolean) {
        _uiState.update { it.copy(streamEnabled = enabled) }
    }

    fun attachImage(context: Context, uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(status = "正在处理图片…") }
            runCatching {
                ImageEncoding.encodeForModel(context, uri)
            }.onSuccess { encoded ->
                _uiState.update {
                    it.copy(
                        selectedImageUri = uri,
                        selectedImageDataUri = encoded.dataUri,
                        status = "图片已准备好。"
                    )
                }
            }.onFailure { throwable ->
                _uiState.update {
                    it.copy(status = "图片处理失败: ${throwable.message}")
                }
            }
        }
    }

    fun runInterfaceProbe() {
        val state = _uiState.value
        if (state.isSending) return

        val option = currentOption(state)
        if (option == null) {
            _uiState.update { it.copy(status = "请先选择一个模型。") }
            return
        }

        _uiState.update { it.copy(isSending = true, status = "正在执行接口测试…") }
        viewModelScope.launch {
            runCatching {
                apiClient.probeScriptStyleRequest(option)
            }.onSuccess { probe ->
                val summary = buildString {
                    appendLine("【接口测试结果】")
                    appendLine("Provider/Model: ${option.key}")
                    appendLine("Endpoint: ${probe.endpoint}")
                    appendLine("HTTP: ${probe.statusCode}")
                    appendLine("Content-Type: ${probe.contentType.ifBlank { "(empty)" }}")
                    appendLine("Body:")
                    appendLine(probe.body.ifBlank { "(empty)" })
                    appendLine()
                    appendLine("CURL:")
                    appendLine(probe.curl)
                }.trim()

                _uiState.update { current ->
                    current.copy(
                        isSending = false,
                        status = "接口测试完成。",
                        messages = current.messages + ChatMessage(
                            id = idGen.incrementAndGet(),
                            role = ChatRole.System,
                            text = summary,
                            isError = probe.statusCode >= 400
                        )
                    )
                }
            }.onFailure { throwable ->
                _uiState.update { current ->
                    current.copy(
                        isSending = false,
                        status = "接口测试失败。",
                        messages = current.messages + ChatMessage(
                            id = idGen.incrementAndGet(),
                            role = ChatRole.System,
                            text = "【接口测试失败】${throwable.message}",
                            isError = true
                        )
                    )
                }
            }
        }
    }

    fun stopGenerating() {
        activeSendJob?.cancel(CancellationException("用户手动停止"))
    }

    fun startNewChat() {
        activeSendJob?.cancel(CancellationException("用户新开聊天"))
        _uiState.update {
            it.copy(
                messages = listOf(newWelcomeMessage()),
                inputText = "",
                selectedImageUri = null,
                selectedImageDataUri = null,
                isSending = false,
                status = "已开始新聊天。"
            )
        }
    }

    fun send() {
        val state = _uiState.value
        if (state.isSending) return

        val option = currentOption(state)
        if (option == null) {
            _uiState.update { it.copy(status = "请先选择一个模型。") }
            return
        }

        val text = state.inputText.trim()
        val imageDataUri = state.selectedImageDataUri
        val imageUri = state.selectedImageUri
        val streamEnabled = state.streamEnabled

        if (text.isBlank() && imageDataUri.isNullOrBlank()) {
            _uiState.update { it.copy(status = "请输入内容或选择图片。") }
            return
        }

        if (imageDataUri != null && !option.supportsImage) {
            _uiState.update { it.copy(status = "当前模型不支持图片输入，请切换模型或移除图片。") }
            return
        }

        val userMessage = ChatMessage(
            id = idGen.incrementAndGet(),
            role = ChatRole.User,
            text = text,
            imageUri = imageUri,
            imageDataUri = imageDataUri
        )
        val assistantId = idGen.incrementAndGet()
        val placeholder = ChatMessage(
            id = assistantId,
            role = ChatRole.Assistant,
            text = ""
        )

        val requestHistory = (state.messages + userMessage).filterNot { it.isError }

        _uiState.update {
            it.copy(
                inputText = "",
                selectedImageUri = null,
                selectedImageDataUri = null,
                isSending = true,
                status = null,
                messages = it.messages + userMessage + placeholder
            )
        }

        val sendJob = viewModelScope.launch {
            var streamedText = ""

            runCatching {
                val reply = if (streamEnabled) {
                    try {
                        apiClient.streamMessage(
                            option = option,
                            history = requestHistory,
                            onDelta = { delta ->
                                streamedText += delta
                                _uiState.update { current ->
                                    current.copy(messages = replaceMessage(current.messages, assistantId) {
                                        it.copy(text = streamedText)
                                    })
                                }
                            }
                        )
                    } catch (throwable: Throwable) {
                        val msg = throwable.message.orEmpty()
                        if (msg.contains("Unsupported content type", ignoreCase = true)) {
                            _uiState.update {
                                it.copy(status = "当前接口不支持流式，已自动切换非流式重试…")
                            }
                            streamedText = ""
                            apiClient.sendMessage(option, requestHistory)
                        } else {
                            throw throwable
                        }
                    }
                } else {
                    apiClient.sendMessage(option, requestHistory)
                }

                if (!streamEnabled) {
                    streamedText = reply
                    _uiState.update { current ->
                        current.copy(messages = replaceMessage(current.messages, assistantId) {
                            it.copy(text = reply)
                        })
                    }
                } else if (streamedText.isBlank()) {
                    streamedText = reply
                    _uiState.update { current ->
                        current.copy(messages = replaceMessage(current.messages, assistantId) {
                            it.copy(text = reply)
                        })
                    }
                }

                reply
            }.onSuccess { reply ->
                val finalText = streamedText.ifBlank { reply }.ifBlank { "模型返回了空响应。" }
                _uiState.update { current ->
                    current.copy(
                        isSending = false,
                        status = null,
                        messages = replaceMessage(current.messages, assistantId) {
                            it.copy(text = finalText)
                        }
                    )
                }
            }.onFailure { throwable ->
                if (throwable is CancellationException) {
                    val finalText = streamedText.ifBlank { "已停止生成。" }
                    _uiState.update { current ->
                        current.copy(
                            isSending = false,
                            status = "已停止生成。",
                            messages = replaceMessage(current.messages, assistantId) {
                                it.copy(text = finalText)
                            }
                        )
                    }
                } else {
                    val errorText = if (streamedText.isNotBlank()) {
                        "$streamedText\n\n[错误] ${throwable.message}"
                    } else {
                        "请求失败: ${throwable.message}"
                    }
                    _uiState.update { current ->
                        current.copy(
                            isSending = false,
                            status = "请求失败，请检查模型配置、网络和 API Key。",
                            messages = replaceMessage(current.messages, assistantId) {
                                it.copy(text = errorText, isError = true)
                            }
                        )
                    }
                }
            }
        }

        activeSendJob = sendJob
        sendJob.invokeOnCompletion {
            if (activeSendJob === sendJob) {
                activeSendJob = null
            }
        }
    }

    private fun replaceMessage(
        messages: List<ChatMessage>,
        targetId: Long,
        mapper: (ChatMessage) -> ChatMessage
    ): List<ChatMessage> {
        return messages.map { message ->
            if (message.id == targetId) mapper(message) else message
        }
    }

    private fun currentOption(state: ChatUiState): ModelOption? {
        return state.modelOptions.firstOrNull { it.key == state.selectedModelKey }
    }

    private fun newWelcomeMessage(): ChatMessage {
        return ChatMessage(
            id = idGen.incrementAndGet(),
            role = ChatRole.System,
            text = "你好，我已经准备好聊天了。你可以选择模型后直接开始，也可以附带图片提问。"
        )
    }
}
