package com.wangzan101.mika.telegram

import com.wangzan101.mika.core.cap.telegram.TelegramAccount
import com.wangzan101.mika.core.cap.telegram.TelegramApi
import com.wangzan101.mika.core.run.ChannelInput
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.RunDeliveryIds
import com.wangzan101.mika.core.run.SendOutcome
import com.wangzan101.mika.channel.ChannelGroupPolicy
import com.wangzan101.mika.settings.KeyCipher
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TelegramStoreAndChannelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val texts = com.wangzan101.mika.i18n.ChineseTexts()

    private lateinit var server: MockWebServer
    private lateinit var store: TelegramStore
    private lateinit var channel: TelegramChannel

    private val passThroughCipher = object : KeyCipher {
        override fun encrypt(plain: ByteArray): ByteArray = plain
        override fun decrypt(cipher: ByteArray): ByteArray = cipher
    }

    private val testAccount = TelegramAccount(
        botToken = "123456:ABCdefGHIjklMNOpqrsTUVwxyz",
        botId = 123456L,
        botUsername = "mika_test_bot",
        botName = "Mika",
        ownerUserId = 777L,
        ownerChatId = 777L,
        ownerUsername = "owner",
        ownerDisplayName = "Owner",
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        store = TelegramStore(tmp.newFolder("tg"), passThroughCipher)
        val api = TelegramApi(OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))
        channel = TelegramChannel(store, api, log = {})
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `unlock grant fails closed across rebind and disable`() {
        store.saveAccount(testAccount)
        store.setEnabled(true)
        val peer = store.messagePeer(testAccount)!!
        assertFalse(store.canUnlock(peer))

        store.setUnlockAllowed(true)
        assertTrue(store.canUnlock(peer))

        // Disabling receiving immediately revokes unlock permission
        store.setEnabled(false)
        assertFalse(store.canUnlock(peer))

        // Re-binding a different owner revokes unlock grant
        store.setEnabled(true)
        store.setUnlockAllowed(true)
        assertTrue(store.canUnlock(peer))
        store.saveAccount(testAccount.copy(ownerUserId = 888L, ownerChatId = 888L))
        assertFalse(store.canUnlock(peer))
    }

    @Test
    fun `channel accepts private owner messages and ignores strangers and groups`() = runBlocking {
        store.saveAccount(testAccount)
        store.setEnabled(true)

        val received = mutableListOf<ChannelInput.Text>()
        val reg = channel.start(object : ChannelInputSink {
            override suspend fun receive(input: ChannelInput) {
                if (input is ChannelInput.Text) received += input
            }
        })

        server.enqueue(
            MockResponse().setBody(
                """{
                    "ok": true,
                    "result": [
                        {"update_id": 10, "message": {"message_id": 1, "from": {"id": 999, "is_bot": false}, "chat": {"id": 999, "type": "private"}, "text": "stranger"}},
                        {"update_id": 11, "message": {"message_id": 2, "from": {"id": 777, "is_bot": false}, "chat": {"id": -100, "type": "group"}, "text": "group msg"}},
                        {"update_id": 12, "message": {"message_id": 3, "from": {"id": 777, "is_bot": false}, "chat": {"id": 777, "type": "private"}, "text": "/start PAIR123"}},
                        {"update_id": 13, "message": {"message_id": 4, "from": {"id": 777, "is_bot": false}, "chat": {"id": 777, "type": "private"}, "text": "check my schedule"}}
                    ]
                }""",
            ),
        )

        channel.pollOnce()
        assertEquals(1, received.size)
        assertEquals("check my schedule", received[0].text)
        assertEquals(14L, store.offset())

        server.enqueue(MockResponse().setBody("""{"ok":true,"result":{"message_id":5,"chat":{"id":777,"type":"private"}}}"""))
        val outcome = channel.send(received[0].peer, Delivery.Result("r1", received[0].peer.threadId, "All clear"))
        assertEquals(SendOutcome.Delivered, outcome)
        reg.close()
    }

    @Test
    fun `owner's voice and file get one unsupported notice while strangers stay ignored`() = runBlocking {
        store.saveAccount(testAccount)
        store.setEnabled(true)
        val received = mutableListOf<ChannelInput>()
        val notices = mutableListOf<Delivery.Notice>()
        val api = TelegramApi(OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))
        val channel = TelegramChannel(store, api, log = {}, reportImageFailure = { _, n -> notices += n })
        val reg = channel.start(ChannelInputSink { received += it })
        server.enqueue(
            MockResponse().setBody(
                """{
                    "ok": true,
                    "result": [
                        {"update_id": 20, "message": {"message_id": 1, "from": {"id": 999, "is_bot": false}, "chat": {"id": 999, "type": "private"}, "voice": {"file_id": "v0"}}},
                        {"update_id": 21, "message": {"message_id": 2, "from": {"id": 777, "is_bot": false}, "chat": {"id": 777, "type": "private"}, "voice": {"file_id": "v1"}}},
                        {"update_id": 22, "message": {"message_id": 3, "from": {"id": 777, "is_bot": false}, "chat": {"id": 777, "type": "private"}, "caption": "summarize", "document": {"file_id": "d1", "mime_type": "application/pdf"}}}
                    ]
                }""",
            ),
        )
        channel.pollOnce()
        assertTrue(received.isEmpty())
        assertEquals(listOf("这类消息暂不支持，请发文字或图片。", "这类消息暂不支持，请发文字或图片。"), notices.map { it.text })
        assertTrue(store.pending().isEmpty())
        reg.close()
    }

    @Test
    fun `result and ask go out as new messages and delete their own run's placeholder`() = runBlocking {
        store.saveAccount(testAccount)
        store.setEnabled(true)
        val peer = store.messagePeer(testAccount)!!
        fun sent(id: Int) = MockResponse().setBody("""{"ok":true,"result":{"message_id":$id,"chat":{"id":777,"type":"private"}}}""")

        // 同一对话里两件任务先后登记,各有一条占位
        server.enqueue(sent(101)); server.enqueue(sent(102))
        channel.send(peer, Delivery.Notice(RunDeliveryIds.accepted("run-1"), peer.threadId, "Mika is thinking…"))
        channel.send(peer, Delivery.Notice(RunDeliveryIds.accepted("run-2"), peer.threadId, "Mika is thinking…"))
        server.takeRequest(); server.takeRequest()

        // 第一件的结果:新发一条,再删第一件自己的占位(101),不是后登记的 102
        server.enqueue(sent(103)); server.enqueue(MockResponse().setBody("""{"ok":true,"result":true}"""))
        assertEquals(SendOutcome.Delivered, channel.send(peer, Delivery.Result(RunDeliveryIds.result("run-1"), peer.threadId, "Done!")))
        val result = server.takeRequest()
        assertTrue(result.path!!.endsWith("/sendMessage"))
        assertTrue(result.body.readUtf8().contains("Done!"))
        val delete = server.takeRequest()
        assertTrue(delete.path!!.endsWith("/deleteMessage"))
        assertTrue(delete.body.readUtf8().contains("\"message_id\":101"))

        // 第二件的提问同样新发,删 102;删不掉也算送达
        server.enqueue(sent(104))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"ok":false,"error_code":400,"description":"message can't be deleted"}"""))
        assertEquals(SendOutcome.Delivered, channel.send(peer,
            Delivery.Ask(RunDeliveryIds.ask("run-2", "a1"), peer.threadId, "ask-1", Delivery.Ask.Kind.Input, "Which one?")))
        assertTrue(server.takeRequest().path!!.endsWith("/sendMessage"))
        val askDelete = server.takeRequest()
        assertTrue(askDelete.path!!.endsWith("/deleteMessage"))
        assertTrue(askDelete.body.readUtf8().contains("\"message_id\":102"))

        // 占位已取走:同一任务之后的结果只新发,不再删
        server.enqueue(sent(105))
        channel.send(peer, Delivery.Result(RunDeliveryIds.result("run-2"), peer.threadId, "Final"))
        assertTrue(server.takeRequest().path!!.endsWith("/sendMessage"))
        assertEquals(7, server.requestCount)
    }

    private fun groupUpdates(first: Int) = MockResponse().setBody(
        """{
            "ok": true,
            "result": [
                {"update_id": $first, "message": {"message_id": 1, "from": {"id": 777, "is_bot": false}, "chat": {"id": -100, "type": "supergroup"}, "text": "@Mika_Test_Bot check battery"}},
                {"update_id": ${first + 1}, "message": {"message_id": 2, "from": {"id": 999, "is_bot": false}, "chat": {"id": -100, "type": "supergroup"}, "text": "@mika_test_bot hi"}},
                {"update_id": ${first + 2}, "message": {"message_id": 3, "from": {"id": 999, "is_bot": false}, "chat": {"id": -100, "type": "supergroup"}, "text": "random chat"}},
                {"update_id": ${first + 3}, "message": {"message_id": 4, "from": {"id": 999, "is_bot": false}, "chat": {"id": -100, "type": "supergroup"}, "text": "and this?", "reply_to_message": {"message_id": 9, "from": {"id": 123456, "is_bot": true}, "chat": {"id": -100, "type": "supergroup"}, "text": "earlier answer"}}}
            ]
        }""",
    )

    @Test
    fun `groups stay ignored and unsaved until the toggle is on`() = runBlocking {
        store.saveAccount(testAccount)
        store.setEnabled(true)
        val received = mutableListOf<ChannelInput>()
        val reg = channel.start(ChannelInputSink { received += it })
        server.enqueue(groupUpdates(30))
        channel.pollOnce()
        assertTrue(received.isEmpty())
        assertTrue(store.pending().isEmpty())
        reg.close()
    }

    @Test
    fun `group mentions reply in the group and each sender gets their own conversation`() = runBlocking {
        store.saveAccount(testAccount)
        store.setEnabled(true)
        store.groups.set(ChannelGroupPolicy(allowGroupMentions = true, allowAnyone = true))
        val received = mutableListOf<ChannelInput.Text>()
        val reg = channel.start(ChannelInputSink { if (it is ChannelInput.Text) received += it })
        server.enqueue(groupUpdates(40))
        channel.pollOnce()

        // 没 @ 的那条不收;@ 了的、回复机器人的收下,去掉 @ 标记
        assertEquals(listOf("check battery", "hi"), received.take(2).map { it.text })
        assertTrue(received[2].text, received[2].text.startsWith("and this?"))
        assertTrue(received.all { it.peer.group == "-100" })
        val owner = received[0].peer
        val stranger = received[1].peer
        assertEquals("777", owner.peerId)
        assertEquals("999", stranger.peerId)
        assertTrue(owner.threadId != stranger.threadId)
        assertEquals(stranger.threadId, received[2].peer.threadId)

        // 回复发回群里,不发到主人的私聊
        server.enqueue(MockResponse().setBody("""{"ok":true,"result":{"message_id":50,"chat":{"id":-100,"type":"supergroup"}}}"""))
        assertEquals(SendOutcome.Delivered, channel.send(stranger, Delivery.Result("r1", stranger.threadId, "Hello")))
        val sent = generateSequence { server.takeRequest() }.first { it.path!!.endsWith("/sendMessage") }
        assertTrue(sent.body.readUtf8().contains("\"chat_id\":-100"))
        reg.close()
    }

    @Test
    fun `owner-only group mode ignores everyone else`() = runBlocking {
        store.saveAccount(testAccount)
        store.setEnabled(true)
        store.groups.set(ChannelGroupPolicy(allowGroupMentions = true))
        val received = mutableListOf<ChannelInput.Text>()
        val reg = channel.start(ChannelInputSink { if (it is ChannelInput.Text) received += it })
        server.enqueue(groupUpdates(50))
        channel.pollOnce()
        assertEquals(listOf("777"), received.map { it.peer.peerId })
        reg.close()
    }

    /** 群消息记进收件簿之后、任务侧确认之前进程被杀，随后主人关掉群聊开关：这几条不再收，但也不能卡住每一次轮询。 */
    @Test
    fun `pending group messages that are no longer accepted are dropped instead of stalling every poll`() = runBlocking {
        store.saveAccount(testAccount)
        store.setEnabled(true)
        store.groups.set(ChannelGroupPolicy(allowGroupMentions = true, allowAnyone = true))
        // 收件口收下了、任务侧还没确认:收件簿里留着三条
        val first = channel.start(ChannelInputSink { })
        server.enqueue(groupUpdates(60))
        channel.pollOnce()
        assertEquals(3, store.pending().size)
        first.close()

        // 之后主人关掉群聊开关,重新开始监听;主人的私信在这之后到了
        store.groups.set(ChannelGroupPolicy())
        val received = mutableListOf<ChannelInput>()
        val second = channel.start(ChannelInputSink { received += it })
        server.enqueue(
            MockResponse().setBody(
                """{"ok":true,"result":[{"update_id":70,"message":{"message_id":7,"from":{"id":777,"is_bot":false},"chat":{"id":777,"type":"private"},"text":"check my schedule"}}]}""",
            ),
        )
        val updates = channel.pollOnce()
        assertEquals(1, updates?.size)
        assertEquals(listOf("check my schedule"), received.map { (it as ChannelInput.Text).text })
        // 收件簿里只剩刚收到的这条私信,群里的三条不在了
        assertEquals(listOf("check my schedule"), store.pending().map { it.text })
        second.close()
    }

    @Test
    fun `turning off anyone keeps the owner's pending group messages and drops the others`() = runBlocking {
        store.saveAccount(testAccount)
        store.setEnabled(true)
        store.groups.set(ChannelGroupPolicy(allowGroupMentions = true, allowAnyone = true))
        val first = channel.start(ChannelInputSink { })
        server.enqueue(groupUpdates(80))
        channel.pollOnce()
        assertEquals(listOf("777", "999", "999"), store.pending().map { it.peer.peerId })
        first.close()

        store.groups.set(ChannelGroupPolicy(allowGroupMentions = true))
        val received = mutableListOf<ChannelInput.Text>()
        val second = channel.start(ChannelInputSink { if (it is ChannelInput.Text) received += it })
        server.enqueue(MockResponse().setBody("""{"ok":true,"result":[]}"""))
        channel.pollOnce()
        // 主人的那条照常交给任务(还没确认),别人的两条确认丢弃
        assertEquals(listOf("777"), received.map { it.peer.peerId })
        assertEquals(listOf("777"), store.pending().map { it.peer.peerId })
        second.close()
    }

    @Test
    fun `a bare group mention with nothing attached is ignored without an unsupported notice`() = runBlocking {
        store.saveAccount(testAccount)
        store.setEnabled(true)
        store.groups.set(ChannelGroupPolicy(allowGroupMentions = true))
        val received = mutableListOf<ChannelInput.Text>()
        val notices = mutableListOf<Delivery.Notice>()
        val api = TelegramApi(OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))
        val channel = TelegramChannel(store, api, log = {}, reportImageFailure = { _, n -> notices += n })
        val reg = channel.start(ChannelInputSink { if (it is ChannelInput.Text) received += it })
        server.enqueue(
            MockResponse().setBody(
                """{
                    "ok": true,
                    "result": [
                        {"update_id": 60, "message": {"message_id": 1, "from": {"id": 777, "is_bot": false}, "chat": {"id": -100, "type": "supergroup"}, "text": "@mika_test_bot"}},
                        {"update_id": 61, "message": {"message_id": 2, "from": {"id": 777, "is_bot": false}, "chat": {"id": -100, "type": "supergroup"}, "text": "@mika_test_bot", "reply_to_message": {"message_id": 9, "from": {"id": 999, "is_bot": false}, "chat": {"id": -100, "type": "supergroup"}, "text": "look at this"}}}
                    ]
                }""",
            ),
        )
        channel.pollOnce()
        // 只 @ 了一下什么也没带:不回「暂不支持」,也不落盘;@ 的同时引用了别人的消息,照常收下引用的内容
        assertTrue(notices.map { it.text }.toString(), notices.isEmpty())
        assertEquals(listOf("look at this"), received.map { it.text })
        assertEquals(62L, store.offset())
        reg.close()
    }
}
