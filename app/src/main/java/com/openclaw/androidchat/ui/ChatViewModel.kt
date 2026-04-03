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
import kotlin.text.StringBuilder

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
            text = "正在连接模型…",
            isStreaming = true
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
            runCatching {
                val streamedText = StringBuilder()
                apiClient.streamMessage(option, requestHistory) { delta ->
                    streamedText.append(delta)
                    val partial = streamedText.toString()
                    _uiState.update { current ->
                        current.copy(
                            messages = replaceMessage(current.messages, assistantId) {
                                it.copy(
                                    text = partial,
                                    isStreaming = true
                                )
                            }
                        )
                    }
                }
            }.onSuccess { reply ->
                val finalText = reply.ifBlank { "模型返回了空响应。" }
                _uiState.update { current ->
                    current.copy(
                        isSending = false,
                        status = null,
                        messages = replaceMessage(current.messages, assistantId) {
                            it.copy(
                                text = finalText,
                                isStreaming = false
                            )
                        }
                    )
                }
            }.onFailure { throwable ->
                if (throwable is CancellationException) {
                    _uiState.update { current ->
                        current.copy(
                            isSending = false,
                            status = "已停止生成。",
                            messages = replaceMessage(current.messages, assistantId) {
                                it.copy(
                                    text = "已停止生成。",
                                    isStreaming = false
                                )
                            }
                        )
                    }
                } else {
                    _uiState.update { current ->
                        current.copy(
                            isSending = false,
                            status = "请求失败，请检查模型配置、网络和 API Key。",
                            messages = replaceMessage(current.messages, assistantId) {
                                it.copy(
                                    text = "请求失败: ${throwable.message}",
                                    isError = true,
                                    isStreaming = false
                                )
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
