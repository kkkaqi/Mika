package com.wangzan101.mika.discord

import com.wangzan101.mika.core.cap.discord.DiscordApi
import com.wangzan101.mika.core.cap.discord.DiscordAttachment
import com.wangzan101.mika.core.cap.discord.DiscordMessage
import com.wangzan101.mika.core.cap.discord.DiscordReferencedMessage
import com.wangzan101.mika.core.cap.discord.DiscordUser
import com.wangzan101.mika.core.run.ChannelInput
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.settings.KeyCipher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class DiscordStoreAndChannelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val passthroughCipher = object : KeyCipher {
        override fun encrypt(plain: ByteArray) = plain
        override fun decrypt(data: ByteArray) = data
    }

    private val owner = DiscordUser("owner1", "alice")
    private val peer = ChannelPeer(DiscordChannel.ID, "owner1", "dm1")

    private fun sampleAccount() = DiscordAccount(
        botToken = "token",
        botUserId = "bot1",
        botUsername = "mika_bot",
        botDisplayName = "Mika",
        applicationId = "app1",
        ownerUserId = "owner1",
        ownerUsername = "alice",
        dmChannelId = "dm1",
        enabled = true,
    )

    private fun images(fail: Boolean) = object : DiscordImages {
        override suspend fun saveIncoming(message: DiscordMessage, peer: ChannelPeer, maxBytes: Long): List<SavedDiscordImage> =
            if (fail) throw IOException("too large") else listOf(SavedDiscordImage("/workspace/inbox/discord_${message.id}.png", 10L))
        override suspend fun verify(peer: ChannelPeer, image: Delivery.Image) = false
        override suspend fun read(peer: ChannelPeer, image: Delivery.Image) = ByteArray(0)
    }

    private class Harness(val store: DiscordStore, val channel: DiscordChannel) {
        val received = mutableListOf<ChannelInput>()
        val notices = mutableListOf<Delivery.Notice>()
    }

    private fun harness(ask: Delivery.Ask? = null, failImages: Boolean = false): Harness {
        val store = DiscordStore(tmp.newFolder(), passthroughCipher).apply { saveAccount(sampleAccount()) }
        lateinit var h: Harness
        val channel = DiscordChannel(
            DiscordApi(OkHttpClient()), store, images(failImages), { 1024L }, { "images failed" },
            activeAsk = { ask },
            reportImageFailure = { _, notice -> h.notices += notice },
        )
        h = Harness(store, channel)
        channel.start(ChannelInputSink { h.received += it })
        return h
    }

    private fun dm(id: String, text: String, quote: String? = null, image: Boolean = false) = DiscordMessage(
        id = id,
        channelId = "dm1",
        author = owner,
        content = text,
        attachments = if (image) listOf(DiscordAttachment("a$id", "photo.png", 10L, "https://cdn.example/photo.png", contentType = "image/png")) else emptyList(),
        referencedMessage = quote?.let { DiscordReferencedMessage("q$id", it) },
    )

    @Test fun storePersistsAccountUnlockGrantAndDeduplicatesMessages() {
        val dir = tmp.newFolder()
        val store = DiscordStore(dir, passthroughCipher)
        assertNull(store.current())
        assertFalse(store.canUnlock(peer))

        store.saveAccount(sampleAccount())
        assertTrue(store.isOwner("owner1", "dm1"))
        assertFalse(store.isOwner("other", "dm1"))
        assertFalse(store.isOwner("owner1", "other_dm"))

        store.setUnlockAllowed(true)
        assertTrue(store.canUnlock(peer))
        assertFalse(store.canUnlock(ChannelPeer(DiscordChannel.ID, "other", "dm1")))
        assertFalse(store.canUnlock(ChannelPeer("wechat", "owner1", "dm1")))

        assertNotNull(store.journal("m1", peer, "hello"))
        assertNull(store.journal("m1", peer, "hello"))
        store.acknowledge("m1")
        assertTrue(store.hasMessage("m1"))

        val reloaded = DiscordStore(dir, passthroughCipher)
        assertNotNull(reloaded.current())
        assertTrue(reloaded.canUnlock(peer))
        assertTrue(reloaded.hasMessage("m1"))

        // 关掉接收后不再解锁
        reloaded.setEnabled(false)
        assertFalse(reloaded.canUnlock(peer))
    }

    @Test fun channelFiltersNonOwnerAndRoutesQuotedAndStopMessages() = runTest {
        val h = harness()
        h.channel.handleIncoming(DiscordMessage("m1", "dm1", null, DiscordUser("stranger", "bob"), "hello"))
        h.channel.handleIncoming(DiscordMessage("m2", "dm1", "guild1", owner, "hello"))
        h.channel.handleIncoming(dm("m3", "!pair ABC123"))
        assertTrue(h.received.isEmpty())

        h.channel.handleIncoming(dm("m4", "summarize this", quote = "old text"))
        h.channel.handleIncoming(dm("m4", "summarize this"))
        h.channel.handleIncoming(dm("m5", "/stop"))

        assertEquals(2, h.received.size)
        assertEquals("> old text\n\nsummarize this", (h.received[0] as ChannelInput.Text).text)
        assertEquals("/stop", (h.received[1] as ChannelInput.Text).text)
    }

    /** 任务在等回答时,私信里的回复要带上提问编号,网关才会当回答;没引用的「停止」不带,停整条线。 */
    @Test fun replyWhileAskIsOpenCarriesAskIdExceptBareStop() = runTest {
        val h = harness(ask = Delivery.Ask("d1", "dm1", "ask-1", Delivery.Ask.Kind.Input, "Which one?"))
        h.channel.handleIncoming(dm("m1", "the blue one"))
        h.channel.handleIncoming(dm("m2", "stop"))
        h.channel.handleIncoming(dm("m3", "stop", quote = "Which one?"))
        h.channel.handleIncoming(dm("m4", "this", image = true))

        val texts = h.received.map { it as ChannelInput.Text }
        assertEquals(listOf("ask-1", null, "ask-1", "ask-1"), texts.map { it.replyToAskId })
        assertEquals(listOf(false, false, false, true), texts.map { it.requireMatchingAsk })
    }

    @Test fun confirmAskIsNotAnsweredByChat() = runTest {
        val h = harness(ask = Delivery.Ask("d1", "dm1", "ask-1", Delivery.Ask.Kind.Confirm, "Pay?"))
        h.channel.handleIncoming(dm("m1", "yes"))
        assertNull((h.received.single() as ChannelInput.Text).replyToAskId)
    }

    /** 图片收不下来:只回一条提示并确认,不把提示当成用户的话起任务。 */
    @Test fun imageFailureSendsNoticeAndNeverStartsTask() = runTest {
        val h = harness(failImages = true)
        h.channel.handleIncoming(dm("m1", "look at this", image = true))

        assertTrue(h.received.isEmpty())
        assertEquals("images failed", h.notices.single().text)
        assertTrue(h.store.hasMessage("m1"))
        assertTrue(h.store.pending().isEmpty())
    }

    @Test fun unacknowledgedMessagesAreReplayedAfterReconnect() = runTest {
        val h = harness()
        h.channel.handleIncoming(dm("m1", "first"))
        h.channel.replayPending()
        assertEquals(listOf("m1", "m1"), h.received.map { (it as ChannelInput.Text).messageId })

        h.channel.acknowledge("m1")
        h.channel.replayPending()
        assertEquals(2, h.received.size)
    }
}
