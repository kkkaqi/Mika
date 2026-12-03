package com.wangzan101.mika.core.cap.slack

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.atomic.AtomicReference

/**
 * Slack Socket Mode WebSocket client: acknowledges every envelope immediately and dispatches DM message events.
 * Slack 下发 `disconnect`(刷新、警告)或服务端正常关掉连接时 [runSession] 正常返回,调用方接着重连;
 * 连接出错才抛异常。[http] 由调用方构造:长连接不设读超时、开 ping。
 */
class SlackSocket(
    private val http: OkHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true }

    sealed interface Event {
        data object Connected : Event
        data class Message(val message: SlackMessage) : Event
    }

    suspend fun runSession(
        socketUrl: String,
        onEvent: suspend (Event) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val frames = Channel<String>(Channel.UNLIMITED)
        val closed = CompletableDeferred<Throwable?>()
        val activeWs = AtomicReference<WebSocket?>(null)

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                activeWs.set(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                frames.trySend(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                frames.close()
                closed.complete(null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                frames.close(t)
                closed.complete(t)
            }
        }

        val ws = http.newWebSocket(Request.Builder().url(socketUrl).build(), listener)
        activeWs.set(ws)

        try {
            for (raw in frames) {
                val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: continue
                val envelopeId = obj["envelope_id"]?.jsonPrimitive?.contentOrNull
                if (!envelopeId.isNullOrBlank()) {
                    val ack = buildJsonObject { put("envelope_id", envelopeId) }.toString()
                    ws.send(ack)
                }

                when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                    "hello" -> onEvent(Event.Connected)

                    "disconnect" -> {
                        val reason = obj["reason"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (reason == "link_disabled") {
                            throw SlackSocketDisabledException("Slack Socket Mode is disabled on this app")
                        }
                        ws.close(1000, "Disconnect: $reason")
                        break
                    }

                    "events_api" -> {
                        val payload = obj["payload"] as? JsonObject ?: continue
                        val teamId = payload["team_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val outerEventId = payload["event_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val ev = payload["event"] as? JsonObject ?: continue
                        val evType = ev["type"]?.jsonPrimitive?.contentOrNull ?: continue
                        if (evType != "message") continue

                        val subtype = ev["subtype"]?.jsonPrimitive?.contentOrNull
                        if (subtype != null && subtype != "file_share") continue
                        if (ev["bot_id"]?.jsonPrimitive?.contentOrNull != null) continue

                        val channelType = ev["channel_type"]?.jsonPrimitive?.contentOrNull ?: continue
                        if (channelType != "im") continue

                        val channelId = ev["channel"]?.jsonPrimitive?.contentOrNull ?: continue
                        val userId = ev["user"]?.jsonPrimitive?.contentOrNull ?: continue
                        val ts = ev["ts"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val text = ev["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val threadTs = ev["thread_ts"]?.jsonPrimitive?.contentOrNull
                        val clientMsgId = ev["client_msg_id"]?.jsonPrimitive?.contentOrNull
                        val eventId = outerEventId.ifBlank { clientMsgId ?: "$channelId:$ts" }

                        val files = (ev["files"] as? JsonArray)?.mapNotNull { elem ->
                            runCatching { json.decodeFromJsonElement(SlackFile.serializer(), elem) }.getOrNull()
                        }.orEmpty()

                        onEvent(
                            Event.Message(
                                SlackMessage(
                                    eventId = eventId,
                                    channelId = channelId,
                                    channelType = channelType,
                                    userId = userId,
                                    teamId = teamId,
                                    text = text,
                                    ts = ts,
                                    threadTs = threadTs,
                                    files = files,
                                ),
                            ),
                        )
                    }
                }
            }
            val err = if (closed.isCompleted) closed.await() else null
            if (err != null && err !is CancellationException) throw err
        } finally {
            activeWs.get()?.close(1000, "Session closed")
        }
    }
}
