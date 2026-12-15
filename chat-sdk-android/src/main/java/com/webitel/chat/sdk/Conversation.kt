package com.webitel.chat.sdk


/**
 * A single run of a flow schema within a dialog.
 *
 * All messages exchanged during the run carry its [id] in [Message.conversationId].
 * Once the schema finishes, its next run in the same dialog starts a new conversation.
 */
data class Conversation(

    /** Unique conversation identifier, matches [Message.conversationId]. */
    val id: String,

    /** Identifier of the dialog the conversation belongs to. */
    val dialogId: String,

    /** Conversation start timestamp in milliseconds since epoch. */
    val createdAt: Long,

    /** Conversation close timestamp in milliseconds since epoch, or `null` while open. */
    val closedAt: Long? = null,

    /** Why the conversation was closed, or `null` while open. */
    val closeReason: ConversationCloseReason? = null
) {

    /** Indicates whether the conversation is closed. */
    val isClosed: Boolean
        get() = closedAt != null
}
