package com.gliff.space.input

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * Two-way UTF-8 text clipboard sync between Android's `ClipboardManager` and the active
 * `gliff-space` session, with echo suppression so remote clipboard updates aren't bounced back.
 */
class ClipboardBridge(
    context: Context,
    private val onLocalTextChanged: (String) -> Unit
) {
    private val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var lastAppliedRemoteText: String? = null
    private var started = false

    private val listener = ClipboardManager.OnPrimaryClipChangedListener {
        val text = readLocalText() ?: return@OnPrimaryClipChangedListener
        if (text == lastAppliedRemoteText) {
            return@OnPrimaryClipChangedListener
        }
        onLocalTextChanged(text)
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

    private fun readLocalText(): String? {
        val clip = clipboard.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        return clip.getItemAt(0).text?.toString()
    }
}
