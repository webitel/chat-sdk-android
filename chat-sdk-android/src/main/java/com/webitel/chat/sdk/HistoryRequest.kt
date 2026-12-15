package com.webitel.chat.sdk


/**
 * Request parameters used to load a portion of dialog history.
 */
data class HistoryRequest(
    /** Maximum number of items to return. */
    val limit: Int = 50,

    /** Optional cursor used to continue history navigation. */
    val cursor: HistoryCursor? = null,

    /**
     * Optional filter by flow-schema conversation ([Message.conversationId]).
     *
     * When set, only messages of that conversation are returned. An empty value
     * means no filter. Pass the same value in every page request, since cursors
     * do not carry it.
     */
    val conversationId: String? = null,
)

/**
 * Cursor pointing to a specific message in history.
 * Used to load messages before or after the referenced item.
 */
data class HistoryCursor(
    /** Identifier of the reference message. */
    val messageId: String,

    /** Direction in which history should be loaded. */
    val direction: MoveDirection = MoveDirection.OLDER
)

/**
 * Direction used when navigating message history.
 */
enum class MoveDirection {

    /** Load messages that are older than the cursor. */
    OLDER,

    /** Load messages that are newer than the cursor. */
    NEWER,

    /**
     * Load messages around the cursor (both older and newer).
     * Useful for jumping to a specific message, e.g. a message search result.
     */
    AROUND
}