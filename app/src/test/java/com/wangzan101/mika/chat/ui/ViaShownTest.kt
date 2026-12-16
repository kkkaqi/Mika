package com.wangzan101.mika.chat.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** 气泡里的「经 …」只在来源换了的那一句写:同一个 AI 连着说只写第一句,中间在 Mika 里打过一句后它再说时再写。 */
class ViaShownTest {
    private fun desk(goal: String, via: String? = null) =
        Exchange(goal, emptyList(), ExchangeStatus.Done("好", null), live = false, deskReply = "好", via = via)

    @Test
    fun writtenOnlyWhereTheSourceChanges() {
        val list = listOf(
            desk("帮我订高铁", "Claude"),
            desk("要二等座", "Claude"),
            desk("", null), // 汇报那一轮没有用户的话,不算换了来源
            desk("再加一张", "Claude"),
            desk("要靠窗的"),
            desk("付好了", "Claude"),
            desk("顺便看下天气", "Today"),
        )
        assertEquals(listOf("Claude", null, null, null, null, "Claude", "Today"), list.indices.map { viaShown(list, it) })
    }
}
