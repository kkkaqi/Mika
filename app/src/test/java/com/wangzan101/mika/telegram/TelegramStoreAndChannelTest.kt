package com.wangzan101.mika.telegram

import com.wangzan101.mika.core.cap.telegram.TelegramAccount
import com.wangzan101.mika.core.cap.telegram.TelegramApi
import com.wangzan101.mika.core.run.ChannelInput
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.SendOutcome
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
}
