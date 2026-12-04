package com.wangzan101.mika.slack

import android.content.Context
import android.content.Intent
import android.util.Log
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.channel.ChannelConnectionState
import com.wangzan101.mika.channel.ChannelNetworkWatch
import com.wangzan101.mika.channel.ChannelRuntime
import com.wangzan101.mika.channel.channelTaskGateway
import com.wangzan101.mika.channel.startChannelService
import com.wangzan101.mika.core.cap.slack.SlackApi
import com.wangzan101.mika.core.cap.slack.SlackAuthException
import com.wangzan101.mika.core.cap.slack.SlackBotIdentity
import com.wangzan101.mika.core.cap.slack.SlackMessage
import com.wangzan101.mika.core.cap.slack.SlackSocket
import com.wangzan101.mika.core.cap.slack.SlackSocketDisabledException
import com.wangzan101.mika.core.net.NetProxy
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.MemoryOwnerIdentity
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.settings.FeatureFlags
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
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

data class SlackPairingSession(
    val code: String,
    val dmUrl: String,
)

/**
 * 单账号、只收主人私信的 Slack 应用运行时(Socket Mode)。长连接由 [SlackService] 保活,
 * 任务进 TaskService;路由、收件规则、保活服务、网络切换都用 `channel/` 里各渠道共用的那一套。
 */
class SlackRuntime(
    private val context: Context,
    val store: SlackStore = SlackStore(context),
    client: OkHttpClient? = null,
) : ChannelRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = client ?: NetProxy.shared.client(
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS),
    )
    /** 同一份代理设置和连接池;长连接不设读超时,靠 ping 保活。 */
    private val socketHttp = http.newBuilder().readTimeout(0, TimeUnit.SECONDS).pingInterval(30, TimeUnit.SECONDS).build()
    private val api = SlackApi(http)
    private val socket = SlackSocket(socketHttp)
    private val owners = MemoryOwnerIdentity()
    private val app get() = context.applicationContext as MikaApp
    private val taskGateway = channelTaskGateway(context, owners) { channel }

    override val channel = SlackChannel(
        api = api,
        store = store,
        images = androidSlackImages(context, api) { FeatureFlags.get(context).attachmentMaxBytes() },
        imageDownloadLimit = { FeatureFlags.get(context).attachmentMaxBytes() },
        imageFailureText = { tr(R.string.slack_image_download_failed) },
        activeAsk = { threadId -> app.taskState.run(threadId)?.activeAsk },
        reportImageFailure = ::reportImageFailure,
    )

    private suspend fun reportImageFailure(peer: ChannelPeer, notice: Delivery.Notice) {
        app.outbox.deliver(channel, peer, notice)
    }

    private var registration: AutoCloseable? = null
    private var monitor: Job? = null
    private val network = ChannelNetworkWatch(context) { restartMonitor() }
    private val _state = MutableStateFlow<ChannelConnectionState>(
        if (store.current() == null) ChannelConnectionState.NeedsBinding else ChannelConnectionState.Off,
    )
    val state: StateFlow<ChannelConnectionState> = _state.asStateFlow()
    val account: StateFlow<SlackAccount?> = store.account
    val unlockAllowed: StateFlow<Boolean> = store.unlockAllowed

    override val service = SlackService::class.java
    override val remoteUnlock = true
    override fun canUnlock(peer: ChannelPeer) = store.canUnlock(peer)

    @Synchronized override fun sync(): Boolean {
        if (FeatureFlags.get(context).quitRequested()) return false
        val account = store.current()
        if (account == null || !account.enabled) {
            _state.value = ChannelConnectionState.NeedsBinding.takeIf { account == null } ?: ChannelConnectionState.Off
            return false
        }
        if (registration == null) {
            owners.bind(ChannelPeer(SlackChannel.ID, account.ownerUserId, account.dmChannelId))
            registration = taskGateway.start(channel)
        }
        network.start()
        if (monitor?.isActive != true) {
            _state.value = ChannelConnectionState.Connecting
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
        _state.value = if (store.current() == null || _state.value == ChannelConnectionState.NeedsBinding)
            ChannelConnectionState.NeedsBinding else ChannelConnectionState.Off
    }

    override fun ensureRunning() {
        val account = store.current()
        if (FeatureFlags.get(context).quitRequested() || account == null || !account.enabled) return
        if (monitor?.isActive == true && registration != null) return
        context.startChannelService(service) {
            _state.value = ChannelConnectionState.Failed(it.message ?: it::class.simpleName.orEmpty())
        }
    }

    override fun setEnabled(enabled: Boolean) {
        store.setEnabled(enabled)
        if (!enabled) {
            stop()
            context.stopService(Intent(context, service))
        } else {
            ensureRunning()
        }
    }

    fun setUnlockAllowed(allowed: Boolean) = store.setUnlockAllowed(allowed)

    fun unbind() {
        stop()
        store.current()?.let { owners.unbind(ChannelPeer(SlackChannel.ID, it.ownerUserId, it.dmChannelId)) }
        store.clear()
        context.stopService(Intent(context, service))
        _state.value = ChannelConnectionState.NeedsBinding
    }

    suspend fun verifyTokens(rawBotToken: String, rawAppToken: String): SlackBotIdentity = withContext(Dispatchers.IO) {
        val identity = api.authTest(rawBotToken)
        api.openSocketConnection(rawAppToken)
        identity
    }

    fun generatePairingSession(identity: SlackBotIdentity): SlackPairingSession {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val rnd = SecureRandom()
        val code = buildString(6) { repeat(6) { append(alphabet[rnd.nextInt(alphabet.length)]) } }
        return SlackPairingSession(
            code = code,
            dmUrl = SlackApi.dmDeepLink(identity.teamId, identity.userId),
        )
    }

    /**
     * 等用户在私信里发配对码。Slack 随时可能下发 disconnect 让会话正常结束(刷新连接),那就接着连,
     * 直到收到配对码;连接出错(token 被拒、Socket Mode 没开等)直接抛给调用方,不会一直卡在等待里。
     */
    suspend fun awaitPairing(
        rawBotToken: String,
        rawAppToken: String,
        identity: SlackBotIdentity,
        code: String,
        confirmationText: String,
    ): SlackAccount = withContext(Dispatchers.IO) {
        val botToken = SlackApi.sanitizeToken(rawBotToken)
        val appToken = SlackApi.sanitizeToken(rawAppToken)
        val paired = CompletableDeferred<SlackMessage>()
        val listener = launch {
            pairingSessions(appToken) { message ->
                if (message.userId != identity.userId && SlackApi.extractPairCode(message.text, code)) paired.complete(message)
            }
        }
        val message = paired.await()
        listener.cancel()
        val account = SlackAccount(
            botToken = botToken,
            appToken = appToken,
            botUserId = identity.userId,
            botName = identity.user.ifBlank { "Mika" },
            teamId = identity.teamId.ifBlank { message.teamId },
            teamName = identity.team,
            ownerUserId = message.userId,
            dmChannelId = message.channelId,
            enabled = true,
        )
        stop()
        store.saveAccount(account)
        store.acknowledge(message.eventId)
        runCatching { api.postMessage(botToken, message.channelId, confirmationText, message.threadTs) }
        ensureRunning()
        account
    }

    private suspend fun pairingSessions(appToken: String, onMessage: (SlackMessage) -> Unit) {
        while (currentCoroutineContext().isActive) {
            socket.runSession(api.openSocketConnection(appToken)) { event ->
                if (event is SlackSocket.Event.Message) onMessage(event.message)
            }
            delay(SESSION_RESTART_MS)
        }
    }

    suspend fun sendTestMessage(text: String) = withContext(Dispatchers.IO) {
        val account = checkNotNull(store.current()) { "Slack account not bound" }
        api.postMessage(account.botToken, account.dmChannelId, text)
    }

    @Synchronized private fun restartMonitor() {
        if (store.current()?.enabled != true || monitor?.isActive != true) return
        monitor?.cancel()
        _state.value = ChannelConnectionState.Connecting
        monitor = scope.launch { monitorLoop() }
    }

    private suspend fun monitorLoop() {
        var backoffMs = 1_000L
        while (currentCoroutineContext().isActive) {
            val account = store.current()?.takeIf { it.enabled } ?: return
            try {
                coroutineScope {
                    val wakeInbox = Channel<Unit>(Channel.CONFLATED)
                    val inbox = launch {
                        var replayPending = true
                        for (signal in wakeInbox) {
                            channel.drainIncoming(account, replayPending)
                            replayPending = false
                        }
                    }
                    try {
                        socket.runSession(api.openSocketConnection(account.appToken)) { event ->
                            when (event) {
                                is SlackSocket.Event.Connected -> {
                                    _state.value = ChannelConnectionState.Connected
                                    backoffMs = 1_000L
                                }
                                is SlackSocket.Event.Message -> channel.stageIncoming(event.message, account)
                            }
                            wakeInbox.trySend(Unit)
                        }
                    } finally {
                        inbox.cancel()
                    }
                }
                // Slack 下发 disconnect(刷新连接)或正常关闭:马上重连
                _state.value = ChannelConnectionState.Connecting
                delay(SESSION_RESTART_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SlackAuthException) {
                // token 被撤销、作废或应用被卸载:重试不会好。关掉接收、改成「需要重新绑定」、停掉保活服务
                Log.w(TAG, "Slack token rejected: ${e.errorCode}")
                store.setEnabled(false)
                _state.value = ChannelConnectionState.NeedsBinding
                context.stopService(Intent(context, service))
                return
            } catch (e: Exception) {
                Log.w(TAG, "Slack Socket Mode failed", e)
                _state.value = ChannelConnectionState.Failed(
                    if (e is SlackSocketDisabledException) SOCKET_DISABLED else e.message ?: e::class.simpleName.orEmpty(),
                )
                delay(backoffMs)
                backoffMs = min(backoffMs * 2, 60_000L)
            }
        }
    }

    companion object {
        private const val TAG = "MikaSlack"
        private const val SESSION_RESTART_MS = 1_000L
        /** [ChannelConnectionState.Failed] 的说明:应用里 Socket Mode 被关了,设置页提示用户去打开;打开后退避重试会自己连上。 */
        const val SOCKET_DISABLED = "socket_mode_disabled"
    }
}
