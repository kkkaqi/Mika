package com.wangzan101.mika.telegram

import android.content.Context
import android.content.Intent
import android.util.Log
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.channel.ChannelNetworkWatch
import com.wangzan101.mika.channel.ChannelRuntime
import com.wangzan101.mika.channel.channelTaskGateway
import com.wangzan101.mika.channel.startChannelService
import com.wangzan101.mika.core.cap.telegram.TelegramAccount
import com.wangzan101.mika.core.cap.telegram.TelegramApi
import com.wangzan101.mika.core.cap.telegram.TelegramApiException
import com.wangzan101.mika.core.cap.telegram.TelegramBotInfo
import com.wangzan101.mika.core.cap.telegram.isRevokedToken
import com.wangzan101.mika.core.net.NetProxy
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.MemoryOwnerIdentity
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.task.TaskService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.math.min

sealed interface TelegramConnectionState {
    data object Off : TelegramConnectionState
    data object NeedsBinding : TelegramConnectionState
    data object Connecting : TelegramConnectionState
    data object Connected : TelegramConnectionState
    data class Failed(val message: String) : TelegramConnectionState
}

/**
 * Single-account, private-DM Telegram bot runtime. Foreground keep-alive runs in [TelegramService];
 * task scheduling and execution run through [TaskService].
 */
class TelegramRuntime(
    private val context: Context,
    val store: TelegramStore,
    client: OkHttpClient? = null,
) : ChannelRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = client ?: NetProxy.shared.client(
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS),
    )
    private val api = TelegramApi(http)
    private val owners = MemoryOwnerIdentity()
    private val app get() = context.applicationContext as MikaApp
    private val gateway = channelTaskGateway(context, owners) { channel }

    override val channel = TelegramChannel(
        store,
        api,
        activeAsk = { threadId -> app.taskState.run(threadId)?.activeAsk },
        imageFiles = androidTelegramImages(context, api),
        imageFailureText = { tr(R.string.telegram_image_receive_failed) },
        reportImageFailure = ::reportImageFailure,
    )

    private suspend fun reportImageFailure(peer: ChannelPeer, notice: Delivery.Notice) {
        app.outbox.deliver(channel, peer, notice)
    }

    private var registration: AutoCloseable? = null
    private var monitor: Job? = null
    private val network = ChannelNetworkWatch(context) { restartMonitor() }
    private val _state = MutableStateFlow<TelegramConnectionState>(
        if (store.account() == null) TelegramConnectionState.NeedsBinding else TelegramConnectionState.Off,
    )
    val state: StateFlow<TelegramConnectionState> = _state.asStateFlow()
    val allowUnlock: StateFlow<Boolean> = store.allowUnlock

    override val service = TelegramService::class.java
    override val remoteUnlock = true
    override fun canUnlock(peer: ChannelPeer) = store.canUnlock(peer)
    fun acknowledge(messageId: String) = store.acknowledge(messageId)

    @Synchronized override fun sync(): Boolean {
        if (FeatureFlags.get(context).quitRequested()) return false
        val account = store.account()
        if (!store.enabled() || account == null) {
            _state.value = TelegramConnectionState.NeedsBinding.takeIf { account == null } ?: TelegramConnectionState.Off
            return false
        }
        if (registration == null) {
            owners.bind(ChannelPeer(TelegramChannel.ID, account.ownerUserId.toString(), ""))
            registration = gateway.start(channel)
        }
        network.start()
        if (monitor?.isActive != true) {
            _state.value = TelegramConnectionState.Connecting
            monitor = scope.launch { monitorLoop() }
        }
        return true
    }

    @Synchronized override fun stop() {
        network.stop()
        monitor?.cancel()
        monitor = null
        registration?.close()
        registration = null
        // token 失效时已改成「需要重新绑定」;服务随后销毁再调到这里,别把它盖回「已关闭」
        _state.value = if (store.account() == null || _state.value == TelegramConnectionState.NeedsBinding)
            TelegramConnectionState.NeedsBinding else TelegramConnectionState.Off
    }

    override fun ensureRunning() {
        // 没开时状态由 stop()/sync() 定,这里不改:token 失效后的「需要重新绑定」不被启动恢复盖掉
        if (FeatureFlags.get(context).quitRequested() || store.account() == null || !store.enabled()) return
        if (monitor?.isActive == true && registration != null) return
        context.startChannelService(service) {
            _state.value = TelegramConnectionState.Failed(it.message ?: it::class.simpleName.orEmpty())
        }
    }

    override fun setEnabled(enabled: Boolean) {
        store.setEnabled(enabled)
        if (!enabled) {
            stop()
            context.stopService(Intent(context, TelegramService::class.java))
        } else {
            ensureRunning()
        }
    }

    fun setUnlockAllowed(allowed: Boolean) = store.setUnlockAllowed(allowed)

    fun unbind() {
        stop()
        store.clear()
        context.stopService(Intent(context, TelegramService::class.java))
        _state.value = TelegramConnectionState.NeedsBinding
    }

    suspend fun verifyBotToken(rawToken: String): TelegramBotInfo = withContext(Dispatchers.IO) {
        val token = TelegramApi.sanitizeToken(rawToken)
        require(TelegramApi.isValidTokenFormat(token)) { "Invalid Telegram bot token format" }
        val info = api.getMe(token)
        runCatching { api.deleteWebhook(token) }
        info
    }

    fun generatePairCode(): String {
        val bytes = ByteArray(9)
        SecureRandom().nextBytes(bytes)
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return bytes.joinToString("") { b -> alphabet[(b.toInt() and 0xFF) % alphabet.length].toString() }
    }

    suspend fun awaitPairing(
        rawToken: String,
        botInfo: TelegramBotInfo,
        pairCode: String,
        welcomeMessage: String,
    ): TelegramAccount = withContext(Dispatchers.IO) {
        val token = TelegramApi.sanitizeToken(rawToken)
        var offset = store.offset()
        while (currentCoroutineContext().isActive) {
            val updates = api.getUpdatesCancellable(token, offset, timeoutSeconds = 20)
            for (u in updates) {
                if (u.updateId + 1 > offset) offset = u.updateId + 1
                val msg = u.message ?: continue
                if (msg.chat.type != "private") continue
                val sender = msg.from ?: continue
                if (sender.isBot) continue
                val payload = TelegramApi.extractStartPayload(msg.userText()) ?: continue
                if (payload != pairCode) continue

                val account = TelegramAccount(
                    botToken = token,
                    botId = botInfo.id,
                    botUsername = botInfo.username,
                    botName = botInfo.firstName,
                    ownerUserId = sender.id,
                    ownerChatId = msg.chat.id,
                    ownerUsername = sender.username,
                    ownerDisplayName = sender.displayName(),
                )
                stop()
                store.saveAccount(account, initialOffset = offset)
                store.setEnabled(true)
                runCatching { api.sendMessage(token, msg.chat.id, welcomeMessage) }
                ensureRunning()
                return@withContext account
            }
        }
        throw CancellationException("Pairing cancelled")
    }

    suspend fun sendTestMessage(text: String) = withContext(Dispatchers.IO) {
        val account = checkNotNull(store.account()) { "Telegram not paired" }
        api.sendMessage(account.botToken, account.ownerChatId, text)
    }

    @Synchronized private fun restartMonitor() {
        val account = store.account()
        if (!store.enabled() || account == null || monitor?.isActive != true) return
        monitor?.cancel()
        _state.value = TelegramConnectionState.Connecting
        monitor = scope.launch { monitorLoop() }
    }

    private suspend fun monitorLoop() {
        var backoffMs = 1_000L
        while (currentCoroutineContext().isActive && store.enabled()) {
            try {
                if (channel.pollOnce() != null) {
                    _state.value = TelegramConnectionState.Connected
                    backoffMs = 1_000L
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e.isRevokedToken()) {
                    // token 被撤销或作废:重试不会好。和微信一样关掉接收、改成「需要重新绑定」、停掉保活服务
                    Log.w(TAG, "Telegram bot token rejected: ${e.message}")
                    store.setEnabled(false)
                    _state.value = TelegramConnectionState.NeedsBinding
                    context.stopService(Intent(context, service))
                    return
                }
                if (e is TelegramApiException && e.code == 409) {
                    val token = store.account()?.botToken
                    if (token != null) runCatching { api.deleteWebhook(token) }
                }
                Log.w(TAG, "Telegram poll failed", e)
                _state.value = TelegramConnectionState.Failed(e.message ?: e::class.simpleName.orEmpty())
                delay(backoffMs)
                backoffMs = min(backoffMs * 2, 60_000L)
            }
        }
    }

    companion object {
        private const val TAG = "MikaTelegram"
    }
}
