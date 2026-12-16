package com.wangzan101.mika.frontdesk

import com.wangzan101.mika.chat.ConversationStore
import com.wangzan101.mika.core.agent.DeskTurn
import com.wangzan101.mika.core.agent.Turn
import kotlinx.coroutines.Job
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PendingDeskRepliesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun firstReplyRemainsReadableAcrossTimeoutAndPersistence() {
        val store = ConversationStore(tmp.newFolder())
        val pending = PendingDeskReplies(store)
        val id = store.newConversation()
        val reply = Job()
        pending.track(id, store.epoch(id), reply)
        assertFalse(store.exists(id))
        assertTrue(pending.available(id))
        store.append(id, Turn("question", "answer", DeskTurn.STATUS))
        reply.complete()
        assertTrue(pending.available(id))
    }

    @Test fun completingOneOfTwoJobsDoesNotForgetTheOther() {
        val store = ConversationStore(tmp.newFolder())
        val pending = PendingDeskReplies(store)
        val first = Job()
        val second = Job()
        pending.track("c", store.epoch("c"), first)
        pending.track("c", store.epoch("c"), second)
        first.cancel()
        assertTrue(pending.available("c"))
        second.cancel()
        assertFalse(pending.available("c"))
    }

    @Test fun deletionInvalidatesOnlyTheOldGeneration() {
        val store = ConversationStore(tmp.newFolder())
        val pending = PendingDeskReplies(store)
        val old = Job()
        pending.track("c", store.epoch("c"), old)
        store.delete("c")
        assertFalse(pending.available("c"))
        val next = Job()
        pending.track("c", store.epoch("c"), next)
        old.complete()
        assertTrue(pending.available("c"))
        next.complete()
        assertFalse(pending.available("c"))
    }
}
