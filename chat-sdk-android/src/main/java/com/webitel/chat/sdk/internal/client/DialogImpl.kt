package com.webitel.chat.sdk.internal.client

import com.webitel.chat.sdk.Conversation
import com.webitel.chat.sdk.ConversationRequest
import com.webitel.chat.sdk.Page
import com.webitel.chat.sdk.Cancellable
import com.webitel.chat.sdk.ChatKeyboardReaction
import com.webitel.chat.sdk.ChatEventListener
import com.webitel.chat.sdk.Dialog
import com.webitel.chat.sdk.DialogType
import com.webitel.chat.sdk.EditMessageResult
import com.webitel.chat.sdk.ForwardMessagesResult
import com.webitel.chat.sdk.HistoryRequest
import com.webitel.chat.sdk.HistorySlice
import com.webitel.chat.sdk.MemberChange
import com.webitel.chat.sdk.MemberChangeAction
import com.webitel.chat.sdk.Message
import com.webitel.chat.sdk.MessageAction
import com.webitel.chat.sdk.MessageDeletionResult
import com.webitel.chat.sdk.MessageOptions
import com.webitel.chat.sdk.MessageSearchRequest
import com.webitel.chat.sdk.MessageSearchSlice
import com.webitel.chat.sdk.MessageTarget
import com.webitel.chat.sdk.Participant
import com.webitel.chat.sdk.ParticipantState
import com.webitel.chat.sdk.ReactionResult
import com.webitel.chat.sdk.TypingRequest
import com.webitel.chat.sdk.withKeyboardSelection
import com.webitel.chat.sdk.internal.extensions.toDomain
import com.webitel.chat.sdk.internal.transport.dto.DeletedMessageDto
import com.webitel.chat.sdk.internal.transport.dto.DeliveryFailureDto
import com.webitel.chat.sdk.internal.transport.dto.DialogDto
import com.webitel.chat.sdk.internal.transport.dto.MessageDto
import com.webitel.chat.sdk.internal.transport.dto.MessageReactionDto
import com.webitel.chat.sdk.internal.transport.dto.ParticipantDto
import com.webitel.chat.sdk.internal.transport.dto.ReadPosition
import com.webitel.chat.sdk.internal.transport.dto.ReceiptKind

internal class DialogImpl(
    private val client: ChatClientImpl,
    private val hub: RealtimeHub,
    override val id: String,
    override val type: DialogType,
    members: List<Participant>,
    snapshot: DialogDto
) : Dialog {

    /**
     * Mutated from the sync thread and API callbacks, read from any thread.
     * Access only under [lock].
     */
    private val lock = Any()
    private var snapshot: DialogDto = snapshot
    private var currentMembers: List<Participant> = members
    private var states: List<ParticipantState> =
        snapshot.readStates.mapNotNull { it.toDomain(members) }
    private var unread: Int = snapshot.unreadCount ?: 0

    override val subject: String
        get() = synchronized(lock) { snapshot.subject }

    override val members: List<Participant>
        get() = synchronized(lock) { currentMembers }

    override val lastMessage: Message?
        get() = synchronized(lock) { snapshot.lastMessage }
            ?.toDomain(client.currentUserId)

    override val unreadCount: Int
        get() = synchronized(lock) { unread }

    override val participantStates: List<ParticipantState>
        get() = synchronized(lock) { states }


    override fun sendMessage(
        options: MessageOptions,
        onComplete: (Result<String>) -> Unit
    ): Cancellable {
        return client.sendMessage(MessageTarget.Dialog(id), options, onComplete)
    }


    override fun sendAction(
        messageId: String,
        action: MessageAction,
        onComplete: (Result<Unit>) -> Unit
    ) {
        client.sendAction(messageId, action, onComplete)
    }


    override fun sendTyping(
        request: TypingRequest,
        onComplete: (Result<Unit>) -> Unit
    ) {
        client.sendTyping(id, request, onComplete)
    }


    override fun markAsRead(
        sequence: Long,
        onComplete: (Result<Unit>) -> Unit
    ) {
        client.markAsRead(id, ReadPosition.Sequence(sequence), onComplete)
    }


    override fun markAsRead(
        messageId: String,
        onComplete: (Result<Unit>) -> Unit
    ) {
        client.markAsRead(id, ReadPosition.MessageId(messageId), onComplete)
    }


    override fun setReaction(
        messageId: String,
        emoji: String,
        sendId: String?,
        onComplete: (Result<ReactionResult>) -> Unit
    ) {
        client.setReaction(messageId, emoji, sendId, onComplete)
    }


    override fun deleteMessages(
        ids: List<String>,
        onComplete: (Result<MessageDeletionResult>) -> Unit
    ) {
        client.deleteMessages(ids, onComplete)
    }


    override fun forwardMessages(
        ids: List<String>,
        sendId: String,
        onComplete: (Result<ForwardMessagesResult>) -> Unit
    ) {
        client.forwardMessages(ids, MessageTarget.Dialog(id), sendId, onComplete)
    }


    override fun editMessage(
        messageId: String,
        text: String,
        onComplete: (Result<EditMessageResult>) -> Unit
    ) {
        client.editMessage(messageId, text, onComplete)
    }


    override fun getHistory(
        request: HistoryRequest,
        onComplete: (Result<HistorySlice<Message>>) -> Unit
    ) {
        client.getHistory(id, request, onComplete)
    }


    override fun getConversations(
        request: ConversationRequest,
        onComplete: (Result<Page<Conversation>>) -> Unit
    ) {
        client.getConversations(id, request, onComplete)
    }


    override fun searchMessages(
        request: MessageSearchRequest,
        onComplete: (Result<MessageSearchSlice>) -> Unit
    ) {
        client.searchMessages(request, id, onComplete)
    }


    override fun addListener(listener: ChatEventListener) {
        hub.addDialogListener(id, listener)
    }


    override fun removeListener(listener: ChatEventListener) {
        hub.removeDialogListener(id, listener)
    }


    internal fun update(info: DialogDto) {
        val members = info.members.map { it.toDomain() }
        val readStates = info.readStates.mapNotNull { it.toDomain(members) }

        synchronized(lock) {
            snapshot = info
            currentMembers = members
            states = merge(states, readStates)
            info.unreadCount?.let { unread = it }
        }
    }


    /**
     * Advances the participant's receipt horizon and, when provided,
     * the current user's unread count.
     *
     * A duplicate read receipt still updates the unread count; a stale one is ignored.
     *
     * @return `true` if the horizon moved forward, `false` for stale or duplicate receipts.
     */
    internal fun applyReceipt(
        member: Participant,
        kind: ReceiptKind,
        upToSequence: Long,
        unreadCount: Int?
    ): Boolean = synchronized(lock) {
        val current = states.firstOrNull { it.member.id == member.id }
            ?: ParticipantState(member, deliveredUpToSequence = 0, readUpToSequence = 0)

        val updated = when (kind) {
            ReceiptKind.DELIVERED -> {
                if (upToSequence <= current.deliveredUpToSequence) return false
                current.copy(member = member, deliveredUpToSequence = upToSequence)
            }

            ReceiptKind.READ -> {
                if (upToSequence < current.readUpToSequence) return false

                // A repeated horizon still carries the server's current count: corrects local drift
                unreadCount?.let { unread = it }

                if (upToSequence == current.readUpToSequence) return false
                current.copy(member = member, readUpToSequence = upToSequence)
            }
        }

        states = states.filterNot { it.member.id == member.id } + updated
        true
    }


    /**
     * Merges recovered horizons without moving any of them backwards.
     *
     * @return Resulting states of the participants present in [incoming].
     */
    internal fun mergeParticipantStates(
        incoming: List<ParticipantState>
    ): List<ParticipantState> = synchronized(lock) {
        states = merge(states, incoming)

        val ids = incoming.map { it.member.id }.toSet()
        states.filter { it.member.id in ids }
    }


    internal fun applyMemberChanges(changes: List<MemberChange>) {
        synchronized(lock) {
            val members = currentMembers.toMutableList()

            for (change in changes) {
                val index = members.indexOfFirst { it.id == change.member.id }

                when (change.action) {
                    MemberChangeAction.Added ->
                        if (index >= 0) members[index] = change.member
                        else members += change.member

                    MemberChangeAction.Removed ->
                        if (index >= 0) members.removeAt(index)

                    is MemberChangeAction.Unknown -> continue
                }
            }

            currentMembers = members
        }
    }


    internal fun applyUnreadCount(unreadCount: Int) {
        synchronized(lock) { unread = unreadCount }
    }


    /**
     * Sets the last message unless it is older than the current one, and updates the unread count.
     *
     * Uses [unreadCount] from the server when present; otherwise counts an incoming
     * message newer than the current user's read horizon. A repeated or older message
     * (e.g. a replayed event) is not counted.
     */
    internal fun applyMessage(message: MessageDto, unreadCount: Int?, currentUserId: String?) {
        synchronized(lock) {
            val last = snapshot.lastMessage
            val isRepeated = last?.id == message.id
            val isOlder = last != null && !isRepeated && isNewer(last, message)

            if (!isOlder) {
                snapshot = snapshot.copy(lastMessage = message)
            }

            if (unreadCount != null) {
                unread = unreadCount
                return
            }

            val isOutgoing = message.from.toDomain().contact.id.sub == currentUserId
            if (isOutgoing || isRepeated || isOlder) return

            val readHorizon = states
                .firstOrNull { it.member.contact.id.sub == currentUserId }
                ?.readUpToSequence ?: 0

            val sequence = message.sequence
            if (sequence != null && sequence <= readHorizon) return

            unread += 1
        }
    }


    internal fun applyReactions(messageId: String, reactions: List<MessageReactionDto>) {
        synchronized(lock) {
            val last = snapshot.lastMessage ?: return
            if (last.id != messageId) return

            snapshot = snapshot.copy(
                lastMessage = last.copy(reactions = reactions)
            )
        }
    }


    /** Adds or replaces the member's failure on the last message, if it is the failed one. */
    internal fun applyDeliveryFailure(messageId: String, failure: DeliveryFailureDto) {
        synchronized(lock) {
            val last = snapshot.lastMessage ?: return
            if (last.id != messageId) return

            val failures = last.failures.filterNot { it.member.id == failure.member.id } + failure
            snapshot = snapshot.copy(
                lastMessage = last.copy(failures = failures)
            )
        }
    }


    internal fun applyKeyboardSelection(messageId: String, selection: ChatKeyboardReaction) {
        synchronized(lock) {
            val last = snapshot.lastMessage ?: return
            if (last.id != messageId) return

            snapshot = snapshot.copy(
                lastMessage = last.copy(content = last.content.withKeyboardSelection(selection))
            )
        }
    }


    internal fun applyDeletion(messageId: String, deletedBy: ParticipantDto, deletedAt: Long) {
        synchronized(lock) {
            val last = snapshot.lastMessage ?: return
            if (last.id != messageId) return

            snapshot = snapshot.copy(
                lastMessage = last.markedDeleted(deletedBy, deletedAt)
            )
        }
    }


    /**
     * @param deletedMessages Deleted messages keyed by message id.
     */
    internal fun applySync(
        lastMessage: MessageDto?,
        deletedMessages: Map<String, DeletedMessageDto>,
        unreadCount: Int?
    ) {
        synchronized(lock) {
            unreadCount?.let { unread = it }

            // Kept in place and marked, as on `MessageEvent.Deleted`. An older
            // top message (the previous active one) does not replace it below
            val current = snapshot.lastMessage?.markedDeletedIn(deletedMessages)
            snapshot = snapshot.copy(lastMessage = current)

            if (lastMessage == null) return
            if (current != null && isNewer(current, lastMessage)) return

            // The top message may itself be listed as deleted without the flag set
            snapshot = snapshot.copy(lastMessage = lastMessage.markedDeletedIn(deletedMessages))
        }
    }


    private fun MessageDto.markedDeleted(deletedBy: ParticipantDto, deletedAt: Long): MessageDto =
        copy(isDeleted = true, deletedBy = deletedBy, deletedAt = deletedAt)


    private fun MessageDto.markedDeletedIn(deletedMessages: Map<String, DeletedMessageDto>): MessageDto =
        deletedMessages[id]?.let { markedDeleted(it.deletedBy, it.deletedAt) } ?: this


    /** Compares by sequence when both have it, by creation time otherwise. */
    private fun isNewer(lhs: MessageDto, rhs: MessageDto): Boolean {
        val lhsSequence = lhs.sequence
        val rhsSequence = rhs.sequence

        if (lhsSequence != null && rhsSequence != null) {
            return lhsSequence > rhsSequence
        }

        return lhs.createdAt > rhs.createdAt
    }


    internal fun applyEdit(message: MessageDto): MessageDto {
        synchronized(lock) {
            val last = snapshot.lastMessage
            if (last?.id != message.id) return message

            var merged = message

            // Keep known failures when the edit payload omits them
            if (merged.failures.isEmpty()) {
                merged = merged.copy(failures = last.failures)
            }

            // An edit does not move the message out of its conversation
            if (merged.conversationId == null) {
                merged = merged.copy(conversationId = last.conversationId)
            }

            snapshot = snapshot.copy(lastMessage = merged)
            return merged
        }
    }


    private fun merge(
        current: List<ParticipantState>,
        incoming: List<ParticipantState>
    ): List<ParticipantState> {
        val result = current.toMutableList()

        for (item in incoming) {
            val index = result.indexOfFirst { it.member.id == item.member.id }

            if (index < 0) {
                result += item
                continue
            }

            val existing = result[index]
            result[index] = ParticipantState(
                member = item.member,
                deliveredUpToSequence = maxOf(existing.deliveredUpToSequence, item.deliveredUpToSequence),
                readUpToSequence = maxOf(existing.readUpToSequence, item.readUpToSequence)
            )
        }

        return result
    }
}
