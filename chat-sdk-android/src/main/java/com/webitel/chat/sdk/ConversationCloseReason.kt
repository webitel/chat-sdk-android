package com.webitel.chat.sdk


/** Reason a conversation was closed, reported in [Conversation.closeReason]. */
enum class ConversationCloseReason(val value: String) {

    /** Reason was not specified by the server. */
    UNSPECIFIED("CONVERSATION_CLOSE_REASON_UNSPECIFIED"),

    /** The bot's flow finished and no operators were left. */
    FLOW_END("CONVERSATION_CLOSE_REASON_FLOW_END"),

    /** The bot's flow finished with an error and no operators were left. */
    FLOW_ERROR("CONVERSATION_CLOSE_REASON_FLOW_ERR"),

    /** The client left with `/close`, even while an operator was still in the dialog. */
    CLIENT_LEAVE("CONVERSATION_CLOSE_REASON_CLIENT_LEAVE"),

    /** The last operator left after the bot's flow had ended. */
    AGENT_LEAVE("CONVERSATION_CLOSE_REASON_AGENT_LEAVE"),

    /** The bot's flow was lost (e.g. flow service restart) and no operators were left. */
    FLOW_LOST("CONVERSATION_CLOSE_REASON_FLOW_LOST"),

    /** Unrecognized value received from the server. */
    UNKNOWN("");

    companion object {
        fun from(value: String): ConversationCloseReason =
            entries.firstOrNull { it.value == value } ?: UNKNOWN
    }
}
