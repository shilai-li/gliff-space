package com.gliff.space.ui

import android.os.SystemClock
import android.util.Log
import android.view.SoundEffectConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import com.pico.spatial.ui.platform.SpatialAudioEffectPlayer
import com.pico.spatial.ui.platform.SpatialSoundEffect
import java.lang.reflect.Method

/**
 * PICO OS 6.3 system UI sound player bridging Compose [SpatialAudioEffectPlayer] (consumed by
 * `PicoTheme`'s `PicoIndication` / `AuditoryFeedbackNode`) and Android Views to PICO OS 6.3's
 * native spatial sound effect engine (`android.view.SpaceView.playSoundEffect`).
 */
class SpatialSystemAudioPlayer(
    private val view: View
) : SpatialAudioEffectPlayer {

    private var lastPlayedAtMs: Long = 0L

    override fun playSystem(soundEffect: SpatialSoundEffect) {
        val now = SystemClock.uptimeMillis()
        if (now - lastPlayedAtMs < MIN_INTERVAL_MS) return
        lastPlayedAtMs = now

        val fwkCode = toFrameworkCode(soundEffect)
        val method = spaceViewPlaySoundMethod
        if (method != null) {
            runCatching {
                method.invoke(null, view, fwkCode)
            }.onFailure { err ->
                Log.w(TAG, "SpaceView.playSoundEffect($fwkCode) failed: ${err.message}")
                view.playSoundEffect(SoundEffectConstants.CLICK)
            }
        } else {
            view.playSoundEffect(SoundEffectConstants.CLICK)
        }
    }

    companion object {
        private const val TAG = "SpatialSystemAudio"
        private const val MIN_INTERVAL_MS = 30L

        private val spaceViewPlaySoundMethod: Method? by lazy {
            runCatching {
                val cls = Class.forName("android.view.SpaceView")
                cls.getMethod("playSoundEffect", View::class.java, Int::class.javaPrimitiveType)
            }.onFailure { err ->
                Log.w(TAG, "android.view.SpaceView.playSoundEffect unavailable: ${err.message}")
            }.getOrNull()
        }

        fun toFrameworkCode(effect: SpatialSoundEffect): Int = when (effect) {
            SpatialSoundEffect.OpClick -> 100
            SpatialSoundEffect.OpClose -> 101
            SpatialSoundEffect.OpDragBegin -> 102
            SpatialSoundEffect.OpDragEnd -> 103
            SpatialSoundEffect.OpDragScale -> 104
            SpatialSoundEffect.StateSelected -> 105
            SpatialSoundEffect.StateUnselected -> 106
            SpatialSoundEffect.StateOn -> 107
            SpatialSoundEffect.StateOff -> 108
            SpatialSoundEffect.StateSuccess -> 109
            SpatialSoundEffect.StateFailure -> 110
            SpatialSoundEffect.OpLongPress -> 111
        }
    }
}

@Composable
fun rememberSpatialSystemAudioPlayer(): SpatialAudioEffectPlayer {
    val view = LocalView.current
    return remember(view) { SpatialSystemAudioPlayer(view) }
}
