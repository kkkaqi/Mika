package com.wangzan101.mika.telegram

import android.util.Log
import com.wangzan101.mika.channel.ChannelGroupMentions
import com.wangzan101.mika.channel.ChannelInbox
import com.wangzan101.mika.channel.ChannelPlaceholders
import com.wangzan101.mika.core.agent.AttachmentLines
import com.wangzan101.mika.core.cap.telegram.TelegramAccount
import com.wangzan101.mika.core.cap.telegram.TelegramApi
import com.wangzan101.mika.core.cap.telegram.TelegramMessage
import com.wangzan101.mika.core.cap.telegram.TelegramUpdate
import com.wangzan101.mika.core.run.Channel
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.SendOutcome
import com.wangzan101.mika.core.run.sendOutcomeOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Telegram Bot API channel adapter implementing [Channel]. Private chats accept only the paired owner;
 * groups accept messages that @mention (or reply to) the bot when the group switches allow it
 * ([TelegramStore.groups]). Supports image send/receive + quoted replies, and delegates routing
 * and task execution to the shared [com.wangzan101.mika.core.run.ChannelGateway].
 */
class TelegramChannel(
    private val store: TelegramStore,
    private val api: TelegramApi,
    private val activeAsk: (String) -> Delivery.Ask? = { null },
    private val log: (String) -> Unit = { Log.i(TAG, it) },
    private val imageFiles: TelegramImageFiles? = null,
    private val imageFailureText: () -> String = { "The images could not be received. No task was started. Please resend fewer or smaller images." },
    private val reportImageFailure: (suspend (ChannelPeer, Delivery.Notice) -> Unit)? = null,
) : Channel {
    override val id = ID
    override val confirms = false
    override val supportsImages = true
    @Volatile private var sink: ChannelInputSink? = null
    private val pollLock = Mutex()
    private val placeholders = ChannelPlaceholders<Long>()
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
        if (peer.channelId != id || !isAlive(peer)) return SendOutcome.Failed
        val account = store.account() ?: return SendOutcome.Failed
        if (delivery is Delivery.Image) return sendImage(account, peer, delivery)
        val text = when (delivery) {
            is Delivery.Ask -> delivery.text
            is Delivery.Result -> delivery.text
            is Delivery.Notice -> delivery.text
            is Delivery.Progress -> delivery.text
            is Delivery.Image -> error("handled above")
        }
        return withContext(Dispatchers.IO) {
            val started = System.nanoTime()
            val outcome = try {
                if (!store.accepts(peer, account)) return@withContext SendOutcome.Failed
                val chat = chatOf(peer, account)
                if (delivery is Delivery.Progress) {
                    runCatching { api.sendChatAction(account.botToken, chat, "typing") }
                }
                val sentId = api.sendMessage(account.botToken, chat, text)
                placeholders.sent(delivery, sentId)
                placeholders.retire(delivery) { api.deleteMessage(account.botToken, chat, it) }
                SendOutcome.Delivered
            } catch (e: Exception) {
                sendOutcomeOf(e)
            }
            log("${delivery::class.simpleName} send $outcome in ${(System.nanoTime() - started) / 1_000_000} ms")
            outcome
        }
    }

    private suspend fun sendImage(account: TelegramAccount, peer: ChannelPeer, delivery: Delivery.Image): SendOutcome =
        withContext(Dispatchers.IO) {
            val files = imageFiles ?: return@withContext SendOutcome.Failed
            val bytes = try {
                if (!store.accepts(peer, account)) return@withContext SendOutcome.Failed
                files.read(delivery)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withContext SendOutcome.Failed
            }
            if (!store.accepts(peer, account)) return@withContext SendOutcome.Failed
            try {
                api.sendPhoto(account.botToken, chatOf(peer, account), bytes, "mika-image.png")
                SendOutcome.Delivered
            } catch (e: Exception) {
                sendOutcomeOf(e)
            }
        }

    suspend fun pollOnce(): List<TelegramUpdate>? = pollLock.withLock {
        val input = sink ?: return@withLock null
        val account = store.account()?.takeIf { store.enabled() } ?: return@withLock null
        store.pending().forEach { pending ->
            if (!current(account, input)) return@withLock null
            if (!store.accepts(pending.peer, account)) {
                // 群聊开关关了、这一方现在不收:和 Discord、Slack 一样确认丢弃。留着它,每次轮询都会在这里早退,连私信也收不到
                store.acknowledge(pending.messageId, account)
                return@forEach
            }
            dispatchPending(pending, account, input)
        }
        val updates = receiveUpdates(account, input) ?: return@withLock null
        if (store.account() != account || sink !== input || !store.enabled()) return@withLock null

        var nextOffset = store.offset()
        val albums = mutableMapOf<Pair<Long, String>, MutableList<TelegramMessage>>()
        for (update in updates) {
            if (update.updateId + 1 > nextOffset) nextOffset = update.updateId + 1
            val message = update.message ?: continue
            val groupId = message.mediaGroupId ?: continue
            albums.getOrPut(message.chat.id to groupId) { mutableListOf() } += message
        }
        val processedAlbums = mutableSetOf<Pair<Long, String>>()
        for (update in updates) {
            val message = update.message ?: continue
            val groupId = message.mediaGroupId
            val parts = if (groupId == null) {
                listOf(message)
            } else {
                // 一次相册的几张是几条消息,合起来当一条处理
                val key = message.chat.id to groupId
                if (!processedAlbums.add(key)) continue
                albums.getValue(key).sortedBy { it.messageId }
            }
            if (!processIncoming(parts, account, input)) return@withLock null
        }
        if (nextOffset > store.offset() && current(account, input)) {
            store.saveOffset(nextOffset, account)
        }
        updates
    }

    /**
     * 取一轮更新。相册(多选图片一起发)的几张是几条消息,可能分成两批到;这一批的最后一条属于相册时,
     * 稍等再取一次,把同一个相册余下的几张并进来,交给任务时仍是一次消息。
     */
    private suspend fun receiveUpdates(account: TelegramAccount, input: ChannelInputSink): List<TelegramUpdate>? {
        val offset = store.offset()
        var updates = api.getUpdatesCancellable(account.botToken, offset)
        if (!current(account, input)) return null
        val tail = updates.lastOrNull()?.message ?: return updates
        val groupId = tail.mediaGroupId ?: return updates
        repeat(ALBUM_SETTLE_ROUNDS) {
            delay(ALBUM_SETTLE_MS)
            if (!current(account, input)) return null
            // 用同一个 offset 重取:不把还没交给任务的那些更新提前确认掉,重发回来的按 update_id 去重
            val more = api.getUpdatesCancellable(account.botToken, offset)
            if (!current(account, input)) return null
            val known = updates.mapTo(mutableSetOf()) { it.updateId }
            val fresh = more.filter { known.add(it.updateId) }
            if (fresh.isEmpty()) return updates
            updates = updates + fresh
            val grew = fresh.any { update ->
                val message = update.message
                message != null && message.mediaGroupId == groupId && message.chat.id == tail.chat.id
            }
            if (!grew) return updates
        }
        return updates
    }

    /**
     * 一条消息,或者一次相册([parts] 是同一次相册的几条):整组只登记一条、只起一个任务。
 * 组里混着收不了的(视频、文件)时,那几条各自只登记一条提示,照片照常起任务。
     * 返回 false 表示接收状态变了,这一轮不再往下处理(进来的更新不确认,留着下次补收)。
     */
    private suspend fun processIncoming(
        parts: List<TelegramMessage>,
        account: TelegramAccount,
        input: ChannelInputSink,
    ): Boolean {
        val first = parts.first()
        val sender = first.from ?: return true
        if (sender.isBot) return true
        val userText = parts.firstNotNullOfOrNull { part -> part.userText().takeIf { it.isNotBlank() } }.orEmpty()
        val quotedText = parts.firstNotNullOfOrNull { part ->
            part.replyToMessage?.userText()?.takeIf { it.isNotBlank() }
        }
        val quotesMessage = parts.any { it.replyToMessage != null }
        val peer: ChannelPeer
        val body: String
        when (first.chat.type) {
            "private" -> {
                if (sender.id != account.ownerUserId) return true
                peer = store.messagePeer(account) ?: return false
                body = userText
            }
            "group", "supergroup" -> {
                // 群里只认 @Mika 或回复 Mika 的消息;别的消息不落盘、不回话
                body = ChannelGroupMentions.extractTelegramGroupText(userText, account.botUsername,
                    isReplyToBot = parts.any { it.replyToMessage?.from?.id == account.botId }) ?: return true
                if (ChannelGroupMentions.isBareMention(body,
                        hasAttachments = parts.any { directImageOf(it) != null || it.hasNonImageAttachment() },
                        quotesMessage = quotesMessage)) return true
                peer = store.groups.peer(ID, sender.id.toString(), first.chat.id.toString()) ?: return true
            }
            else -> return true
        }

        val rawText = composePromptText(body, quotedText)
        val askId = inbox.inputAskId(peer.threadId)
        val directImages = parts.mapNotNull { directImageOf(it) }
        // 同一组相册可以照片、视频混发。组里有照片时,不带图片又带了别的附件的那几条不参与「收不收得了」的判断
        // (否则一条视频就让整组照片也被判成不支持),它们各自回一句提示;照片和整组的说明文字(写在哪一条上都有)照常合成一个任务
        val unsupportedParts = if (directImages.isEmpty()) emptyList() else
            parts.filter { directImageOf(it) == null && it.hasNonImageAttachment() }
        val kept = if (unsupportedParts.isEmpty()) parts else
            parts.filter { directImageOf(it) != null || !it.hasNonImageAttachment() }
        val lead = kept.first()
        val messageId = "tg-${lead.chat.id}-${lead.messageId}"
        if (store.hasMessage(messageId)) return true
        if (!current(account, input)) return false
        val alsoHandled = kept.drop(1).map { "tg-${it.chat.id}-${it.messageId}" }
        for (part in unsupportedParts) {
            val partId = "tg-${part.chat.id}-${part.messageId}"
            if (store.hasMessage(partId)) continue
            store.journal(partId, peer, inbox.unsupportedText(), noticeOnly = true, expectedAccount = account)
            store.pending().firstOrNull { it.messageId == partId }?.let { dispatchPending(it, account, input) }
        }

        val unsupported = inbox.isUnsupported(rawText,
            hasImages = directImages.isNotEmpty(), otherAttachments = kept.any { it.hasNonImageAttachment() })
        val images = if (unsupported) emptyList() else resolveImages(kept, directImages, peer, account)

        if (unsupported) {
            store.journal(
                messageId, peer, inbox.unsupportedText(), noticeOnly = true,
                expectedAccount = account, alsoHandled = alsoHandled,
            )
        } else if (images.isEmpty()) {
            if (rawText.isBlank()) return true
            // Skip bare `/start` pairing echoes once already paired.
            if (TelegramApi.extractStartPayload(rawText) != null || rawText == "/start") return true
            val replyTo = inbox.textReplyTo(askId, rawText, quotesMessage = quotesMessage)
            store.journal(
                messageId, peer, rawText, replyTo,
                expectedAccount = account,
                requireMatchingAsk = false,
                sourceImages = emptyList(),
                alsoHandled = alsoHandled,
            )
        } else {
            try {
                val files = imageFiles ?: throw IOException("Image storage unavailable")
                files.receive(account.botToken, peer, images) { stored ->
                    if (!current(account, input)) return@receive false
                    if (askId != null && inbox.inputAskId(peer.threadId) != askId) {
                        store.acknowledge(messageId, account, alsoHandled)
                        return@receive false
                    }
                    val composed = AttachmentLines.composeBytes(rawText, stored.map { it.path to it.bytes })
                    store.journal(
                        messageId, peer, composed, askId,
                        expectedAccount = account,
                        requireMatchingAsk = askId != null,
                        sourceImages = if (directImages.isEmpty()) emptyList() else stored,
                        alsoHandled = alsoHandled,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!current(account, input)) return false
                store.journal(
                    messageId, peer, imageFailureText(), noticeOnly = true,
                    expectedAccount = account, alsoHandled = alsoHandled,
                )
            }
        }
        if (!current(account, input)) return false
        store.pending().firstOrNull { it.messageId == messageId }?.let { dispatchPending(it, account, input) }
        return true
    }

    /** [body] 是去掉群里的 @Mika 之后的那段;引用了别人的消息时把那段接在后面。 */
    private fun composePromptText(body: String, quoted: String?): String =
        if (quoted.isNullOrBlank()) body else if (body.isBlank()) quoted else "$body\n\n[Quoted: $quoted]"

    private fun resolveImages(
        parts: List<TelegramMessage>,
        direct: List<TelegramImageSource>,
        peer: ChannelPeer,
        account: TelegramAccount,
    ): List<TelegramImageSource> {
        if (direct.isNotEmpty()) return direct
        val replied = parts.firstNotNullOfOrNull { it.replyToMessage } ?: return emptyList()
        directImageOf(replied)?.let { return listOf(it) }
        val repliedId = "tg-${replied.chat.id}-${replied.messageId}"
        return store.sourceImages(peer, account, repliedId).orEmpty()
    }

    private fun directImageOf(message: TelegramMessage): DownloadTelegramImage? {
        val largest = message.photo?.maxByOrNull { it.width * it.height }
        if (largest != null) return DownloadTelegramImage(largest.fileId, "jpg")
        val doc = message.document ?: return null
        val mime = doc.mimeType.orEmpty().lowercase()
        if (!mime.startsWith("image/")) return null
        val ext = mime.substringAfter("image/").substringBefore(';').ifBlank { "jpg" }
        return DownloadTelegramImage(doc.fileId, if (ext == "jpeg") "jpg" else ext)
    }

    /** 群里那一轮回到群里,私聊回到主人的私聊。 */
    private fun chatOf(peer: ChannelPeer, account: TelegramAccount): Long = peer.group?.toLong() ?: account.ownerChatId

    private fun current(account: TelegramAccount, input: ChannelInputSink) =
        store.account() == account && sink === input && store.enabled()

    private suspend fun dispatchPending(pending: PendingTelegramMessage, account: TelegramAccount, input: ChannelInputSink) {
        if (!current(account, input) || !store.accepts(pending.peer, account)) return
        inbox.dispatch(pending, input, acknowledge = { if (current(account, input)) store.acknowledge(pending.messageId, account) })
    }

    companion object {
        const val ID = "telegram"
        private const val TAG = "MikaTelegram"
        /** 相册最后一张之后等多久再看有没有余下的几张:相册的几条几乎同时到,只是可能分在两批里。 */
        private const val ALBUM_SETTLE_MS = 500L
        /** 最多再看几次:余下的几张一直不来时也别把这一轮拖太久。 */
        private const val ALBUM_SETTLE_ROUNDS = 3
    }
}
