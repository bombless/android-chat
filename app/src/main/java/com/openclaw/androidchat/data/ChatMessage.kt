package com.openclaw.androidchat.data

import android.net.Uri

enum class ChatRole {
    User,
    Assistant,
    System
}

data class ChatMessage(
    val id: Long,
    val role: ChatRole,
    val text: String,
    val imageUri: Uri? = null,
    val imageDataUri: String? = null,
    val isError: Boolean = false,
    val isStreaming: Boolean = false
)
