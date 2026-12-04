package com.wangzan101.mika.core.cap.telegram

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TelegramApiTest {
    private lateinit var server: MockWebServer
    private lateinit var api: TelegramApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = TelegramApi(OkHttpClient(), baseUrl = server.url("/").toString().trimEnd('/'))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `sanitizeToken strips whitespace and optional bot prefix`() {
        assertEquals("123456:ABCdefGHIjklMNOpqrsTUVwxyz", TelegramApi.sanitizeToken("  bot123456:ABCdefGHIjklMNOpqrsTUVwxyz  "))
        assertEquals("123456:ABCdefGHIjklMNOpqrsTUVwxyz", TelegramApi.sanitizeToken("123456:ABCdefGHIjklMNOpqrsTUVwxyz"))
        assertTrue(TelegramApi.isValidTokenFormat("123456:ABCdefGHIjklMNOpqrsTUVwxyz"))
        assertFalse(TelegramApi.isValidTokenFormat("not-a-token"))
    }

    @Test
    fun `extractStartPayload parses start command variants`() {
        assertEquals("PAIR123", TelegramApi.extractStartPayload("/start PAIR123"))
        assertEquals("PAIR123", TelegramApi.extractStartPayload("/start@mika_test_bot PAIR123"))
        assertNull(TelegramApi.extractStartPayload("/start"))
        assertNull(TelegramApi.extractStartPayload("hello world"))
    }

    @Test
    fun `splitTelegramText chunks cleanly within 4096 char limit`() {
        val longText = buildString {
            repeat(120) { i -> append("Line $i with some sample words to test chunking.\n") }
        }
        val chunks = TelegramApi.splitTelegramText(longText, maxLen = 500)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 500 })
        assertTrue(chunks.first().startsWith("Line 0"))
        assertTrue(chunks.last().contains("Line 119"))
    }

    @Test
    fun `splitTelegramText keeps a surrogate pair in one chunk`() {
        // No newline or space to break at, and the emoji straddles the hard cut at maxLen.
        val text = "中".repeat(4095) + "😀" + "文"
        val chunks = TelegramApi.splitTelegramText(text)
        assertEquals(listOf("中".repeat(4095), "😀文"), chunks)
    }

    @Test
    fun `getMe parses bot info`() = runBlocking {
        server.enqueue(
            MockResponse().setBody("""{"ok":true,"result":{"id":42,"username":"mika_demo_bot","first_name":"Mika"}}"""),
        )
        val info = api.getMe("123456:ABCdefGHIjklMNOpqrsTUVwxyz")
        assertEquals(42L, info.id)
        assertEquals("mika_demo_bot", info.username)
        assertEquals("Mika", info.firstName)
        val req = server.takeRequest()
        assertEquals("/bot123456:ABCdefGHIjklMNOpqrsTUVwxyz/getMe", req.path)
    }

    @Test
    fun `sendMessage splits oversized messages into multiple requests`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true,"result":{"message_id":1,"chat":{"id":99,"type":"private"}}}"""))
        server.enqueue(MockResponse().setBody("""{"ok":true,"result":{"message_id":2,"chat":{"id":99,"type":"private"}}}"""))
        val big = "a".repeat(4096) + " b".repeat(50)
        api.sendMessage("123456:ABCdefGHIjklMNOpqrsTUVwxyz", 99L, big)
        assertEquals(2, server.requestCount)
    }

    /** token 被拒(401/404)不管错误体能不能解析都算失效;别的错误码和网络错误不算。 */
    @Test
    fun `revoked token is recognized from both error shapes`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"ok":false,"error_code":401,"description":"Unauthorized"}"""))
        server.enqueue(MockResponse().setResponseCode(404).setBody("not json"))
        server.enqueue(MockResponse().setResponseCode(409).setBody("""{"ok":false,"error_code":409,"description":"Conflict"}"""))
        server.enqueue(MockResponse().setResponseCode(502).setBody("bad gateway"))
        val errors = List(4) { runCatching { api.getUpdatesCancellable("123456:ABCdefGHIjklMNOpqrsTUVwxyz", 0) }.exceptionOrNull()!! }
        assertEquals(listOf(true, true, false, false), errors.map { it.isRevokedToken() })
        assertEquals(false, java.io.IOException("offline").isRevokedToken())
    }
}
