package com.example.tasmee

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Plays a short, unmistakable audio alert + subtle haptic pulse whenever Tasmee3
 * detects a memorization or letter mistake.
 *
 * Uses Android's built-in [ToneGenerator] (no extra audio files, zero permissions)
 * and existing `VIBRATE` permission, wrapped safely for all devices and test hosts.
 */
class TasmeeAlertPlayer(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun playMistakeAlert(playSound: Boolean = true, vibrate: Boolean = true) {
        if (vibrate) {
            triggerHaptic()
        }
        if (playSound) {
            scope.launch {
                playTone()
            }
        }
    }

    private suspend fun playTone() {
        var toneGen: ToneGenerator? = null
        try {
            toneGen = try {
                ToneGenerator(AudioManager.STREAM_MUSIC, 92)
            } catch (_: Throwable) {
                ToneGenerator(AudioManager.STREAM_NOTIFICATION, 92)
            }
            toneGen.startTone(ToneGenerator.TONE_PROP_NACK, 210)
            delay(250)
        } catch (_: Throwable) {
            // Gracefully ignore audio focus/device errors on headless hosts or muted devices.
        } finally {
            runCatching { toneGen?.release() }
        }
    }

    @Suppress("DEPRECATION")
    private fun triggerHaptic() {
        runCatching {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator?.hasVibrator() != true) return@runCatching
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(
                    VibrationEffect.createWaveform(longArrayOf(0, 70, 55, 90), -1)
                )
            } else {
                vibrator.vibrate(longArrayOf(0, 70, 55, 90), -1)
            }
        }
    }
}
