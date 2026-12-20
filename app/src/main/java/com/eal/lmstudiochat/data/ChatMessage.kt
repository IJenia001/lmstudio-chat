package com.eal.lmstudiochat.data

import java.util.UUID

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: Role,
    val text: String,
    val reasoning: String = "",
    val imagePath: String? = null,
    val attachmentName: String? = null,
    val attachmentText: String? = null,
    val error: Boolean = false,
    val truncated: Boolean = false,
) {
    fun promptText(): String {
        val fileText = attachmentText?.trim().orEmpty()
        val spoken = text.trim()
        if (fileText.isEmpty()) return spoken
        return buildString {
            append("Содержимое файла ")
            append(attachmentName?.ifBlank { null } ?: "файл")
            append(":\n\n")
            append(fileText)
            if (spoken.isNotEmpty()) {
                append("\n\n")
                append(spoken)
            }
        }
    }
}

enum class Role {
    User,
    Assistant,
}

data class RemoteModel(
    val id: String,
    val name: String,
    val vision: Boolean,
    val loaded: Boolean,
    val contextLength: Int = 0,
)

data class StoredChat(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "Новый чат",
    val updatedAt: Long = System.currentTimeMillis(),
    val messages: List<ChatMessage> = emptyList(),
)

data class ChatSummary(
    val id: String,
    val title: String,
    val updatedAt: Long,
    val preview: String,
)
