package com.wangzan101.mika.channel

import com.wangzan101.mika.core.run.ChannelCommands
import com.wangzan101.mika.core.run.ChannelInput
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import kotlinx.serialization.Serializable

/** 渠道收件箱里一条记下了、还没确认的消息。各渠道的存档共用这一种记录。 */
@Serializable
data class PendingChannelMessage(
    val messageId: String,
    val peer: ChannelPeer,
    val text: String,
    val replyToAskId: String? = null,
    /** 图片没收下来:只回一条提示,不起任务(不能让任务带着缺了的图开跑)。 */
    val imageFailure: Boolean = false,
    /** Null identifies journal records written before image replies were marked explicitly. */
    val requireMatchingAsk: Boolean? = null,
)

/**
 * 远程渠道收消息的通用规则,微信、Telegram、Discord 都按这里走:
 * - 任务正在等用户回答时,新消息带上那个提问的编号,网关才会把它当作回答而不是新任务;
 * - 没引用回复的纯「停止」不带编号,让它停掉整条线;
 * - 带图的消息在收图前后提问换了,就只确认收下,不当回答;
 * - 图片收不下来的消息只回一条 [Delivery.Notice] 再确认,不起任务。
 */
class ChannelInbox(
    private val channelId: String,
    private val activeAsk: (String) -> Delivery.Ask?,
    private val reportImageFailure: suspend (ChannelPeer, Delivery.Notice) -> Unit,
) {
    /** 这条线上正在等用户输入的提问编号;确认类提问不算(远程渠道不做确认)。 */
    fun inputAskId(threadId: String): String? =
        activeAsk(threadId)?.takeIf { it.kind == Delivery.Ask.Kind.Input }?.askId

    /** 纯文字消息该带的提问编号。[quotesMessage]:用户是不是引用回复了某条消息。 */
    fun textReplyTo(askId: String?, text: String, quotesMessage: Boolean): String? =
        askId.takeUnless { !quotesMessage && ChannelCommands.isStop(text) }

    suspend fun dispatch(
        pending: PendingChannelMessage,
        sink: ChannelInputSink,
        acknowledge: () -> Unit,
        requireMatchingAsk: Boolean = pending.requireMatchingAsk ?: false,
    ) {
        if (pending.imageFailure) {
            val notice = Delivery.Notice(
                "$channelId:image-failed:${pending.peer.threadId}:${pending.messageId}",
                pending.peer.threadId,
                pending.text,
            )
            reportImageFailure(pending.peer, notice)
            acknowledge()
        } else {
            sink.receive(ChannelInput.Text(pending.peer, pending.messageId, pending.text, pending.replyToAskId, requireMatchingAsk))
        }
    }
}
