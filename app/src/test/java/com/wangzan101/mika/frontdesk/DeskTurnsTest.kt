package com.wangzan101.mika.frontdesk

import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.core.agent.DeskTurn
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.frontdesk.DeskBrain
import com.wangzan101.mika.core.frontdesk.DeskLedger
import com.wangzan101.mika.core.frontdesk.DeskTaskPort
import com.wangzan101.mika.core.frontdesk.DeskToolExecutor
import com.wangzan101.mika.core.frontdesk.DispatchOutcome
import com.wangzan101.mika.core.frontdesk.ReplyContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 前台一轮(聊天页和外部入口共用的那一份)。 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeskTurnsTest {
    @get:Rule val tmp = TemporaryFolder()

    private object NoPort : DeskTaskPort {
        override fun dispatch(words: String, note: String, parentConversation: String, resultOf: String?) = DispatchOutcome.Failed("none")
        override fun state(taskId: String): StateFlow<TaskState>? = null
        override fun queuePosition(taskId: String): Int? = null
        override fun steer(taskId: String, words: String) = false
        override fun answer(taskId: String, words: String) = false
        override fun cancel(taskId: String) = false
    }

    private class SaysBrain(val words: String) : DeskBrain {
        val seeded = mutableListOf<List<Turn>>()
        override suspend fun reply(userText: String, ctx: ReplyContext) { ctx.say(words) }
        override suspend fun lateResult(name: String, result: JsonObject, ctx: ReplyContext) {}
        override suspend fun notice(text: String, ctx: ReplyContext) {}
        override fun remember(assistantText: String) {}
        override fun seed(prior: List<Turn>) { seeded += prior }
    }

    private fun TestScope.turns(store: ConversationStore) = DeskTurns(
        store, { id, words -> DeskToolExecutor(NoPort, DeskLedger(), words, { 0L }, id) }, { _, _ -> },
        backgroundScope, StandardTestDispatcher(testScheduler),
    )

    @Test fun everyEntryGetsTheSameLineSoOneConversationHasOneQueue() = runTest {
        val turns = turns(ConversationStore(tmp.newFolder()))
        assertSame(turns.line("c"), turns.line("c"))
        assertSame(turns.line("c").queue, turns.line("c").queue)
    }

    @Test fun deletingConversationInvalidatesPendingWritesEvenWhenTheIdIsReused() = runTest {
        val store = ConversationStore(tmp.newFolder())
        val turns = turns(store)
        val pending = turns.line("c")
        store.append("c", Turn("old", "", DeskTurn.STATUS))
        store.delete("c")
        pending.persist(Turn("late", "", DeskTurn.STATUS))
        assertEquals(false, store.exists("c"))

        store.append("c", Turn("scheduled", "", DeskTurn.STATUS))
        pending.persist(Turn("queued", "", DeskTurn.STATUS))
        turns.line("c").persist(Turn("new", "", DeskTurn.STATUS))
        assertEquals(listOf("scheduled", "new"), store.turns("c").map { it.userText })
    }

    @Test fun wordsFromAnotherAssistantAreStoredWithWhereTheyCameFrom() = runTest {
        val store = ConversationStore(tmp.newFolder())
        store.append("c", Turn("在 Mika 里说的", "好", DeskTurn.STATUS))
        val line = turns(store).line("c")
        val brain = SaysBrain("好的,我去查。")
        val outcome = line.queue.withLock { line.reply(brain, "帮我比较三款扫地机器人", "desk-1", 5L, object : DeskTurnSink {}, via = "Claude") }
        assertEquals("好的,我去查。", outcome.spoken)
        // 存下的按时刻排,这一轮按用户的话找
        val saved = store.turns("c").single { it.runId == "desk-1" }
        assertEquals("Claude", saved.via)
        assertEquals("帮我比较三款扫地机器人", saved.userText)
        assertEquals("好的,我去查。", saved.outcome)
        // 垫给前台的是存下的轮次,在 Mika 里说的也在
        assertEquals(listOf("在 Mika 里说的"), brain.seeded.single().map { it.userText })
    }

    /** 按步说话的前台:每一项是一步说的话(空串是这一步没开口)。 */
    private class RoundsBrain(val rounds: List<String>) : DeskBrain {
        override suspend fun reply(userText: String, ctx: ReplyContext) {
            rounds.forEachIndexed { i, words -> if (i > 0) ctx.nextRound(); if (words.isNotEmpty()) ctx.say(words) }
        }
        override suspend fun lateResult(name: String, result: JsonObject, ctx: ReplyContext) {}
        override suspend fun notice(text: String, ctx: ReplyContext) {}
        override fun remember(assistantText: String) {}
        override fun seed(prior: List<Turn>) {}
    }

    // 一轮只留一句回话:看到工具结果后又开口,就换掉前面几步说的;后面不开口,前面说的就是回话
    @Test fun aTurnKeepsTheWordsOfTheLastRoundThatSpoke() = runTest {
        val store = ConversationStore(tmp.newFolder())
        val line = turns(store).line("c")
        val live = mutableListOf<String>()
        val sink = object : DeskTurnSink { override suspend fun said(now: String) { live += now } }
        suspend fun turn(id: String, vararg rounds: String) =
            line.queue.withLock { line.reply(RoundsBrain(rounds.toList()), "看下我的主页", id, 1L, sink) }.spoken
        assertEquals("已经开始了:点「我」进主页,读昵称和数据。", turn("d1", "我来接着操作。", "", "已经开始了:点「我」进主页,读昵称和数据。"))
        assertEquals("好,我去查。", turn("d2", "好,我去查。", ""))
        assertEquals("已经开始了:点「我」进主页,读昵称和数据。", store.turns("c").single { it.runId == "d1" }.outcome)
        // 聊天页上同样是换掉,不是接在后面
        assertEquals("已经开始了:点「我」进主页,读昵称和数据。", live[1])
    }
}
