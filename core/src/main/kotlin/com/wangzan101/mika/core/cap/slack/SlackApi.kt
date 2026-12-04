package com.wangzan101.mika.core.cap.slack

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException

@Serializable
data class SlackBotIdentity(
    val url: String = "",
    val team: String = "",
    val user: String = "",
    @SerialName("team_id") val teamId: String = "",
    @SerialName("user_id") val userId: String = "",
    @SerialName("bot_id") val botId: String? = null,
)

@Serializable
data class SlackFile(
    val id: String = "",
    val name: String = "image.png",
    val mimetype: String = "",
    val size: Long = 0L,
    @SerialName("url_private_download") val urlPrivateDownload: String? = null,
    @SerialName("url_private") val urlPrivate: String? = null,
) {
    fun isImage(): Boolean {
        val ct = mimetype.lowercase()
        if (ct.startsWith("image/")) return true
        val lower = name.lowercase()
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
            lower.endsWith(".webp") || lower.endsWith(".gif")
    }
}

@Serializable
data class SlackMessage(
    val eventId: String,
    val channelId: String,
    val channelType: String,
    val userId: String,
    val teamId: String = "",
    val text: String = "",
    val ts: String = "",
    val threadTs: String? = null,
    val files: List<SlackFile> = emptyList(),
)

class SlackApiException(
    val errorCode: String,
    override val message: String,
) : IOException(message)

class SlackAuthException(
    val errorCode: String,
    message: String,
) : IOException(message)

class SlackSocketDisabledException(message: String) : IOException(message)

/** Slack Web API。[http] 由调用方按代理设置构造(见 SlackRuntime),这里不自己建客户端。 */
class SlackApi(
    private val http: OkHttpClient,
    private val baseUrl: String = DEFAULT_BASE_URL,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val formMedia = "application/x-www-form-urlencoded; charset=utf-8".toMediaType()
    private val octetMedia = "application/octet-stream".toMediaType()

    suspend fun authTest(rawBotToken: String): SlackBotIdentity = withContext(Dispatchers.IO) {
        val token = sanitizeToken(rawBotToken)
        val raw = postJson("$baseUrl/auth.test", token, "{}")
        json.decodeFromString(SlackBotIdentity.serializer(), raw)
    }

    suspend fun openSocketConnection(rawAppToken: String): String = withContext(Dispatchers.IO) {
        val token = sanitizeToken(rawAppToken)
        val raw = postJson("$baseUrl/apps.connections.open", token, "{}")
        val obj = json.parseToJsonElement(raw) as JsonObject
        obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw IOException("Slack apps.connections.open returned no WebSocket URL")
    }

    suspend fun postMessage(
        rawBotToken: String,
        channelId: String,
        text: String,
        threadTs: String? = null,
    ) = withContext(Dispatchers.IO) {
        val token = sanitizeToken(rawBotToken)
        val chunks = splitSlackText(text)
        chunks.forEachIndexed { idx, chunk ->
            val payload = buildJsonObject {
                put("channel", channelId)
                put("text", chunk)
                if (idx == 0 && !threadTs.isNullOrBlank()) {
                    put("thread_ts", threadTs)
                }
            }.toString()
            postJson("$baseUrl/chat.postMessage", token, payload)
        }
    }

    suspend fun uploadImage(
        rawBotToken: String,
        channelId: String,
        bytes: ByteArray,
        fileName: String,
        caption: String = "",
    ) = withContext(Dispatchers.IO) {
        val token = sanitizeToken(rawBotToken)
        val safeName = fileName.ifBlank { "image.jpg" }
        val formBody = "filename=${urlEncode(safeName)}&length=${bytes.size}"
        val req1 = Request.Builder()
            .url("$baseUrl/files.getUploadURLExternal")
            .header("Authorization", "Bearer $token")
            .post(formBody.toRequestBody(formMedia))
            .build()
        val res1 = json.parseToJsonElement(executeSlackCall(req1)) as JsonObject
        val uploadUrl = res1["upload_url"]?.jsonPrimitive?.contentOrNull
            ?: throw IOException("Missing upload_url from Slack")
        val fileId = res1["file_id"]?.jsonPrimitive?.contentOrNull
            ?: throw IOException("Missing file_id from Slack")

        val req2 = Request.Builder()
            .url(uploadUrl)
            .post(bytes.toRequestBody(octetMedia))
            .build()
        http.newCall(req2).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Slack binary upload failed (${r.code})")
        }

        val completePayload = buildJsonObject {
            put("files", buildJsonArray {
                add(buildJsonObject {
                    put("id", fileId)
                    put("title", safeName)
                })
            })
            put("channel_id", channelId)
            if (caption.isNotBlank()) put("initial_comment", caption.take(MAX_MESSAGE_CHARS))
        }.toString()
        postJson("$baseUrl/files.completeUploadExternal", token, completePayload)
    }

    suspend fun downloadPrivateFile(
        rawBotToken: String,
        url: String,
        maxBytes: Long = MAX_DOWNLOAD_BYTES,
    ): ByteArray = withContext(Dispatchers.IO) {
        val token = sanitizeToken(rawBotToken)
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IOException("Slack file download failed (${res.code})")
            val body = res.body ?: throw IOException("Empty Slack file body")
            val len = body.contentLength()
            if (len > maxBytes) throw IOException("Slack file exceeds limit ($len > $maxBytes)")
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            body.byteStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) throw IOException("Slack file exceeds limit ($total > $maxBytes)")
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        }
    }

    private suspend fun postJson(url: String, token: String, payload: String): String {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        return executeSlackCall(req)
    }

    private suspend fun executeSlackCall(req: Request): String {
        for (attempt in 0..1) {
            try {
                http.newCall(req).execute().use { res ->
                    if (res.code == 429 && attempt == 0) {
                        val waitSec = res.header("Retry-After")?.toLongOrNull()?.coerceIn(1L, 15L) ?: 2L
                        delay(waitSec * 1000L)
                        return@use
                    }
                    if (res.code == 401) throw SlackAuthException("invalid_auth", "Slack HTTP 401")
                    val raw = res.body?.string().orEmpty()
                    if (!res.isSuccessful) throw IOException("Slack HTTP ${res.code}: ${raw.take(200)}")
                    val obj = json.parseToJsonElement(raw) as? JsonObject
                        ?: throw IOException("Invalid Slack JSON response")
                    val ok = obj["ok"]?.jsonPrimitive?.booleanOrNull == true
                    if (!ok) {
                        val err = obj["error"]?.jsonPrimitive?.contentOrNull ?: "unknown_error"
                        if (err in AUTH_ERRORS) throw SlackAuthException(err, "Slack auth error: $err")
                        throw SlackApiException(err, "Slack API error: $err")
                    }
                    return raw
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
        throw IOException("Slack request exhausted retries")
    }

    private fun urlEncode(value: String): String =
        java.net.URLEncoder.encode(value, Charsets.UTF_8.name())

    companion object {
        const val DEFAULT_BASE_URL = "https://slack.com/api"
        const val APPS_PORTAL_URL = "https://api.slack.com/apps"
        const val MAX_MESSAGE_CHARS = 3900
        const val MAX_DOWNLOAD_BYTES = 20L * 1024L * 1024L
        /** token 被拒、被撤销、过期,或账号/工作区被停用:重试不会好,要重新绑定。 */
        val AUTH_ERRORS = setOf(
            "invalid_auth", "not_authed", "token_revoked", "token_expired", "account_inactive",
            "team_disabled",
        )

        fun sanitizeToken(raw: String): String {
            val trimmed = raw.trim().trim('"', '\'')
            return if (trimmed.startsWith("Bearer ", ignoreCase = true)) trimmed.substring(7).trim() else trimmed
        }

        fun isValidBotTokenFormat(raw: String): Boolean {
            val clean = sanitizeToken(raw)
            return clean.startsWith("xoxb-") && clean.length >= 20 && clean.none { it.isWhitespace() }
        }

        fun isValidAppTokenFormat(raw: String): Boolean {
            val clean = sanitizeToken(raw)
            return clean.startsWith("xapp-") && clean.length >= 20 && clean.none { it.isWhitespace() }
        }

        fun dmDeepLink(teamId: String, botUserId: String): String =
            if (teamId.isNotBlank()) "https://slack.com/app_redirect?channel=${botUserId.trim()}&team=${teamId.trim()}"
            else "https://slack.com/app_redirect?channel=${botUserId.trim()}"

        fun extractPairCode(text: String, expectedCode: String): Boolean {
            val trimmed = text.trim()
            if (trimmed.isEmpty() || expectedCode.isBlank()) return false
            val normalized = when {
                trimmed.startsWith("!pair ", ignoreCase = true) -> trimmed.substring(6).trim()
                trimmed.startsWith("/pair ", ignoreCase = true) -> trimmed.substring(6).trim()
                trimmed.startsWith("pair ", ignoreCase = true) -> trimmed.substring(5).trim()
                else -> trimmed
            }
            return normalized.equals(expectedCode.trim(), ignoreCase = true)
        }

        fun appManifestJson(): String = """
            {
              "display_information": {
                "name": "Mika"
              },
              "features": {
                "app_home": {
                  "home_tab_enabled": false,
                  "messages_tab_enabled": true,
                  "messages_tab_read_only_enabled": false
                },
                "bot_user": {
                  "display_name": "Mika",
                  "always_online": true
                }
              },
              "oauth_config": {
                "scopes": {
                  "bot": [
                    "chat:write",
                    "im:history",
                    "files:read",
                    "files:write"
                  ]
                }
              },
              "settings": {
                "event_subscriptions": {
                  "bot_events": [
                    "message.im"
                  ]
                },
                "interactivity": {
                  "is_enabled": false
                },
                "org_deploy_enabled": false,
                "socket_mode_enabled": true,
                "token_rotation_enabled": false
              }
            }
        """.trimIndent()

        fun splitSlackText(text: String, maxLen: Int = MAX_MESSAGE_CHARS): List<String> {
            val normalized = text.trim()
            if (normalized.isEmpty()) return listOf(" ")
            if (normalized.length <= maxLen) return listOf(normalized)
            val out = mutableListOf<String>()
            var pos = 0
            while (pos < normalized.length) {
                val end = (pos + maxLen).coerceAtMost(normalized.length)
                if (end == normalized.length) {
                    out += normalized.substring(pos)
                    break
                }
                val slice = normalized.substring(pos, end)
                val breakAt = slice.lastIndexOf("\n\n").takeIf { it > maxLen / 3 }
                    ?: slice.lastIndexOf('\n').takeIf { it > maxLen / 3 }
                    ?: slice.lastIndexOf(' ').takeIf { it > maxLen / 3 }
                    // Hard cut: don't split a surrogate pair across two messages
                    ?: if (normalized[pos + maxLen - 1].isHighSurrogate() && maxLen > 1) maxLen - 1 else maxLen
                out += normalized.substring(pos, pos + breakAt).trimEnd()
                pos += breakAt
                while (pos < normalized.length && (normalized[pos] == '\n' || normalized[pos] == ' ')) pos++
            }
            return out.filter { it.isNotEmpty() }
        }
    }
}
