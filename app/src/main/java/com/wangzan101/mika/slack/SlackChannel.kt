package com.wangzan101.mika.slack

import android.util.Log
import com.wangzan101.mika.channel.ChannelInbox
import com.wangzan101.mika.channel.PendingChannelMessage
import com.wangzan101.mika.core.agent.AttachmentLines
import com.wangzan101.mika.core.cap.slack.SlackApi
import com.wangzan101.mika.core.cap.slack.SlackMessage
import com.wangzan101.mika.core.run.Channel
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.SendOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Slack 私信渠道:只收主人在和应用的私信里发的消息。收件规则(提问编号、停止、图片收不下来)
 * 走共用的 [ChannelInbox],和微信、Telegram、Discord 一致。
 */
class SlackChannel(
    private val api: SlackApi,
    private val store: SlackStore,
    private val images: SlackImages,
    private val imageDownloadLimit: () -> Long,
    private val imageFailureText: () -> String,
    activeAsk: (String) -> Delivery.Ask? = { null },
    reportImageFailure: (suspend (ChannelPeer, Delivery.Notice) -> Unit)? = null,
) : Channel {

    override val id: String = ID
    override val supportsImages: Boolean = true
    override val confirms: Boolean = false
    @Volatile private var sink: ChannelInputSink? = null
    private val inbox = ChannelInbox(ID, activeAsk) { peer, notice ->
        reportImageFailure?.invoke(peer, notice) ?: send(peer, notice)
    }

    override fun isAlive(peer: ChannelPeer): Boolean = store.accepts(peer)

    override fun start(sink: ChannelInputSink): AutoCloseable {
        this.sink = sink
        return AutoCloseable { if (this.sink === sink) this.sink = null }
    }

    override fun acknowledge(messageId: String) = store.acknowledge(messageId)

    override suspend fun send(peer: ChannelPeer, delivery: Delivery): SendOutcome {
        if (!store.accepts(peer)) return SendOutcome.Failed
        val account = store.current() ?: return SendOutcome.Failed

        return withContext(Dispatchers.IO) {
            try {
                val threadTs = store.lastThread(peer)
                when (delivery) {
                    is Delivery.Image -> {
                        if (!images.verify(peer, delivery)) {
                            Log.w(TAG, "Skipping unverified outbound Slack image: ${delivery.uri}")
                            return@withContext SendOutcome.Failed
                        }
                        val bytes = images.read(peer, delivery)
                        val fileName = delivery.name.ifBlank { delivery.uri.substringAfterLast('/') }.ifBlank { "image.jpg" }
                        api.uploadImage(account.botToken, peer.threadId, bytes, fileName)
                    }

                    is Delivery.Result -> sendText(account, peer, delivery.text, threadTs)
                    is Delivery.Ask -> sendText(account, peer, delivery.text, threadTs)
                    is Delivery.Progress -> sendText(account, peer, delivery.text, threadTs)
                    is Delivery.Notice -> sendText(account, peer, delivery.text, threadTs)
                }
                SendOutcome.Delivered
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to send Slack delivery", e)
                SendOutcome.Failed
            }
        }
    }

    private suspend fun sendText(account: SlackAccount, peer: ChannelPeer, text: String, threadTs: String?) {
        val body = text.trim()
        if (body.isNotEmpty()) api.postMessage(account.botToken, peer.threadId, body, threadTs)
    }

    /** Socket Mode 收到的一条私信。没开始接收(还没登记到网关)时不处理,也不标记,留给重连后的补发。 */
    suspend fun handleIncoming(message: SlackMessage) {
        val input = sink ?: return
        val account = store.current() ?: return
        if (message.channelType != "im" || message.userId == account.botUserId) return
        if (!store.isOwner(message.userId, message.channelId)) return
        val peer = ChannelPeer(ID, message.userId, message.channelId)
        if (!store.accepts(peer) || store.hasMessage(message.eventId)) return

        val text = message.text.trim()
        val hasImages = message.files.any { it.isImage() }
        if (isPairingCommand(text) || (text.isBlank() && !hasImages)) {
            store.acknowledge(message.eventId)
            return
        }
        store.rememberThread(peer, message.threadTs)

        val askId = inbox.inputAskId(peer.threadId)
        val pending = if (!hasImages) {
            store.journal(
                message.eventId, peer, text,
                // 在消息列里回复,相当于引用了那一列的消息
                replyToAskId = inbox.textReplyTo(askId, text, quotesMessage = message.threadTs != null),
                requireMatchingAsk = false,
            )
        } else {
            try {
                val saved = images.saveIncoming(account.botToken, message, peer, imageDownloadLimit())
                if (saved.isEmpty()) throw IOException("No Slack image could be saved")
                if (askId != null && inbox.inputAskId(peer.threadId) != askId) {
                    // 收图期间提问换了:这条不再是那个提问的回答,只确认收下
                    store.acknowledge(message.eventId)
                    return
                }
                store.journal(
                    message.eventId, peer, AttachmentLines.composeBytes(text, saved.map { it.workspacePath to it.bytes }),
                    replyToAskId = askId,
                    requireMatchingAsk = askId != null,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                store.journal(message.eventId, peer, imageFailureText(), imageFailure = true)
            }
        } ?: return
        dispatch(pending, input)
    }

    /** 连上 Socket Mode 后,把上次没确认的消息再交一遍。 */
    suspend fun replayPending() {
        val input = sink ?: return
        for (pending in store.pending()) {
            if (!store.accepts(pending.peer)) {
                store.acknowledge(pending.messageId)
                continue
            }
            dispatch(pending, input)
        }
    }

    private suspend fun dispatch(pending: PendingChannelMessage, input: ChannelInputSink) =
        inbox.dispatch(pending, input, acknowledge = { store.acknowledge(pending.messageId) })

    private fun isPairingCommand(text: String): Boolean {
        val lower = text.trim().lowercase()
        return lower.startsWith("!pair ") || lower.startsWith("/pair ")
    }

    companion object {
        const val ID = "slack"
        private const val TAG = "SlackChannel"
    }
}
