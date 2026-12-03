package com.wangzan101.mika.slack

import android.content.Context
import android.net.Uri
import com.wangzan101.mika.cap.sandbox.AndroidSandbox
import com.wangzan101.mika.cap.sandbox.Attachments
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.cap.sandbox.SandboxState
import com.wangzan101.mika.chat.WorkspaceResolver
import com.wangzan101.mika.core.cap.slack.SlackApi
import com.wangzan101.mika.core.cap.slack.SlackMessage
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.workspace.SandboxTree
import com.wangzan101.mika.core.workspace.WorkspaceFileGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.min

interface SlackImages {
    suspend fun saveIncoming(botToken: String, message: SlackMessage, peer: ChannelPeer, maxBytes: Long): List<SavedSlackImage>
    suspend fun verify(peer: ChannelPeer, image: Delivery.Image): Boolean
    suspend fun read(peer: ChannelPeer, image: Delivery.Image): ByteArray
}

data class SavedSlackImage(
    val workspacePath: String,
    val bytes: Long,
)

class StoredSlackImages(
    private val tempDir: File,
    private val workspace: (String) -> File,
    private val gate: WorkspaceFileGate,
    private val tree: SandboxTree,
    private val download: suspend (String, String, Long) -> ByteArray,
    private val maxDownloadBytes: () -> Long,
    private val room: (String) -> Boolean,
    private val openExport: (String) -> InputStream?,
) : SlackImages {

    override suspend fun saveIncoming(
        botToken: String,
        message: SlackMessage,
        peer: ChannelPeer,
        maxBytes: Long,
    ): List<SavedSlackImage> = withContext(Dispatchers.IO) {
        val imageFiles = message.files.filter { it.isImage() }
        if (imageFiles.isEmpty()) return@withContext emptyList()
        if (!room(peer.threadId)) throw IOException("Not enough space for images")
        val limit = min(maxBytes, maxDownloadBytes()).coerceAtLeast(1L)
        val batch = File(tempDir, "receive-${UUID.randomUUID()}")
        if (!batch.mkdirs()) throw IOException("Cannot stage images")
        try {
            val sources = mutableListOf<Pair<String, File>>()
            for ((index, f) in imageFiles.withIndex()) {
                currentCoroutineContext().ensureActive()
                val url = f.urlPrivateDownload?.takeIf { it.isNotBlank() } ?: f.urlPrivate.orEmpty()
                if (url.isBlank()) continue
                val bytes = download(botToken, url, limit)
                if (bytes.isEmpty() || bytes.size.toLong() > limit) continue
                val safeName = "slack_${sanitizeFilename(f.id.ifBlank { index.toString() }, f.name)}"
                val staged = File(batch, safeName).apply { writeBytes(bytes) }
                sources += safeName to staged
            }
            if (sources.isEmpty()) return@withContext emptyList()
            val taskContext = currentCoroutineContext()
            Attachments.withTaskFiles(sources, workspace(peer.threadId), gate, tree, { room(peer.threadId) }) { stored ->
                taskContext.ensureActive()
                stored.map { (path, size) -> SavedSlackImage(path, size) }
            }
        } finally {
            batch.deleteRecursively()
        }
    }

    override suspend fun verify(peer: ChannelPeer, image: Delivery.Image): Boolean = withContext(Dispatchers.IO) {
        val relative = image.uri.removePrefix("/workspace/").trimStart('/')
        if (relative.startsWith("inbox/")) {
            val root = workspace(peer.threadId)
            return@withContext runCatching {
                gate.openRead(root, relative, under = "inbox").use { file ->
                    val bytes = file.read(0, file.size.toInt())
                    val hex = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                    file.size == image.size && (image.sha256 == null || hex.equals(image.sha256, ignoreCase = true))
                }
            }.getOrDefault(false)
        }
        image.uri.startsWith("content://") && image.size > 0L
    }

    override suspend fun read(peer: ChannelPeer, image: Delivery.Image): ByteArray = withContext(Dispatchers.IO) {
        if (image.uri.startsWith("content://")) {
            return@withContext openExport(image.uri)?.use { it.readBytes() }
                ?: throw IOException("Cannot read exported Slack image: ${image.uri}")
        }
        val relative = image.uri.removePrefix("/workspace/").trimStart('/')
        gate.openRead(workspace(peer.threadId), relative, under = "inbox").use { file ->
            file.read(0, file.size.toInt())
        }
    }

    private fun sanitizeFilename(prefix: String, raw: String): String {
        val clean = raw.replace(Regex("[^A-Za-z0-9._-]"), "_").trimStart('.')
        return "${prefix}_${clean.ifBlank { "img.jpg" }}".takeLast(64)
    }
}

internal fun androidSlackImages(
    context: Context,
    api: SlackApi,
    maxDownloadBytes: () -> Long,
): SlackImages {
    val dirs = SandboxDirs(context)
    val sandbox = AndroidSandbox(context, SandboxState.get(context))
    return StoredSlackImages(
        tempDir = File(context.cacheDir, "slack-images"),
        workspace = { thread -> dirs.workspace(WorkspaceResolver.resolveFor(context, thread)) },
        gate = dirs.gate,
        tree = dirs.tree,
        download = { token, url, limit -> api.downloadPrivateFile(token, url, limit) },
        maxDownloadBytes = maxDownloadBytes,
        room = { thread ->
            sandbox.freeBytes() >= Attachments.MIN_FREE &&
                sandbox.workspaceBytes(WorkspaceResolver.resolveFor(context, thread)) <= Attachments.WORKSPACE_MAX
        },
        openExport = { uri -> context.contentResolver.openInputStream(Uri.parse(uri)) },
    )
}
