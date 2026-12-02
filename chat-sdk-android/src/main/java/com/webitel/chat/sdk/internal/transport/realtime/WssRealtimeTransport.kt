package com.webitel.chat.sdk.internal.transport.realtime

import com.webitel.chat.sdk.ChatError
import com.webitel.chat.sdk.ConnectionState
import com.webitel.chat.sdk.internal.client.ChatClientImpl.Companion.logger
import com.webitel.chat.sdk.internal.client.ClientContext
import com.webitel.chat.sdk.internal.client.ExecutionContext
import com.webitel.chat.sdk.internal.transport.http.HeaderInterceptor
import com.webitel.chat.sdk.internal.transport.http.HeaderProvider
import com.webitel.chat.sdk.internal.transport.parser.Parser
import com.webitel.chat.sdk.internal.transport.parser.normalizeCursor
import okhttp3.CertificatePinner
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal class WssRealtimeTransport(
    private val clientContext: ClientContext,
    private val execution: ExecutionContext,
    private val headerProvider: HeaderProvider
):  WebSocketListener(), RealtimeTransport {
    @Volatile
    override var connectionState: ConnectionState = ConnectionState.Disconnected
        private set

    private var realtimeListener: RealtimeListener? = null

    // The current socket, accessed only on the realtime queue;
    // callbacks of any other (closed) socket are ignored
    private var socket: WebSocket? = null

    private val parser = Parser()

    val client: OkHttpClient

    init {
        val clientBuilder = OkHttpClient.Builder()
            .pingInterval(clientContext.networkConfig.realtime.pingIntervalMs,
                TimeUnit.MILLISECONDS)
            .callTimeout(clientContext.networkConfig.api.callTimeoutMs,
                TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .addInterceptor(HeaderInterceptor(headerProvider))

        applyCertificatePinning(clientBuilder)

        client = clientBuilder.build()
    }

    private companion object {
        const val TAG = "WssRealtimeTransport"
        const val WS_PATH = "/im/ws"
        const val CURSOR_KEY = "updates_cursor"
    }


    override fun connect() {
        execution.realtime {
            logger.debug(TAG, "connect()")
            openStream()
        }
    }


    override fun disconnect() {
        execution.realtime {
            logger.debug(TAG, "disconnect()")
            closeStream()
        }
    }


    override fun setListener(listener: RealtimeListener) {
        realtimeListener = listener
    }


    // OkHttp callbacks are moved to the realtime queue, where the socket is opened and closed:
    // a callback is then never processed before `socket` is assigned in openStream,
    // and the stale check can't race with closeSocket

    override fun onOpen(webSocket: WebSocket, response: Response) {
        execution.realtime {
            if (isStale(webSocket, "onOpen")) return@realtime
            logger.debug(TAG, "onOpen: Connected to WebSocket server")
            connectionState = ConnectionState.Connected
            realtimeListener?.onOpen()
        }
    }


    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        logger.debug(TAG, "onClosing: $code, $reason")
        // Completes the close handshake initiated by the server,
        // otherwise OkHttp never delivers onClosed
        webSocket.close(1000, null)
    }


    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        execution.realtime {
            if (isStale(webSocket, "onClosed")) return@realtime
            logger.warn(TAG, "onClosed: $code, $reason")
            socket = null
            connectionState = ConnectionState.Disconnected
            realtimeListener?.onClosed(code, reason)
        }
    }


    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        // Read here: OkHttp closes the response once this callback returns
        val httpCode = response?.code
        val httpBody = response?.body?.let {
            try {
                it.string()
            } catch (_: Exception) {
                null
            }
        }

        execution.realtime {
            if (isStale(webSocket, "onFailure")) return@realtime
            logger.warn(TAG, "onFailure: ${t}, $response")

            val errorMessage = when {
                httpCode != null -> "WebSocket HTTP error: $httpCode $httpBody"
                t.message != null -> "WebSocket error: ${t.message}"
                else -> "Unknown WebSocket error"
            }

            val error = ChatError.Companion.fromCode(
                httpCode ?: ChatError.Companion.UNKNOWN_CODE,
                errorMessage,
                t
            )

            socket = null
            connectionState = ConnectionState.Failed(error)
            logger.debug(
                TAG,
                "onFailure: ConnectionState - ${connectionState}"
            )

            realtimeListener?.onError(error)
        }
    }


    override fun onMessage(webSocket: WebSocket, text: String) {
        execution.realtime {
            if (isStale(webSocket, "onMessage")) return@realtime

            // A malformed frame must be skipped, not break the realtime queue
            try {
                handleFrame(text)
            } catch (t: Throwable) {
                // The frame itself is not logged: it may contain message content
                logger.error(TAG, "onMessage: failed to process frame, ignored: $t")
            }
        }
    }


    private fun handleFrame(text: String) {
        val json = JSONObject(text)
        logger.debug(TAG, "onMessage: received $text;")

        val payload = json.optJSONObject("payload")
        if (payload == null) {
            logger.error(TAG, "onMessage: payload not found in $text")
            return
        }

        val event = EventType.entries.find { payload.has(it.value) }
        if (event == null){
            logger.error(TAG, "onMessage: event not found in $text;")
            return
        }

        val cursor = extractCursor(payload, event)

        when (event) {
            EventType.Connected -> handleConnected(payload, cursor)
            EventType.Disconnected -> handleDisconnected(payload)
            EventType.Message -> {
                json.optString("id")
                    .takeIf { it.isNotBlank() }
                    ?.let(::sendAck)

                handleMessage(payload, cursor)
            }
            EventType.Typing -> handleTyping(payload)
            EventType.MessageReaction -> handleMessageReaction(payload, cursor)
            EventType.MessageDeleted -> handleMessageDeleted(payload, cursor)
            EventType.MessageEdited -> handleMessageEdited(payload, cursor)
            EventType.MessageStatus -> handleMessageStatus(payload, cursor)
            EventType.KeyboardCallback -> handleKeyboardCallback(payload, cursor)
            EventType.Ack -> handleAck(payload)
            EventType.Error -> handleError(payload)
            EventType.Ping -> handlePing(payload)
            EventType.Unsupported -> handleUnsupported(payload)
            EventType.DialogCreated -> handleDialogCreated(payload, cursor)
        }
    }


    fun onAuthUpdated(token: String) {
        // Called from the auth thread: `socket` is accessed only on the realtime queue
        execution.realtime {
            if (connectionState == ConnectionState.Connected) {
                logger.debug(TAG, "send new auth in stream; $token")
                socket?.send(JSONObject()
                    .put("x-webitel-access", token)
                    .put("x-webitel-client", clientContext.clientToken)
                    .toString()
                )
            }
        }
    }


    private fun sendAck(eventId: String) {
        logger.debug(TAG, "Send ACK for eventId=$eventId")
        socket?.send(
            JSONObject()
                .put("type", "ack")
                .put("event_id", eventId)
                .toString()
        )
    }


    private fun handleConnected(payload: JSONObject, cursor: String?) {
        logger.debug(TAG, "handleConnected: $payload")
        realtimeListener?.onConnectedEvent(cursor)
    }


    /**
     * Reads the updates cursor from the event body (`payload.<event>.updates_cursor`).
     */
    private fun extractCursor(payload: JSONObject, event: EventType): String? {
        val body = payload.optJSONObject(event.value) ?: return null

        return normalizeCursor(body.opt(CURSOR_KEY))
    }


    private fun handleDisconnected(payload: JSONObject) {
        logger.debug(TAG, "handleDisconnected: $payload")
        val disconnectObj = payload.optJSONObject("disconnected_event")

        // Defaults also cover a missing field: optInt/optString would return 0/""
        val reason = disconnectObj?.optString("reason", "unknown") ?: "unknown"
        val code = disconnectObj?.optInt("code", 1000) ?: 1000
        closeStream(reason, code)
    }


    private fun closeStream(reason: String, code: Int) {
        closeSocket(safeCloseCode(code), reason, code)
    }


    /**
     * Closes the current socket and resets the state right away, without waiting
     * for its onClosed: a following [openStream] must not be swallowed while the old
     * socket is still closing. Callbacks of the closed socket are ignored from now on,
     * so a server-initiated close notifies the listener with [notifyCode] here;
     * a client-initiated close (null) is reported by the caller of [disconnect].
     */
    private fun closeSocket(closeCode: Int, reason: String, notifyCode: Int?) {
        val current = socket ?: return
        socket = null
        connectionState = ConnectionState.Disconnected

        try {
            current.close(closeCode, reason)
        } catch (e: Exception) {
            logger.error(TAG, "closeSocket: error " + e.message.toString())
            // E.g. a server reason over 123 bytes: the socket must not stay open
            current.cancel()
        }

        if (notifyCode != null) {
            realtimeListener?.onClosed(notifyCode, reason)
        }
    }


    private fun isStale(webSocket: WebSocket, callback: String): Boolean {
        if (webSocket === socket) return false
        logger.debug(TAG, "$callback: ignored, socket is stale")
        return true
    }


    private fun safeCloseCode(code: Int): Int =
        when (code) {
            401 -> 1008
            else -> 1000
        }


    private fun handleMessage(payload: JSONObject, cursor: String?) {
        logger.debug(TAG, "handleMessage: $payload")

        val messageObj = payload.optJSONObject("message_event")
        val message = parser.parseMessage(messageObj)
        if (message == null) {
            logger.warn(TAG, "handleMessage: Invalid message payload, ignored")
            return
        }

        val unreadCount = parser.parseUnreadCount(messageObj)

        realtimeListener?.onMessage(message, unreadCount, cursor)
    }


    private fun handleTyping(payload: JSONObject) {
        logger.debug(TAG, "handleTyping: $payload")

        val typingObj = payload.optJSONObject("typing_event")
        val typing = parser.parseTyping(typingObj)
        if (typing == null) {
            logger.warn(TAG, "handleTyping: Invalid typing payload, ignored")
            return
        }

        realtimeListener?.onTyping(typing)
    }


    private fun handleMessageReaction(payload: JSONObject, cursor: String?) {
        logger.debug(TAG, "handleMessageReaction: $payload")

        val obj = payload.optJSONObject("message_reaction_event")
        val event = parser.parseReactionEvent(obj)
        if (event == null) {
            logger.warn(TAG, "handleMessageReaction: Invalid payload, ignored")
            return
        }

        realtimeListener?.onMessageReaction(event, cursor)
    }


    private fun handleMessageDeleted(payload: JSONObject, cursor: String?) {
        logger.debug(TAG, "handleMessageDeleted: $payload")

        val obj = payload.optJSONObject("message_deleted_event")
        val event = parser.parseMessageDeletedEvent(obj)
        if (event == null) {
            logger.warn(TAG, "handleMessageDeleted: Invalid payload, ignored")
            return
        }

        realtimeListener?.onMessageDeleted(event, cursor)
    }


    private fun handleMessageEdited(payload: JSONObject, cursor: String?) {
        logger.debug(TAG, "handleMessageEdited: $payload")

        val obj = payload.optJSONObject("message_edited_event")
        val message = parser.parseMessageEditedEvent(obj)
        if (message == null) {
            logger.warn(TAG, "handleMessageEdited: Invalid message payload, ignored")
            return
        }

        realtimeListener?.onMessageEdited(message, cursor)
    }


    private fun handleMessageStatus(payload: JSONObject, cursor: String?) {
        logger.debug(TAG, "handleMessageStatus: $payload")

        val obj = payload.optJSONObject("message_status_event")
        val event = parser.parseMessageStatusEvent(obj)
        if (event == null) {
            logger.warn(TAG, "handleMessageStatus: Invalid payload, ignored")
            return
        }

        realtimeListener?.onMessageStatus(event, cursor)
    }


    private fun handleKeyboardCallback(payload: JSONObject, cursor: String?) {
        logger.debug(TAG, "handleKeyboardCallback: $payload")

        val obj = payload.optJSONObject("interactive_callback_event")
        val event = parser.parseKeyboardCallbackEvent(obj)
        if (event == null) {
            logger.warn(TAG, "handleKeyboardCallback: Invalid payload, ignored")
            return
        }

        realtimeListener?.onKeyboardCallback(event, cursor)
    }


    private fun handleError(payload: JSONObject) {
        logger.debug(TAG, "handleError: $payload")
    }


    private fun handleAck(payload: JSONObject) {
        logger.debug(TAG, "handleAck: $payload")
    }


    private fun handlePing(payload: JSONObject) {
        logger.debug(TAG, "handlePing: $payload")
    }


    private fun handleDialogCreated(payload: JSONObject, cursor: String?) {
        logger.debug(TAG, "handleDialogCreated: $payload")

        val dialogObj = payload.optJSONObject("thread_created_event")
        val dialog = parser.parseDialog(dialogObj)
        if (dialog == null) {
            logger.warn(TAG, "handleDialogCreated: Invalid dialog payload, ignored")
            return
        }

        realtimeListener?.onNewDialog(dialog, cursor)
    }


    private fun handleUnsupported(payload: JSONObject) {
        logger.debug(TAG, "handleUnsupported: $payload")
    }


    private fun openStream() {
        when (connectionState) {
            ConnectionState.Connected,
            ConnectionState.Connecting,
            is ConnectionState.Reconnecting -> {
                logger.warn(TAG, "openStream: stream is already open or connecting - $connectionState")
                return
            }

            else -> {}
        }

        connectionState = ConnectionState.Connecting
        val request = buildWebSocketRequest()
        logger.debug(TAG, "open stream - $request")
        socket = client.newWebSocket(request, this)
    }


    private fun buildWebSocketRequest(): Request {
        val portPart = if (clientContext.port > 0) ":${clientContext.port}" else ""
        val url = "${clientContext.scheme}://${clientContext.host}$portPart${WS_PATH}"

        val builder = Request.Builder()
            .url(url)

        headerProvider.commonHeaders().forEach { (k, v) ->
            builder.addHeader(k, v)
        }

        return builder.build()
    }


    private fun closeStream() {
        closeSocket(1000, "Client closed", null)
        // No socket to close (e.g. after a failure): still reset a Failed state
        connectionState = ConnectionState.Disconnected
    }


    private fun applyCertificatePinning(builder: OkHttpClient.Builder) {
        if (clientContext.pinnedHashes.isEmpty()) return

        val normalizedPins = clientContext.pinnedHashes
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { normalizeSha256Pin(it) }
            .toList()

        if (normalizedPins.isEmpty()) return

        val certificatePinner = CertificatePinner.Builder()
            .add(clientContext.host, *normalizedPins.toTypedArray())
            .build()

        builder.certificatePinner(certificatePinner)
    }


    private fun normalizeSha256Pin(pin: String): String {
        return if (pin.startsWith("sha256/")) {
            pin
        } else {
            "sha256/$pin"
        }
    }
}