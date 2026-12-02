package com.webitel.chat.sdk.internal.transport.dto

import com.webitel.chat.sdk.ChatKeyboardReaction

/**
 * `interactive_callback_event`: a keyboard button of a message was pressed.
 *
 * Selection fields (`button_code`, `callback_data`, `reacted_at`, `reacted_by`)
 * share the format of `reacted_metadata` in a message.
 */
internal data class KeyboardCallbackEventDto(
    val dialogId: String,
    val messageId: String,
    val selection: ChatKeyboardReaction,
)
