package com.webitel.chat.sdk.internal.extensions

import com.webitel.chat.sdk.Conversation
import com.webitel.chat.sdk.ConversationCloseReason
import com.webitel.chat.sdk.internal.transport.dto.ConversationDto


internal fun ConversationDto.toDomain(): Conversation {
    // A closed conversation always has a reason; fall back to UNSPECIFIED if omitted
    val reason = closeReason?.let(ConversationCloseReason::from)
        ?: ConversationCloseReason.UNSPECIFIED.takeIf { closedAt != null }

    return Conversation(
        id = id,
        dialogId = dialogId,
        createdAt = createdAt,
        closedAt = closedAt,
        closeReason = reason
    )
}
