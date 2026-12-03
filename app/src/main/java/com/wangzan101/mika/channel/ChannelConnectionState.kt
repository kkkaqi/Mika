package com.wangzan101.mika.channel

/**
 * 机器人类渠道(Discord,以及之后接上来的 Slack)的连接状态,设置页按它显示。
 * 微信、Telegram 各有一份同样五种状态的类型,沿用不动。
 */
sealed interface ChannelConnectionState {
    data object Off : ChannelConnectionState
    /** 没绑定,或凭证被撤销/作废:要重新绑定才能再收消息。 */
    data object NeedsBinding : ChannelConnectionState
    data object Connecting : ChannelConnectionState
    data object Connected : ChannelConnectionState
    data class Failed(val message: String) : ChannelConnectionState
}
