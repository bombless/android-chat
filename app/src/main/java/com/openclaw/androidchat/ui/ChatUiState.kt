package com.openclaw.androidchat.ui

import android.net.Uri
import com.openclaw.androidchat.data.ChatMessage
import com.openclaw.androidchat.data.ModelOption

data class ChatUiState(
    val initialized: Boolean = false,
    val modelOptions: List<ModelOption> = emptyList(),
    val selectedModelKey: String? = null,
    val streamEnabled: Boolean = true,
    val messages: List<ChatMessage> = emptyList(),
    val inputText: String = "",
    val selectedImageUri: Uri? = null,
    val selectedImageDataUri: String? = null,
    val isSending: Boolean = false,
    val status: String? = null
)
