package com.wangzan101.mika.telegram

import android.content.Context
import android.net.Uri
import com.wangzan101.mika.cap.sandbox.AndroidSandbox
import com.wangzan101.mika.cap.sandbox.Attachments
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.cap.sandbox.SandboxState
import com.wangzan101.mika.chat.WorkspaceResolver
import com.wangzan101.mika.core.cap.telegram.TelegramApi
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.workspace.SandboxTree
import com.wangzan101.mika.core.workspace.WorkspaceFileGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

sealed interface TelegramImageSource
data class DownloadTelegramImage(val fileId: String, val extensionHint: String = "jpg") : TelegramImageSource

/** Handles atomic staging of Telegram images into the task workspace and reading exported images. */
interface TelegramImageFiles {
    suspend fun receive(
        botToken: String,
        peer: ChannelPeer,
        images: List<TelegramImageSource>,
        accept: (List<SavedTelegramImage>) -> Boolean,
    ): Boolean

    suspend fun read(image: Delivery.Image): ByteArray
}

internal fun androidTelegramImages(context: Context, api: TelegramApi): TelegramImageFiles {
    val dirs = SandboxDirs(context)
    val sandbox = AndroidSandbox(context, SandboxState.get(context))
    return StoredTelegramImages(
        tempDir = File(context.cacheDir, "telegram-images"),
        download = { token, fileId -> api.downloadFile(token, fileId) },
        workspace = { thread -> dirs.workspace(WorkspaceResolver.resolveFor(context, thread)) },
        gate = dirs.gate,
        tree = dirs.tree,
        room = { thread ->
            sandbox.freeBytes() >= Attachments.MIN_FREE &&
                sandbox.workspaceBytes(WorkspaceResolver.resolveFor(context, thread)) <= Attachments.WORKSPACE_MAX
        },
        openExport = { uri -> context.contentResolver.openInputStream(Uri.parse(uri)) },
    )
}

internal class StoredTelegramImages(
    private val tempDir: File,
    private val download: suspend (String, String) -> ByteArray,
    private val workspace: (String) -> File,
    private val gate: WorkspaceFileGate,
    private val tree: SandboxTree,
    private val room: (String) -> Boolean,
    private val openExport: (String) -> InputStream?,
) : TelegramImageFiles {

    override suspend fun receive(
        botToken: String,
        peer: ChannelPeer,
        images: List<TelegramImageSource>,
        accept: (List<SavedTelegramImage>) -> Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        if (images.isEmpty() || images.size > MAX_IMAGES) throw IOException("Image count limit exceeded")
        val downloads = images.filterIsInstance<DownloadTelegramImage>()
        if (downloads.isEmpty()) return@withContext tree.shared {
            val stored = images.filterIsInstance<SavedTelegramImage>()
            stored.forEach { verify(peer, it) }
            accept(stored)
        }
        if (!room(peer.threadId)) throw IOException("Not enough space for images")
        val batch = File(tempDir, "receive-${UUID.randomUUID()}")
        if (!batch.mkdirs()) throw IOException("Cannot stage images")
        try {
            val hashes = mutableListOf<String>()
            val sources = downloads.mapIndexed { index, source ->
                currentCoroutineContext().ensureActive()
                if (!room(peer.threadId)) throw IOException("Not enough space for images")
                val bytes = download(botToken, source.fileId)
                currentCoroutineContext().ensureActive()
                val ext = detectImageExt(bytes, source.extensionHint)
                hashes += sha256(bytes)
                val name = "telegram-${index + 1}.$ext"
                name to File(batch, name).apply { writeBytes(bytes) }
            }
            val taskContext = currentCoroutineContext()
            Attachments.withTaskFiles(sources, workspace(peer.threadId), gate, tree, { room(peer.threadId) }) { stored ->
                taskContext.ensureActive()
                if (!room(peer.threadId)) throw IOException("Not enough space for images")
                val imported = stored.mapIndexed { index, (path, size) ->
                    SavedTelegramImage(path, size, hashes[index])
                }.iterator()
                val ordered = images.map {
                    when (it) {
                        is DownloadTelegramImage -> imported.next()
                        is SavedTelegramImage -> it.also { file -> verify(peer, file) }
                    }
                }
                if (!accept(ordered)) throw DiscardedBatch()
                true
            }
        } catch (_: DiscardedBatch) {
            false
        } finally {
            batch.deleteRecursively()
        }
    }

    override suspend fun read(image: Delivery.Image): ByteArray = withContext(Dispatchers.IO) {
        val uri = image.uri
        if (uri.startsWith("content://", ignoreCase = true) || uri.startsWith("file://", ignoreCase = true)) {
            openExport(uri)?.use { readBounded(it, TelegramApi.MAX_DOWNLOAD_BYTES) }
                ?: throw IOException("Cannot open exported image")
        } else {
            val file = File(uri)
            if (!file.isFile || file.length() > TelegramApi.MAX_DOWNLOAD_BYTES) {
                throw IOException("Cannot read image file")
            }
            file.readBytes()
        }
    }

    private fun verify(peer: ChannelPeer, image: SavedTelegramImage) {
        if (image.bytes !in 1L..TelegramApi.MAX_DOWNLOAD_BYTES) throw IOException("Invalid cached image size")
        gate.openRead(workspace(peer.threadId), image.path.removePrefix("/workspace/"), under = "inbox").use { file ->
            if (file.size != image.bytes || sha256(file.read(0, image.bytes.toInt())) != image.sha256) {
                throw IOException("Referenced image changed")
            }
        }
    }

    private fun readBounded(stream: InputStream, max: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > max) throw IOException("Exported image too large")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun detectImageExt(bytes: ByteArray, fallback: String): String {
        if (bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()) {
            return "png"
        }
        if (bytes.size >= 6 && bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte()) {
            return "gif"
        }
        if (bytes.size >= 12 && bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() && bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte()) {
            return "webp"
        }
        if (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) {
            return "jpg"
        }
        return fallback.lowercase().takeIf { it in ALLOWED_EXT } ?: "jpg"
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class DiscardedBatch : IOException()

    companion object {
        const val MAX_IMAGES = 10
        private val ALLOWED_EXT = setOf("jpg", "jpeg", "png", "gif", "webp")
    }
}
