package com.webitel.chat.sdk


/**
 * Base interface for all chat-related events emitted by the SDK.
 *
 * All events are scoped to a dialog via [dialogId].
 *
 * Clients usually subscribe once (e.g. on ChatClient)
 * and route events to UI or local storage.
 *
 * Example:
 * ```
 * chatClient.addEventListener { event ->
 *     when (event) {
 *         is MessageEvent -> handleMessageEvent(event)
 *         is ParticipantEvent -> handleParticipantEvent(event)
 *         is StateEvent -> handleStateEvent(event)
 *     }
 * }
 * ```
 */
sealed interface ChatEvent {
    val dialogId: String
}


/**
 * Events related to messages lifecycle.
 *
 * Covers receiving new messages as well as updates to existing ones.
 */
sealed class MessageEvent : ChatEvent {

    /**
     * Emitted when the SDK receives a message from the server.
     *
     * This includes:
     * - real-time incoming messages
     * - messages sent by the current user (after server confirmation)
     * - replayed messages after reconnect
     *
     * Example usage:
     * ```
     * when (event) {
     *     is MessageEvent.Received -> {
     *         messagesAdapter.add(event.message)
     *         updateLastMessage(event.dialogId, event.message)
     *     }
     * }
     * ```
     */
    data class Received(
        override val dialogId: String,
        val message: Message,
    ) : MessageEvent()

    /**
     * Emitted when an existing message was edited.
     *
     * Clients should update message content locally
     * without creating a new message item.
     *
     * Example usage:
     * ```
     * when (event) {
     *     is MessageEvent.Edited -> {
     *         messagesAdapter.updateText(
     *             messageId = event.messageId,
     *             message = event.message
     *         )
     *     }
     * }
     * ```
     */
    data class Edited(
        override val dialogId: String,
        val message: Message
    ) : MessageEvent()

    /**
     * Emitted when a message was deleted.
     *
     * Carries the deleted message identifier, who deleted it and when.
     * Deleted messages stay in the history (see [Message.deletion]), so
     * clients typically mark the local message as deleted, e.g. show
     * a "Message deleted" placeholder.
     *
     * Example usage:
     * ```
     * when (event) {
     *     is MessageEvent.Deleted -> {
     *         messagesAdapter.update(event.messageId) {
     *             it.copy(deletion = event.deletion)
     *         }
     *     }
     * }
     * ```
     */
    data class Deleted(
        override val dialogId: String,
        val messageId: String,
        val deletion: MessageDeletion,
    ) : MessageEvent()

    /**
     * Emitted when the aggregated reactions on a message changed.
     *
     * Carries the full current reaction list for the message
     * (not a delta) — clients should replace their local list wholesale.
     *
     * Example usage:
     * ```
     * when (event) {
     *     is MessageEvent.ReactionsChanged -> {
     *         messagesAdapter.updateReactions(
     *             messageId = event.messageId,
     *             reactions = event.reactions
     *         )
     *     }
     * }
     * ```
     */
    data class ReactionsChanged(
        override val dialogId: String,
        val messageId: String,
        val reactions: List<MessageReaction>,
    ) : MessageEvent()

    /**
     * Emitted when a keyboard button of a message was pressed
     * (by the current user on any device, or by another participant).
     *
     * [selection] has the same shape as [ChatKeyboard.Buttons.selection] /
     * [ChatKeyboard.ListMenu.selection] returned in the history.
     * [Dialog.lastMessage] is updated automatically; apply the selection
     * to locally stored messages with [Message.withKeyboardSelection].
     *
     * Example usage:
     * ```
     * when (event) {
     *     is MessageEvent.KeyboardSelected -> {
     *         messagesAdapter.update(event.messageId) {
     *             it.withKeyboardSelection(event.selection)
     *         }
     *     }
     * }
     * ```
     */
    data class KeyboardSelected(
        override val dialogId: String,
        val messageId: String,
        val selection: ChatKeyboardReaction,
    ) : MessageEvent()
}


/**
 * Events related to dialog lifecycle.
 */
sealed class DialogEvent : ChatEvent {

    /**
     * Emitted when a new dialog is created.
     *
     * This can happen when:
     * - the current user sends the first message to a contact
     * - the server creates a dialog automatically
     * - a dialog is assigned by an operator/bot
     *
     * Clients should:
     * - add the dialog to the dialogs list
     * - optionally open it if it was created from the current screen
     */
    data class Created(
        override val dialogId: String,
        val dialog: Dialog
    ) : DialogEvent()

    /**
     * Emitted after the SDK recovers changes missed while
     * the realtime connection was temporarily unavailable.
     *
     * Dispatched once per changed dialog after a reconnect.
     * Dialogs created while offline are announced with [Created] first.
     *
     * Example usage:
     * ```
     * when (event) {
     *     is DialogEvent.Synchronized -> {
     *         messagesAdapter.upsert(event.changes.messages)
     *         event.changes.deletedMessages.forEach { (id, deletion) ->
     *             messagesAdapter.update(id) { it.copy(deletion = deletion) }
     *         }
     *     }
     * }
     * ```
     */
    data class Synchronized(
        override val dialogId: String,
        val changes: DialogSyncChanges
    ) : DialogEvent()
}


/**
 * Delivery/read receipts of dialog participants.
 *
 * Receipts are cumulative horizons: `Read(upToSequence = 108)` means every
 * message with `Message.sequence <= 108` is read by [Read.member].
 *
 * The SDK advances [Dialog.participantStates] first and dispatches the event
 * only when the horizon actually moved forward.
 */
sealed class ReceiptEvent : ChatEvent {

    data class Delivered(
        override val dialogId: String,
        val member: Participant,
        val upToSequence: Long
    ) : ReceiptEvent()

    /**
     * [unreadCount] is the current user's unread count after the receipt;
     * present only when [member] is the current user, `null` otherwise.
     */
    data class Read(
        override val dialogId: String,
        val member: Participant,
        val upToSequence: Long,
        val unreadCount: Int?
    ) : ReceiptEvent()

    /**
     * A message could not be delivered to a member (e.g. the external channel rejected it).
     *
     * Unlike other receipts it refers to a single message ([DeliveryException.messageId]),
     * not a horizon. A repeated failure for the same member replaces the previous one.
     * If the failed message is [Dialog.lastMessage], its [Message.deliveryExceptions]
     * are updated before the event is dispatched.
     */
    data class DeliveryFailed(
        override val dialogId: String,
        val exception: DeliveryException
    ) : ReceiptEvent()
}


/**
 * Events describing transient dialog state.
 *
 * These events usually should NOT be persisted.
 */
sealed class ActivityEvent : ChatEvent {

    /**
     * Emitted when a participant is typing.
     *
     * Typically used to show a typing indicator in UI.
     *
     * Example usage:
     * ```
     * when (event) {
     *     is StateEvent.Typing -> {
     *         typingIndicator.show(event.member)
     *     }
     * }
     * ```
     */
    data class Typing(
        override val dialogId: String,
        val member: Participant,
        val previewText: String? = null,
        val timeoutMs: Long? = null,
    ) : ActivityEvent()


//    data class recordingVideo(
//        override val dialogId: String,
//        val member: Participant,
//        val timeoutMs: Long? = null,
//    ) : ActivityEvent()
//
//
//    data class recordingAudio(
//        override val dialogId: String,
//        val member: Participant,
//        val timeoutMs: Long? = null,
//    ) : ActivityEvent()
}