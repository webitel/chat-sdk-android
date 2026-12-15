package com.webitel.chat.sdk


/**
 * Request parameters used to load a page of dialog conversations.
 */
data class ConversationRequest(

    /** Page number to load. */
    val page: Int = 1,

    /** Number of conversations per page. */
    val size: Int = 50
)
