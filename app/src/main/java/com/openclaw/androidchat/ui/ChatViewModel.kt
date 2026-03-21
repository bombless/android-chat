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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

class ChatViewModel : ViewModel() {
    private val configRepository = ConfigRepository()
    private val apiClient = LlmApiClient()
    private val idGen = AtomicLong(System.currentTimeMillis())

    private val _uiState = MutableStateFlow(
        ChatUiState(
            messages = listOf(
                ChatMessage(
                    id = idGen.incrementAndGet(),
                    role = ChatRole.System,
                    text = "你好，我已经准备好聊天了。你可以选择模型后直接开始，也可以附带图片提问。"
                )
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
                val first = options.firstOrNull()
                _uiState.update {
                    it.copy(
                        initialized = true,
                        modelOptions = options,
                        selectedModelKey = first?.key,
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

        _uiState.update {
            it.copy(
                inputText = "",
                selectedImageUri = null,
                selectedImageDataUri = null,
                isSending = true,
                status = null,
                messages = it.messages + userMessage
            )
        }

        viewModelScope.launch {
            val history = _uiState.value.messages.filterNot { msg -> msg.isError }
            runCatching {
                apiClient.sendMessage(option, history)
            }.onSuccess { reply ->
                val assistant = ChatMessage(
                    id = idGen.incrementAndGet(),
                    role = ChatRole.Assistant,
                    text = reply
                )
                _uiState.update {
                    it.copy(
                        isSending = false,
                        messages = it.messages + assistant
                    )
                }
            }.onFailure { throwable ->
                val err = ChatMessage(
                    id = idGen.incrementAndGet(),
                    role = ChatRole.System,
                    text = "请求失败: ${throwable.message}",
                    isError = true
                )
                _uiState.update {
                    it.copy(
                        isSending = false,
                        messages = it.messages + err,
                        status = "请求失败，请检查模型配置、网络和 API Key。"
                    )
                }
            }
        }
    }

    private fun currentOption(state: ChatUiState): ModelOption? {
        return state.modelOptions.firstOrNull { it.key == state.selectedModelKey }
    }
}
