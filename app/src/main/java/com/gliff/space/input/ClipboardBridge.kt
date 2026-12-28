package com.gliff.space.input

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Two-way UTF-8 text and PNG image clipboard sync between Android's `ClipboardManager` and the
 * active `gliff-space` session, with echo suppression so remote clipboard updates are never
 * bounced back to `gliff-server`.
 */
class ClipboardBridge(
    private val context: Context,
    private val onLocalTextChanged: (String) -> Unit,
    private val onLocalImageChanged: (mime: String, data: ByteArray) -> Unit = { _, _ -> }
) {
    private val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "gliff-clipboard-io").apply { isDaemon = true }
    }
    private val clipSeq = AtomicInteger(0)

    @Volatile
    private var lastAppliedRemoteText: String? = null

    @Volatile
    private var lastAppliedRemoteImageHash: String? = null

    private var started = false

    private val listener = ClipboardManager.OnPrimaryClipChangedListener {
        handleLocalClipChange()
    }

    fun start() {
        if (started) return
        started = true
        clipboard.addPrimaryClipChangedListener(listener)
    }

    fun stop() {
        if (!started) return
        started = false
        clipboard.removePrimaryClipChangedListener(listener)
    }

    fun release() {
        stop()
        ioExecutor.shutdownNow()
    }

    fun pushCurrentLocalText() {
        val text = readLocalText() ?: return
        if (text.isNotEmpty() && text != lastAppliedRemoteText) {
            onLocalTextChanged(text)
        }
    }

    fun applyRemoteText(text: String) {
        lastAppliedRemoteText = text
        mainHandler.post {
            runCatching {
                clipboard.setPrimaryClip(ClipData.newPlainText("gliff-space", text))
            }
        }
    }

    fun applyRemoteImage(mime: String, data: ByteArray) {
        if (data.isEmpty() || data.size > MAX_IMAGE_BYTES) return
        val hash = sha256Hex(data)
        lastAppliedRemoteImageHash = hash
        ioExecutor.execute {
            runCatching {
                val dir = File(context.cacheDir, "clipboard").apply { mkdirs() }
                // Keep cache small by removing previous temporary clips
                dir.listFiles()?.forEach { old -> runCatching { old.delete() } }
                val ext = when {
                    mime.contains("jpeg", ignoreCase = true) -> "jpg"
                    mime.contains("webp", ignoreCase = true) -> "webp"
                    else -> "png"
                }
                val file = File(dir, "remote_clip_${clipSeq.incrementAndGet()}.$ext")
                file.writeBytes(data)
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.clipboardprovider",
                    file
                )
                mainHandler.post {
                    runCatching {
                        clipboard.setPrimaryClip(
                            ClipData.newUri(context.contentResolver, "gliff-space image", uri)
                        )
                    }.onFailure { err ->
                        Log.w(TAG, "Failed to set remote image clip", err)
                    }
                }
            }.onFailure { err ->
                Log.w(TAG, "Failed to stage remote image clipboard file", err)
            }
        }
    }

    private fun handleLocalClipChange() {
        val clip = runCatching { clipboard.primaryClip }.getOrNull() ?: return
        if (clip.itemCount <= 0) return
        val item = clip.getItemAt(0)
        val uri = item.uri
        if (uri != null && isImageClip(clip, uri)) {
            ioExecutor.execute {
                val pngBytes = readImageAsPng(uri) ?: return@execute
                val hash = sha256Hex(pngBytes)
                if (hash == lastAppliedRemoteImageHash) return@execute
                onLocalImageChanged("image/png", pngBytes)
            }
            return
        }
        val text = item.text?.toString() ?: return
        if (text == lastAppliedRemoteText) return
        onLocalTextChanged(text)
    }

    private fun isImageClip(clip: ClipData, uri: Uri): Boolean {
        val desc = clip.description
        for (i in 0 until desc.mimeTypeCount) {
            if (desc.getMimeType(i).startsWith("image/", ignoreCase = true)) {
                return true
            }
        }
        val resolved = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        return resolved?.startsWith("image/", ignoreCase = true) == true
    }

    private fun readImageAsPng(uri: Uri): ByteArray? = runCatching {
        val resolvedMime = context.contentResolver.getType(uri).orEmpty()
        val raw = context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_IMAGE_BYTES) return null
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: return null
        if (raw.isEmpty()) return null
        if (resolvedMime.equals("image/png", ignoreCase = true) || isPngMagic(raw)) {
            raw
        } else {
            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return null
            val pngOut = ByteArrayOutputStream()
            val ok = bmp.compress(Bitmap.CompressFormat.PNG, 100, pngOut)
            bmp.recycle()
            if (ok && pngOut.size() <= MAX_IMAGE_BYTES) pngOut.toByteArray() else null
        }
    }.getOrNull()

    private fun readLocalText(): String? {
        val clip = runCatching { clipboard.primaryClip }.getOrNull() ?: return null
        if (clip.itemCount <= 0) return null
        return clip.getItemAt(0).text?.toString()
    }

    companion object {
        private const val TAG = "ClipboardBridge"
        private const val MAX_IMAGE_BYTES = 16 * 1024 * 1024

        internal fun isPngMagic(bytes: ByteArray): Boolean =
            bytes.size >= 8 &&
                bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte()

        internal fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                sb.append(Character.forDigit((b.toInt() shr 4) and 0xF, 16))
                sb.append(Character.forDigit(b.toInt() and 0xF, 16))
            }
            return sb.toString()
        }
    }
}
