package com.webitel.chat.sdk.internal.transport.dto


internal data class ConversationDto(
    val id: String,
    val dialogId: String,
    val createdAt: Long,
    val closedAt: Long? = null,
    val closeReason: String? = null,
)
