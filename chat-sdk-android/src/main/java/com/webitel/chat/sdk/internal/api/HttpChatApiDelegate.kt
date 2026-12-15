package com.webitel.chat.sdk.internal.api

import com.webitel.chat.sdk.ConversationRequest
import com.webitel.chat.sdk.internal.transport.dto.ConversationDto
import com.webitel.chat.sdk.Cancellable
import com.webitel.chat.sdk.ChatError
import com.webitel.chat.sdk.ContactId
import com.webitel.chat.sdk.ContactRequest
import com.webitel.chat.sdk.DialogFilter
import com.webitel.chat.sdk.DialogRequest
import com.webitel.chat.sdk.DialogType
import com.webitel.chat.sdk.EditMessageResult
import com.webitel.chat.sdk.ForwardMessagesResult
import com.webitel.chat.sdk.HistoryCursor
import com.webitel.chat.sdk.HistoryRequest
import com.webitel.chat.sdk.HistorySlice
import com.webitel.chat.sdk.MessageAction
import com.webitel.chat.sdk.MessageDeletionResult
import com.webitel.chat.sdk.MessageOptions
import com.webitel.chat.sdk.MessageSearchCursor
import com.webitel.chat.sdk.MessageSearchRequest
import com.webitel.chat.sdk.MessageTarget
import com.webitel.chat.sdk.MoveDirection
import com.webitel.chat.sdk.Page
import com.webitel.chat.sdk.ReactionAction
import com.webitel.chat.sdk.ReactionResult
import com.webitel.chat.sdk.SendAttachment
import com.webitel.chat.sdk.SearchDirection
import com.webitel.chat.sdk.SendContent
import com.webitel.chat.sdk.SkippedMessage
import com.webitel.chat.sdk.SkippedMessageReason
import com.webitel.chat.sdk.TypingRequest
import com.webitel.chat.sdk.internal.client.ChatClientImpl.Companion.logger
import com.webitel.chat.sdk.internal.client.ClientContext
import com.webitel.chat.sdk.internal.client.CompositeCancellable
import com.webitel.chat.sdk.internal.client.ExecutionContext
import com.webitel.chat.sdk.internal.extensions.toChatError
import com.webitel.chat.sdk.internal.transport.dto.ContactDto
import com.webitel.chat.sdk.internal.transport.dto.DialogDto
import com.webitel.chat.sdk.internal.transport.dto.MessageDto
import com.webitel.chat.sdk.internal.transport.dto.MessageSearchResultDto
import com.webitel.chat.sdk.internal.transport.dto.ReadPosition
import com.webitel.chat.sdk.internal.transport.dto.UpdatesResponseDto
import com.webitel.chat.sdk.internal.transport.http.OkHttpCancellable
import com.webitel.chat.sdk.internal.transport.http.safeCall
import com.webitel.chat.sdk.internal.transport.parser.Parser
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException


internal class HttpChatApiDelegate(
    private val clientContext: ClientContext,
    private val execution: ExecutionContext,
    private val httpClient: OkHttpClient
): ChatApiDelegate {
    private val parser = Parser()

    private companion object {
        const val TAG = "HttpChatApiDelegate"
        const val DIALOGS_PATH = "api/v1/threads"
        const val CONTACTS_PATH = "api/v1/contacts"
        const val SEND_TEXT_PATH = "api/v1/messages/text"
        const val SEND_FILE_PATH = "api/v1/messages/document"
        const val SEND_CONTACT_PATH = "api/v1/messages/contact"
        const val SEND_LOCATION_PATH = "api/v1/messages/location"
        const val REGISTER_DEVICE_PATH = "api/v1/auth/devices"
        const val SEND_ACTION_PATH = "api/v1/messages/interactive"
        const val REACTIONS_PATH = "api/v1/messages"
        const val DELETE_MESSAGES_PATH = "api/v1/messages/delete"
        const val FORWARD_MESSAGES_PATH = "api/v1/messages/forward"
        const val SEARCH_MESSAGES_PATH = "api/v1/messages/search"
        const val UPDATES_PATH = "api/v1/updates"
        val JSON = "application/json".toMediaType()
    }


    override fun sendMessage(
        target: MessageTarget,
        options: MessageOptions,
        onComplete: (Result<String>) -> Unit
    ): Cancellable {
        val composite = CompositeCancellable()

        execution.api {
            if (composite.isCanceled()) return@api

            val (url, bodyJson) = buildRequest(target, options)
            val request = Request.Builder()
                .url(url)
                .post(bodyJson.toString()
                    .toRequestBody(JSON))
                .build()

            logger.debug(TAG, request.toString())
            logger.debug(TAG, bodyJson.toString())

            val call = httpClient.newCall(request)
            composite.add(OkHttpCancellable(call))
            try {
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (call.isCanceled()) return
                        logger.error(TAG,
                            "sendMessage: onFailure ${e.message.toString()}"
                        )
                        onComplete(Result.failure(ChatError.fromCode(
                            ChatError.UNKNOWN_CODE,e.message))
                        )
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use {
                            val result = parseSendMessageResponse(it)
                            onComplete(result)
                        }
                    }
                })
            } catch (e: Exception) {
                onComplete(Result.failure(ChatError.fromCode(
                    ChatError.UNKNOWN_CODE,e.message))
                )
            }

        }
        return composite
    }


    override fun getDialogs(
        request: DialogRequest,
        onComplete: (Result<Page<DialogDto>>) -> Unit
    ) {
        execution.api {
            val call = runCatching {
                val httpRequest = Request.Builder()
                    .url(buildDialogsUrl(request))
                    .get()
                    .build()

                logger.debug(TAG, "getDialogs: $httpRequest")

                httpClient.newCall(httpRequest)
            }.getOrElse { error ->
                onComplete(Result.failure(error.toChatError()))
                return@api
            }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    logger.error(TAG,
                        "getDialogs: onFailure ${e.message.toString()}"
                    )
                    onComplete(Result.failure(e.toChatError()))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        onComplete(parseDialogsResponse(res, request))
                    }
                }
            })
        }
    }


    override fun getOrCreateDialog(
        contactId: ContactId,
        onComplete: (Result<DialogDto>) -> Unit
    ) {
        execution.api {
            val call = runCatching {
                val json = buildCreateDialogJson(contactId)
                val httpRequest = Request.Builder()
                    .url(buildUrl(DIALOGS_PATH))
                    .post(json.toString().toRequestBody(JSON))
                    .build()

                logger.debug(TAG, "getOrCreateDialog: $httpRequest")
                logger.debug(TAG, "getOrCreateDialog payload: $json")

                httpClient.newCall(httpRequest)
            }.getOrElse { error ->
                onComplete(Result.failure(error.toChatError()))
                return@api
            }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    logger.error(TAG,
                        "getOrCreateDialog: onFailure ${e.message.toString()}"
                    )
                    onComplete(Result.failure(e.toChatError()))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        onComplete(parseCreateDialogResponse(res))
                    }
                }
            })
        }
    }


    override fun getContacts(
        request: ContactRequest,
        onComplete: (Result<Page<ContactDto>>) -> Unit
    ) {
        execution.api {
            val call = runCatching {
                val httpRequest = Request.Builder()
                    .url(buildContactsUrl(request))
                    .get()
                    .build()

                logger.debug(TAG, "getContacts: $httpRequest")
                httpClient.newCall(httpRequest)
            }.getOrElse { error ->
                onComplete(Result.failure(error.toChatError()))
                return@api
            }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    logger.error(TAG,
                        "getContacts: onFailure ${e.message.toString()}"
                    )
                    onComplete(Result.failure(e.toChatError()))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        onComplete(parseContactsResponse(res, request))
                    }
                }
            })
        }
    }


    override fun getHistory(
        dialogId: String,
        request: HistoryRequest,
        onComplete: (Result<HistorySlice<MessageDto>>) -> Unit
    ) {
        execution.api {
            val call = runCatching {
                val httpRequest = Request.Builder()
                    .url(buildHistoryUrl(dialogId,request))
                    .get()
                    .build()

                logger.debug(TAG, "getHistory: $httpRequest")

                httpClient.newCall(httpRequest)
            }.getOrElse { error ->
                onComplete(Result.failure(error.toChatError()))
                return@api
            }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    logger.error(TAG,
                        "getHistory: onFailure ${e.message.toString()}"
                    )
                    onComplete(Result.failure(e.toChatError()))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        onComplete(parseHistoryResponse(res, request))
                    }
                }
            })
        }
    }


    override fun getConversations(
        dialogId: String,
        request: ConversationRequest,
        onComplete: (Result<Page<ConversationDto>>) -> Unit
    ) {
        execution.api {
            val call = runCatching {
                val httpRequest = Request.Builder()
                    .url(buildConversationsUrl(dialogId, request))
                    .get()
                    .build()

                logger.debug(TAG, "getConversations: $httpRequest")
                httpClient.newCall(httpRequest)
            }.getOrElse { error ->
                onComplete(Result.failure(error.toChatError()))
                return@api
            }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    logger.error(TAG,
                        "getConversations: onFailure ${e.message.toString()}"
                    )
                    onComplete(Result.failure(e.toChatError()))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        onComplete(parseConversationsResponse(res, request))
                    }
                }
            })
        }
    }


    override fun searchMessages(
        dialogId: String?,
        request: MessageSearchRequest,
        onComplete: (Result<MessageSearchResultDto>) -> Unit
    ) {
        execution.api {
            val call = runCatching {
                val httpRequest = Request.Builder()
                    .url(buildSearchMessagesUrl(dialogId, request))
                    .get()
                    .build()

                logger.debug(TAG, "searchMessages: $httpRequest")

                httpClient.newCall(httpRequest)
            }.getOrElse { error ->
                onComplete(Result.failure(error.toChatError()))
                return@api
            }

            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    logger.error(TAG,
                        "searchMessages: onFailure ${e.message.toString()}"
                    )
                    onComplete(Result.failure(e.toChatError()))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        onComplete(parseSearchMessagesResponse(res))
                    }
                }
            })
        }
    }


    override fun registerDevice(
        pushToken: String,
        onComplete: (Result<Unit>) -> Unit
    ) {
        execution.api {
            onComplete(registerDevice(pushToken))
        }
    }


    override fun sendAction(
        messageId: String,
        action: MessageAction,
        onComplete: (Result<Unit>) -> Unit
    ) {
        execution.api {
            onComplete(sendAction(messageId,action))
        }
    }


    private fun sendAction(
        messageId: String,
        action: MessageAction
    ): Result<Unit> {
        return safeCall(logger, TAG) {
            val json = buildActionJson(action)
            val request = Request.Builder()
                .url(buildUrl(SEND_ACTION_PATH, messageId, "callback"))
                .post(json.toString().toRequestBody(JSON))
                .build()

            logger.debug(TAG, "sendAction request: $request")
            logger.debug(TAG, "sendAction payload: $json")

            httpClient.newCall(request).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    logger.error(TAG, "sendAction failed: ${response.code} $bodyString")
                    throw ChatError.fromCode(response.code, bodyString)
                }

                logger.debug(TAG, "sendAction success: $bodyString")
            }
        }
    }


    override fun sendTyping(
        dialogId: String,
        request: TypingRequest,
        onComplete: (Result<Unit>) -> Unit
    ) {
        execution.api {
            onComplete(sendTyping(dialogId, request))
        }
    }


    private fun sendTyping(
        dialogId: String,
        request: TypingRequest
    ): Result<Unit> {
        return safeCall(logger, TAG) {
            val json = buildTypingJson(request)
            val httpRequest = Request.Builder()
                .url(buildUrl(DIALOGS_PATH, dialogId, "typing"))
                .post(json.toString().toRequestBody(JSON))
                .build()

            logger.debug(TAG, "sendTyping request: $httpRequest")
            logger.debug(TAG, "sendTyping payload: $json")

            httpClient.newCall(httpRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    logger.error(TAG, "sendTyping failed: ${response.code} $bodyString")
                    throw ChatError.fromCode(response.code, bodyString)
                }

                logger.debug(TAG, "sendTyping success: $bodyString")
            }
        }
    }


    private fun buildTypingJson(request: TypingRequest): JSONObject {
        return JSONObject().apply {
            request.previewText?.let { put("preview_text", it) }
            request.timeoutMs?.let { put("timeout_ms", it) }
        }
    }


    override fun markAsRead(
        dialogId: String,
        position: ReadPosition,
        onComplete: (Result<Unit>) -> Unit
    ) {
        execution.api {
            onComplete(markAsRead(dialogId, position))
        }
    }


    private fun markAsRead(
        dialogId: String,
        position: ReadPosition
    ): Result<Unit> {
        return safeCall(logger, TAG) {
            val json = buildMarkAsReadJson(position)
            val httpRequest = Request.Builder()
                .url(buildUrl(DIALOGS_PATH, dialogId, "read"))
                .post(json.toString().toRequestBody(JSON))
                .build()

            logger.debug(TAG, "markAsRead request: $httpRequest")
            logger.debug(TAG, "markAsRead payload: $json")

            httpClient.newCall(httpRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    logger.error(TAG, "markAsRead failed: ${response.code} $bodyString")
                    throw ChatError.fromCode(response.code, bodyString)
                }

                logger.debug(TAG, "markAsRead success: $bodyString")
            }
        }
    }


    /** Exactly one of `id` or `up_to_seq` is sent; the server treats them equally. */
    private fun buildMarkAsReadJson(position: ReadPosition): JSONObject {
        return JSONObject().apply {
            when (position) {
                is ReadPosition.Sequence -> put("up_to_seq", position.sequence.toString())
                is ReadPosition.MessageId -> put("id", position.messageId)
            }
        }
    }


    override fun getUpdates(
        cursor: String,
        onComplete: (Result<UpdatesResponseDto>) -> Unit
    ) {
        execution.api {
            onComplete(getUpdates(cursor))
        }
    }


    private fun getUpdates(cursor: String): Result<UpdatesResponseDto> {
        return safeCall(logger, TAG) {
            val json = JSONObject().put("cursor", cursor)
            val httpRequest = Request.Builder()
                .url(buildUrl(UPDATES_PATH))
                .post(json.toString().toRequestBody(JSON))
                .build()

            logger.debug(TAG, "getUpdates request: $httpRequest")
            logger.debug(TAG, "getUpdates payload: $json")

            httpClient.newCall(httpRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    logger.error(TAG, "getUpdates failed: ${response.code} $bodyString")
                    throw ChatError.fromCode(response.code, bodyString)
                }

                logger.debug(TAG, "getUpdates success: $bodyString")
                parser.parseUpdatesResponse(JSONObject(bodyString))
            }
        }
    }


    override fun setReaction(
        messageId: String,
        emoji: String,
        sendId: String?,
        onComplete: (Result<ReactionResult>) -> Unit
    ) {
        execution.api {
            onComplete(setReaction(messageId, emoji, sendId))
        }
    }


    private fun setReaction(
        messageId: String,
        emoji: String,
        sendId: String?
    ): Result<ReactionResult> {
        return safeCall(logger, TAG) {
            val json = buildReactionJson(emoji, sendId)
            val httpRequest = Request.Builder()
                .url(buildUrl(REACTIONS_PATH, messageId, "reaction"))
                .post(json.toString().toRequestBody(JSON))
                .build()

            logger.debug(TAG, "setReaction request: $httpRequest")
            logger.debug(TAG, "setReaction payload: $json")

            httpClient.newCall(httpRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    logger.error(TAG, "setReaction failed: ${response.code} $bodyString")
                    throw ChatError.fromCode(response.code, bodyString)
                }

                logger.debug(TAG, "setReaction success: $bodyString")
                parseReactionResult(bodyString)
            }
        }
    }


    private fun buildReactionJson(emoji: String, sendId: String?): JSONObject {
        return JSONObject().apply {
            put("emoji", emoji)
            sendId?.let { put("send_id", it) }
        }
    }


    private fun parseReactionResult(bodyString: String): ReactionResult {
        val json = JSONObject(bodyString)

        val action = ReactionAction.from(json.optString("action"))
        val emoji = json.optString("emoji").takeIf { it.isNotEmpty() }
        val reactedAt = json.optLong("reacted_at")
            .takeIf { json.has("reacted_at") }

        return ReactionResult(
            action = action,
            emoji = emoji,
            reactedAt = reactedAt
        )
    }


    override fun deleteMessages(
        ids: List<String>,
        onComplete: (Result<MessageDeletionResult>) -> Unit
    ) {
        execution.api {
            onComplete(deleteMessages(ids))
        }
    }


    override fun forwardMessages(
        ids: List<String>,
        target: MessageTarget,
        sendId: String,
        onComplete: (Result<ForwardMessagesResult>) -> Unit
    ) {
        execution.api {
            onComplete(forwardMessages(ids, target, sendId))
        }
    }


    private fun forwardMessages(
        ids: List<String>,
        target: MessageTarget,
        sendId: String
    ): Result<ForwardMessagesResult> {
        return safeCall(logger, TAG) {
            val json = buildForwardMessagesJson(ids, target, sendId)
            val httpRequest = Request.Builder()
                .url(buildUrl(FORWARD_MESSAGES_PATH))
                .post(json.toString().toRequestBody(JSON))
                .build()

            logger.debug(TAG, "forwardMessages request: $httpRequest")
            logger.debug(TAG, "forwardMessages payload: $json")

            httpClient.newCall(httpRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    logger.error(TAG, "forwardMessages failed: ${response.code} $bodyString")
                    throw ChatError.fromCode(response.code, bodyString)
                }

                logger.debug(TAG, "forwardMessages success: $bodyString")
                parseForwardMessagesResult(bodyString)
            }
        }
    }


    private fun buildForwardMessagesJson(
        ids: List<String>,
        target: MessageTarget,
        sendId: String
    ): JSONObject {
        return JSONObject().apply {
            put("message_ids", JSONArray(ids))
            put("send_id", sendId)
            put("to", buildTargetJson(target))
        }
    }


    private fun parseForwardMessagesResult(bodyString: String): ForwardMessagesResult {
        val json = JSONObject(bodyString)

        return ForwardMessagesResult(
            ids = parseStringArray(json.optJSONArray("ids")),
            skipped = parseSkippedArray(json.optJSONArray("skipped")),
            threadId = json.optString("thread_id")
        )
    }


    override fun editMessage(
        messageId: String,
        text: String,
        onComplete: (Result<EditMessageResult>) -> Unit
    ) {
        execution.api {
            onComplete(editMessage(messageId, text))
        }
    }


    private fun editMessage(messageId: String, text: String): Result<EditMessageResult> {
        return safeCall(logger, TAG) {
            val json = buildEditMessageJson(text)
            val httpRequest = Request.Builder()
                .url(buildUrl(REACTIONS_PATH, messageId))
                .patch(json.toString().toRequestBody(JSON))
                .build()

            logger.debug(TAG, "editMessage request: $httpRequest")
            logger.debug(TAG, "editMessage payload: $json")

            httpClient.newCall(httpRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    logger.error(TAG, "editMessage failed: ${response.code} $bodyString")
                    throw ChatError.fromCode(response.code, bodyString)
                }

                logger.debug(TAG, "editMessage success: $bodyString")
                parseEditMessageResult(bodyString)
            }
        }
    }


    private fun buildEditMessageJson(text: String): JSONObject {
        return JSONObject().apply {
            put("body", text)
        }
    }


    private fun parseEditMessageResult(bodyString: String): EditMessageResult {
        val json = JSONObject(bodyString)

        return EditMessageResult(
            messageId = json.optString("id"),
            editedAt = json.optLong("edited_at")
        )
    }


    private fun deleteMessages(ids: List<String>): Result<MessageDeletionResult> {
        return safeCall(logger, TAG) {
            val json = buildDeleteMessagesJson(ids)
            val httpRequest = Request.Builder()
                .url(buildUrl(DELETE_MESSAGES_PATH))
                .post(json.toString().toRequestBody(JSON))
                .build()

            logger.debug(TAG, "deleteMessages request: $httpRequest")
            logger.debug(TAG, "deleteMessages payload: $json")

            httpClient.newCall(httpRequest).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    logger.error(TAG, "deleteMessages failed: ${response.code} $bodyString")
                    throw ChatError.fromCode(response.code, bodyString)
                }

                logger.debug(TAG, "deleteMessages success: $bodyString")
                parseDeletionResult(bodyString)
            }
        }
    }


    private fun buildDeleteMessagesJson(ids: List<String>): JSONObject {
        return JSONObject().apply {
            put("ids", JSONArray(ids))
        }
    }


    private fun parseDeletionResult(bodyString: String): MessageDeletionResult {
        val json = JSONObject(bodyString)

        val deletedAt = json.optLong("deleted_at")
            .takeIf { json.has("deleted_at") }

        val deletedIds = parseStringArray(json.optJSONArray("deleted_ids"))
        val skipped = parseSkippedArray(json.optJSONArray("skipped"))

        return MessageDeletionResult(
            deletedAt = deletedAt,
            deletedIds = deletedIds,
            skipped = skipped
        )
    }


    private fun parseStringArray(array: JSONArray?): List<String> =
        buildList {
            if (array == null) return@buildList

            for (i in 0 until array.length()) {
                val value = array.optString(i)
                if (value.isNotEmpty()) add(value)
            }
        }


    private fun parseSkippedArray(array: JSONArray?): List<SkippedMessage> =
        buildList {
            if (array == null) return@buildList

            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                if (id.isNullOrEmpty()) continue

                add(
                    SkippedMessage(
                        id = id,
                        reason = SkippedMessageReason.from(obj.optString("reason"))
                    )
                )
            }
        }


    private fun registerDevice(pushToken: String): Result<Unit> {
        return safeCall(logger, TAG) {
            val json = JSONObject().apply {
                put("fcm", pushToken)
            }

            val body = json.toString()
                .toRequestBody(JSON)

            val httpRequest = Request.Builder()
                .url(buildUrl(REGISTER_DEVICE_PATH))
                .post(body)
                .build()
            logger.debug(TAG, "registerDevice: $httpRequest")
            logger.debug(TAG, "registerDevice: $json")

            httpClient.newCall(httpRequest).execute().use { response ->
                val bodyString = response.body?.string()

                if (!response.isSuccessful) {
                    logger.error(TAG,
                        "registerDevice: ${response.code} $bodyString"
                    )
                    throw ChatError.Companion.fromCode(
                        response.code, bodyString
                    )
                }

                logger.debug(TAG, "registerDevice: success - $bodyString")

                return@safeCall
            }
        }
    }


    private fun buildConversationsUrl(
        dialogId: String,
        request: ConversationRequest
    ): HttpUrl =
        buildUrl(DIALOGS_PATH, dialogId, "conversations")
            .newBuilder()
            .addQueryParameter("page", request.page.toString())
            .addQueryParameter("size", request.size.toString())
            .build()


    private fun parseConversationsResponse(
        res: Response,
        request: ConversationRequest
    ): Result<Page<ConversationDto>> {
        val bodyString = res.body?.string()
        logger.debug(TAG, "parseConversationsResponse: $bodyString")

        if (!res.isSuccessful) {
            logger.error(
                TAG,
                "parseConversationsResponse: Code=${res.code} $bodyString"
            )
            return Result.failure(
                ChatError.fromCode(res.code, bodyString)
            )
        }

        if (bodyString.isNullOrEmpty()) {
            logger.error(
                TAG,
                "parseConversationsResponse: Empty response body. Code=${res.code}"
            )
            return Result.failure(
                ChatError.fromCode(ChatError.UNKNOWN_CODE,
                    "Empty response body")
            )
        }

        return runCatching {
            parser.parseConversationsPage(JSONObject(bodyString), request.page)
        }.fold(
            onSuccess = { Result.success(it) },
            onFailure = { Result.failure(it.toChatError()) }
        )
    }


    private fun buildContactsUrl(request: ContactRequest): HttpUrl =
        HttpUrl.Builder()
            .scheme(clientContext.scheme)
            .host(clientContext.host)
            .addPathSegments(CONTACTS_PATH)
            .addQueryParameter("page", request.page.toString())
            .addQueryParameter("size", request.size.toString())
            .apply {
                if (clientContext.port > 0)
                    port(clientContext.port)
            }
            .build()


    private fun buildDialogsUrl(request: DialogRequest): HttpUrl {
        return HttpUrl.Builder()
            .scheme(clientContext.scheme)
            .host(clientContext.host)
            .apply {
                if (clientContext.port > 0) {
                    port(clientContext.port)
                }
            }
            .addPathSegments(DIALOGS_PATH)
            .addQueryParameter("page", request.page.toString())
            .addQueryParameter("size", request.size.toString())
            .apply {
                addFields()
                request.filter?.let { addFilter(it) }
            }
            .build()
    }


    private fun HttpUrl.Builder.addFields() {
        listOf(
            "members",
            "id",
            "subject",
            "kind",
            "last_msg",
            "read_states"
        ).forEach {
            addQueryParameter("fields", it)
        }
    }


    private fun HttpUrl.Builder.addFilter(filter: DialogFilter) {
        filter.query?.let {
            addQueryParameter("q", it)
        }

        addArray("ids", filter.ids)

        val types = filter.types
            ?.mapNotNull { it.toApiKind() }
            ?.map { it.toString() }

        addArray("types", types)
    }


    private fun HttpUrl.Builder.addArray(
        name: String,
        values: List<String>?
    ) {
        values?.forEach {
            addQueryParameter(name, it)
        }
    }


    private fun DialogType.toApiKind(): Int? = when (this) {
        DialogType.DIRECT -> 1
        DialogType.GROUP -> 2
        DialogType.CHANNEL -> 3
        DialogType.UNKNOWN -> null
    }


    /**
     * @param segments Appended as single encoded segments: ids with
     * `/` or `..` cannot change the target endpoint.
     */
    private fun buildUrl(path: String, vararg segments: String): HttpUrl =
        HttpUrl.Builder()
            .scheme(clientContext.scheme)
            .host(clientContext.host)
            .apply {
                if (clientContext.port > 0)
                    port(clientContext.port)
            }
            .addPathSegments(path)
            .apply { segments.forEach(::addPathSegment) }
            .build()


    private fun buildActionJson(action: MessageAction): JSONObject {
        return JSONObject().apply {
            when (action) {
                is MessageAction.ButtonClick -> {
                    put("button_code", action.id)
                    put("callback_data", action.data)
                }
            }
        }
    }


    private fun buildCreateDialogJson(contactId: ContactId): JSONObject {
        return JSONObject().apply {
            put("direct", JSONObject().apply {
                put("member", JSONObject().apply {
                    put("iss", contactId.iss)
                    put("sub", contactId.sub)
                })
            })
        }
    }


    private fun parseDialogsResponse(
        res: Response,
        request: DialogRequest
    ): Result<Page<DialogDto>> {
        val bodyString = res.body?.string()
        logger.debug(TAG, "parseDialogsResponse: $bodyString")

        if (!res.isSuccessful) {
            logger.error(
                TAG,
                "parseDialogsResponse: Code=${res.code} $bodyString"
            )
            return Result.failure(
                ChatError.fromCode(res.code, bodyString)
            )
        }

        if (bodyString.isNullOrEmpty()) {
            logger.error(
                TAG,
                "parseDialogsResponse: Empty response body. Code=${res.code}"
            )
            return Result.failure(
                ChatError.fromCode(ChatError.UNKNOWN_CODE,
                    "Empty response body")
            )
        }

        return runCatching {
            val root = JSONObject(bodyString)

            val page = root.optInt("page", request.page)
            val hasNext = root.optBoolean("next", false)
            val items = parseDialogsArray(root.optJSONArray("items"))

            Page(
                page = page,
                items = items,
                hasNext = hasNext
            )
        }.fold(
            onSuccess = { Result.success(it) },
            onFailure = { Result.failure(it.toChatError()) }
        )
    }


    private fun parseCreateDialogResponse(
        response: Response,
    ): Result<DialogDto> {
        val bodyString = response.body?.string()
        logger.debug(TAG, "parseCreateDialogResponse: $bodyString")

        if (!response.isSuccessful) {
            logger.error(
                TAG,
                "parseCreateDialogResponse: Code=${response.code} $bodyString"
            )
            return Result.failure(
                ChatError.fromCode(response.code, bodyString)
            )
        }

        if (bodyString.isNullOrEmpty()) {
            logger.error(
                TAG,
                "parseCreateDialogResponse: Empty response body. Code=${response.code}"
            )
            return Result.failure(
                ChatError.InvalidResponse("Empty response body")
            )
        }

        return runCatching {
            val root = JSONObject(bodyString)
            val thread = root.optJSONObject("thread")
                ?: throw ChatError.InvalidResponse("Missing 'thread' object")

            parser.parseDialog(thread)
                ?: throw ChatError.InvalidResponse("parseDialog returned null")
        }.fold(
            onSuccess = { Result.success(it) },
            onFailure = { Result.failure(it.toChatError()) }
        )
    }


    private fun parseHistoryResponse(
        res: Response,
        request: HistoryRequest
    ): Result<HistorySlice<MessageDto>> {
        val bodyString = res.body?.string()
        logger.debug(TAG, "parseHistoryResponse: $bodyString")

        if (!res.isSuccessful) {
            logger.error(
                TAG,
                "parseHistoryResponse: Code=${res.code} $bodyString"
            )
            return Result.failure(
                ChatError.fromCode(res.code, bodyString)
            )
        }

        if (bodyString.isNullOrEmpty()) {
            logger.error(
                TAG,
                "parseHistoryResponse: Empty response body. Code=${res.code}"
            )
            return Result.failure(
                ChatError.fromCode(ChatError.UNKNOWN_CODE,
                    "Empty response body")
            )
        }

        return runCatching {
            val root = JSONObject(bodyString)

            val items = parseMessagesArray(root.optJSONArray("items"))
                .reversed()
            val paging = parsePaging(root)

            HistorySlice(
                items = items,
                newerCursor = paging.component1(),
                olderCursor = paging.component2()
            )
        }.fold(
            onSuccess = { Result.success(it) },
            onFailure = { Result.failure(it.toChatError()) }
        )
    }


    private fun parsePaging(obj: JSONObject?): Pair<HistoryCursor?, HistoryCursor?> {
        if (obj == null) return Pair(null, null)

        val oldObj = obj.optJSONObject("next_cursor")
        val newObj = obj.optJSONObject("prev_cursor")

        val newer = parseCursor(newObj, MoveDirection.NEWER)
        val older = parseCursor(oldObj, MoveDirection.OLDER)
        return Pair(newer, older)
    }


    private fun parseCursor(obj: JSONObject?, direction: MoveDirection): HistoryCursor? {
        if (obj == null) return null
        val id = obj.optString("id")
        if (id.isEmpty()) return null
        return HistoryCursor(
            id,
            direction
        )
    }


    private fun parseSearchMessagesResponse(
        res: Response
    ): Result<MessageSearchResultDto> {
        val bodyString = res.body?.string()
        logger.debug(TAG, "parseSearchMessagesResponse: $bodyString")

        if (!res.isSuccessful) {
            logger.error(
                TAG,
                "parseSearchMessagesResponse: Code=${res.code} $bodyString"
            )
            return Result.failure(
                ChatError.fromCode(res.code, bodyString)
            )
        }

        if (bodyString.isNullOrEmpty()) {
            logger.error(
                TAG,
                "parseSearchMessagesResponse: Empty response body. Code=${res.code}"
            )
            return Result.failure(
                ChatError.fromCode(ChatError.UNKNOWN_CODE,
                    "Empty response body")
            )
        }

        return runCatching {
            val root = JSONObject(bodyString)

            val items = parseMessagesArray(root.optJSONArray("items"))
                .reversed()

            MessageSearchResultDto(
                items = items,
                newerCursor = parseSearchCursor(
                    root.optJSONObject("prev_cursor"),
                    SearchDirection.NEWER
                ),
                olderCursor = parseSearchCursor(
                    root.optJSONObject("next_cursor"),
                    SearchDirection.OLDER
                )
            )
        }.fold(
            onSuccess = { Result.success(it) },
            onFailure = { Result.failure(it.toChatError()) }
        )
    }


    private fun parseSearchCursor(
        obj: JSONObject?,
        direction: SearchDirection
    ): MessageSearchCursor? {
        if (obj == null) return null
        val id = obj.optString("id")
        if (id.isEmpty()) return null
        return MessageSearchCursor(
            id,
            direction
        )
    }


    private fun parseContactsResponse(
        res: Response,
        request: ContactRequest
    ): Result<Page<ContactDto>> {
        val bodyString = res.body?.string()
        logger.debug(TAG, "parseContactsResponse: $bodyString")

        if (!res.isSuccessful) {
            logger.error(
                TAG,
                "parseContactsResponse: Code=${res.code} $bodyString"
            )
            return Result.failure(
                ChatError.fromCode(res.code, bodyString)
            )
        }

        if (bodyString.isNullOrEmpty()) {
            logger.error(
                TAG,
                "parseContactsResponse: Empty response body. Code=${res.code}"
            )
            return Result.failure(
                ChatError.fromCode(ChatError.UNKNOWN_CODE,
                    "Empty response body")
            )
        }

        return runCatching {
            val root = JSONObject(bodyString)

            val page = root.optInt("page", request.page)
            val hasNext = root.optBoolean("next", false)
            val items = parseContactsArray(root.optJSONArray("items"))

            Page(
                page = page,
                items = items,
                hasNext = hasNext
            )
        }.fold(
            onSuccess = { Result.success(it) },
            onFailure = { Result.failure(it.toChatError()) }
        )
    }


    private fun parseContactsArray(array: JSONArray?): List<ContactDto> =
        buildList {
            if (array == null) return@buildList

            for (i in 0 until array.length()) {
                parser.parseContact(array.optJSONObject(i))?.let(::add)
            }
        }

    
    private fun parseMessagesArray(array: JSONArray?): List<MessageDto> =
        buildList {
            if (array == null) return@buildList

            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                parser.parseMessage(obj)?.let(::add)
            }
        }


    private fun parseDialogsArray(array: JSONArray?): List<DialogDto> =
        buildList {
            if (array == null) return@buildList

            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                parser.parseDialog(obj)?.let(::add)
            }
        }


    private fun buildHistoryUrl(
        dialogId: String,
        request: HistoryRequest
    ): HttpUrl =
        HttpUrl.Builder()
            .scheme(clientContext.scheme)
            .host(clientContext.host)
            .addPathSegment("api")
            .addPathSegment("v1")
            .addPathSegment(dialogId)
            .addPathSegment("messages")
            .addQueryParameter("size", request.limit.toString())
            .apply {
                request.cursor?.let { cursor ->
                    addQueryParameter("cursor.id", cursor.messageId)

                    when (cursor.direction) {
                        MoveDirection.AROUND -> addQueryParameter("cursor.around", "true")
                        MoveDirection.NEWER -> addQueryParameter("cursor.before", "true")
                        MoveDirection.OLDER -> addQueryParameter("cursor.before", "false")
                    }
                }
                request.conversationId
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { addQueryParameter("conversation_id", it) }
                if (clientContext.port > 0)
                    port(clientContext.port)
            }
            .build()


    private fun buildSearchMessagesUrl(
        dialogId: String?,
        request: MessageSearchRequest
    ): HttpUrl =
        HttpUrl.Builder()
            .scheme(clientContext.scheme)
            .host(clientContext.host)
            .addPathSegments(SEARCH_MESSAGES_PATH)
            .addQueryParameter("q", request.query)
            .addQueryParameter("size", request.limit.coerceIn(1, 100).toString())
            .apply {
                dialogId?.let {
                    addQueryParameter("thread_id", it)
                }

                addArray("sender_ids", request.senderIds.toList())
                addArray("types", request.contentTypes.map { it.code.toString() })

                request.cursor?.let { cursor ->
                    addQueryParameter("cursor.id", cursor.messageId)
                    addQueryParameter(
                        "cursor.before",
                        if (cursor.direction == SearchDirection.NEWER) "true" else "false"
                    )
                }
                if (clientContext.port > 0)
                    port(clientContext.port)
            }
            .build()


    private fun parseSendMessageResponse(response: Response): Result<String> {
        return safeCall(logger, TAG) {
            val bodyString = response.body?.string()
            logger.debug(TAG, "parseSendMessageResponse: $bodyString")

            if (!response.isSuccessful) {
                logger.error(TAG,
                    "sendMessage: ${response.code} $bodyString"
                )
                throw ChatError.Companion.fromCode(
                    response.code, bodyString
                )
            }

            if (bodyString == null) {
                logger.error(
                    TAG,
                    "parseSendMessageResponse: Empty response body. Code=${response.code}"
                )
                throw ChatError.Companion.fromCode(
                    ChatError.Companion.UNKNOWN_CODE, "Empty response body"
                )
            }

            val json = JSONObject(bodyString)
            val newMessageId = json.optString("id")

            if (newMessageId.isNullOrEmpty()) {
                logger.error(
                    TAG,
                    "sendMessage: new_message_id not found in response $json"
                )
                throw ChatError.Companion.fromCode(
                    ChatError.Companion.UNKNOWN_CODE,
                    "new_message_id not found in response"
                )
            } else {
                return@safeCall newMessageId
            }
        }
    }


    private fun buildRequest(
        target: MessageTarget,
        options: MessageOptions
    ): Pair<HttpUrl, JSONObject> {

        val base = buildBaseJson(target, options)

        return when (val content = options.content) {
            is SendContent.Text -> {
                base.put("body", content.text)
                buildUrl(SEND_TEXT_PATH) to base
            }

            is SendContent.Contact -> {
                base.put("name", content.name)
                base.put("phone_number", content.phone)
                base.put("email", content.email)
                buildUrl(SEND_CONTACT_PATH) to base
            }

            is SendContent.Location -> {
                base.put("name", content.name)
                base.put("address", content.address)
                base.put("latitude", content.latitude)
                base.put("longitude", content.longitude)

                buildUrl(SEND_LOCATION_PATH) to base
            }

            is SendContent.Attachments -> {
                base.put("documents", mapAttachments(content.attachments))
                buildUrl(SEND_FILE_PATH) to base
            }

            is SendContent.Composite -> {
                base.put("body", content.text)
                if (content.attachments.isNotEmpty()) {
                    base.put("documents", mapAttachments(content.attachments))
                }
                buildUrl(SEND_FILE_PATH) to base
            }
        }
    }


    private fun mapAttachments(attachments: List<SendAttachment>): JSONArray {
        return JSONArray().apply {
            attachments.forEach { attachment ->
                val json = JSONObject()
                when (attachment) {
                    is SendAttachment.File -> {
                        json.put("id", attachment.fileId)
                    }
                    is SendAttachment.Url -> {
                        json.put("file_name", attachment.fileName)
                        json.put("url", attachment.url)
                    }
                }
                put(json)
            }
        }
    }


    private fun buildBaseJson(
        target: MessageTarget,
        options: MessageOptions
    ): JSONObject {
        return JSONObject().apply {
            put("send_id", options.sendId)
            options.replyToMessageId?.let { put("reply_to_message_id", it) }
            put("to", buildTargetJson(target))
        }
    }


    private fun buildTargetJson(target: MessageTarget): JSONObject {
        return JSONObject().apply {
            when (target) {
                is MessageTarget.Contact -> {
                    put("contact", JSONObject().apply {
                        put("iss", target.contactId.iss)
                        put("sub", target.contactId.sub)
                    })
                }

                is MessageTarget.Dialog -> {
                    put("thread_id", target.id)
                }
            }
        }
    }
}