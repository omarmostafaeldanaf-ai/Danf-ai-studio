package com.example.tasmee

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Low-latency continuous audio streamer for Tilawa v6 (`16,000 Hz`, mono, normalized `FloatArray`).
 *
 * Features:
 * - Multi-source fallback (`VOICE_RECOGNITION` -> `MIC` for clean flat speech response).
 * - Multi-sample-rate fallback (`16 kHz` -> `44.1 kHz` -> `48 kHz`) with clean linear downsampling to 16 kHz.
 * - Streams every 160 ms frame continuously without VAD clipping so Tilawa tracks natural pauses and breaths.
 * - Handles Android AudioFocus interruptions (phone calls, alarms, other apps) gracefully.
 * - Single-session guard ensures two microphone captures can never run simultaneously.
 * - Detects completely silent/zeroed mic signals and read errors explicitly.
 */
class TasmeeAudioRecorder(
    private val context: Context? = null
) {

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val CHANNELS = 1
        private const val BYTES_PER_SAMPLE = 2
        private const val READ_CHUNK_MS = 120 // Low-latency 120ms streaming frames (1,920 samples @ 16kHz)

        private const val INITIAL_SPEECH_RMS_THRESHOLD = 0.008f
        private const val MIN_ADAPTIVE_THRESHOLD = 0.006f
        private const val MAX_ADAPTIVE_THRESHOLD = 0.045f
        private const val NOISE_FLOOR_MULTIPLIER = 2.4f
        private const val FLAT_SIGNAL_ALERT_MS = 2_400L
        private const val MAX_CONSECUTIVE_READ_ERRORS = 6

        private val CANDIDATE_SAMPLE_RATES = intArrayOf(16_000, 44_100, 48_000)
        private val CANDIDATE_AUDIO_SOURCES = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )

        /**
         * Wraps raw 16-bit little-endian PCM bytes in a valid 44-byte RIFF/WAVE header.
         */
        fun encodePcm16ToWav(
            pcmData: ByteArray,
            sampleRate: Int = SAMPLE_RATE,
            channels: Int = CHANNELS
        ): ByteArray {
            val byteRate = sampleRate * channels * BYTES_PER_SAMPLE
            val blockAlign = channels * BYTES_PER_SAMPLE
            val totalDataLen = pcmData.size + 36
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put('R'.code.toByte())
                put('I'.code.toByte())
                put('F'.code.toByte())
                put('F'.code.toByte())
                putInt(totalDataLen)
                put('W'.code.toByte())
                put('A'.code.toByte())
                put('V'.code.toByte())
                put('E'.code.toByte())
                put('f'.code.toByte())
                put('m'.code.toByte())
                put('t'.code.toByte())
                put(' '.code.toByte())
                putInt(16)
                putShort(1.toShort())
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(byteRate)
                putShort(blockAlign.toShort())
                putShort((BYTES_PER_SAMPLE * 8).toShort())
                put('d'.code.toByte())
                put('a'.code.toByte())
                put('t'.code.toByte())
                put('a'.code.toByte())
                putInt(pcmData.size)
            }.array()
            val out = ByteArray(44 + pcmData.size)
            System.arraycopy(header, 0, out, 0, 44)
            System.arraycopy(pcmData, 0, out, 44, pcmData.size)
            return out
        }

        /**
         * Linearly downsamples mono 16-bit little-endian PCM from [srcSampleRate] to [dstSampleRate].
         */
        fun downsamplePcm16Mono(
            pcmData: ByteArray,
            length: Int = pcmData.size,
            srcSampleRate: Int,
            dstSampleRate: Int = SAMPLE_RATE
        ): ByteArray {
            val safeLen = length.coerceIn(0, pcmData.size) and 1.inv()
            if (safeLen == 0) return ByteArray(0)
            if (srcSampleRate <= 0 || dstSampleRate <= 0 || srcSampleRate == dstSampleRate) {
                return if (safeLen == pcmData.size) pcmData else pcmData.copyOf(safeLen)
            }
            val srcSamples = safeLen / 2
            val dstSamples = ((srcSamples.toLong() * dstSampleRate) / srcSampleRate).toInt().coerceAtLeast(1)
            val ratio = srcSamples.toDouble() / dstSamples.toDouble()
            val out = ByteArray(dstSamples * 2)
            for (i in 0 until dstSamples) {
                val srcPos = i * ratio
                val idx0 = srcPos.toInt().coerceIn(0, srcSamples - 1)
                val idx1 = (idx0 + 1).coerceIn(0, srcSamples - 1)
                val frac = srcPos - idx0
                val s0 = readSampleLE(pcmData, idx0 * 2).toDouble()
                val s1 = readSampleLE(pcmData, idx1 * 2).toDouble()
                val interpolated = (s0 + (s1 - s0) * frac).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out[i * 2] = (interpolated and 0xFF).toByte()
                out[i * 2 + 1] = ((interpolated shr 8) and 0xFF).toByte()
            }
            return out
        }

        /**
         * Converts 16-bit little-endian PCM bytes into normalized [-1.0f, 1.0f] float samples
         * expected by `TilawaSession.pushAudio(samples, sampleRate = 16_000)`.
         */
        fun pcm16LeToFloatArray(pcmData: ByteArray, length: Int = pcmData.size): FloatArray {
            val safeLen = length.coerceIn(0, pcmData.size) and 1.inv()
            val sampleCount = safeLen / 2
            if (sampleCount == 0) return FloatArray(0)
            val out = FloatArray(sampleCount)
            var i = 0
            while (i < sampleCount) {
                out[i] = readSampleLE(pcmData, i * 2) / 32768f
                i++
            }
            return out
        }

        private fun readSampleLE(buffer: ByteArray, offset: Int): Short {
            val low = buffer[offset].toInt() and 0xFF
            val high = buffer[offset + 1].toInt()
            return ((high shl 8) or low).toShort()
        }

        private fun computeRms(samples: FloatArray): Float {
            if (samples.isEmpty()) return 0f
            var sumSq = 0.0
            for (s in samples) {
                val d = s.toDouble()
                sumSq += d * d
            }
            return sqrt(sumSq / samples.size).toFloat().coerceIn(0f, 1f)
        }

        private fun isCompletelyZero(buffer: ByteArray, bytesRead: Int): Boolean {
            for (i in 0 until bytesRead) {
                if (buffer[i] != 0.toByte()) return false
            }
            return true
        }
    }

    private data class OpenRecorder(
        val recorder: AudioRecord,
        val sampleRate: Int,
        val readChunkBytes: Int
    )

    private val lock = Any()
    private var audioRecord: AudioRecord? = null
    private var recordingJob: Job? = null
    private val stopRequested = AtomicBoolean(false)

    private var audioFocusRequest: AudioFocusRequest? = null
    private var focusChangeListener: AudioManager.OnAudioFocusChangeListener? = null

    val isRecording: Boolean
        get() = synchronized(lock) { recordingJob?.isActive == true && !stopRequested.get() }

    @SuppressLint("MissingPermission")
    private fun openBestRecorder(): OpenRecorder? {
        for (source in CANDIDATE_AUDIO_SOURCES) {
            for (rate in CANDIDATE_SAMPLE_RATES) {
                val minBuf = AudioRecord.getMinBufferSize(
                    rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuf == AudioRecord.ERROR || minBuf == AudioRecord.ERROR_BAD_VALUE || minBuf <= 0) {
                    continue
                }
                val chunkBytes = ((rate * READ_CHUNK_MS) / 1000) * BYTES_PER_SAMPLE
                val bufferSize = maxOf(minBuf * 2, chunkBytes * 4)
                val candidate = try {
                    AudioRecord(
                        source,
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize
                    )
                } catch (_: Throwable) {
                    null
                }
                if (candidate == null) continue
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    return OpenRecorder(candidate, rate, chunkBytes)
                }
                safeReleaseRecorder(candidate)
            }
        }
        return null
    }

    private fun requestAudioFocus(onInterrupted: (String) -> Unit) {
        val am = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val listener = AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    onInterrupted("تم إيقاف الميكروفون مؤقتاً بسبب مكالمة أو تطبيق آخر يستخدم الصوت.")
                }
            }
        }
        focusChangeListener = listener
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setOnAudioFocusChangeListener(listener)
                    .build()
                audioFocusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            }
        }
    }

    private fun abandonAudioFocus() {
        val am = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                audioFocusRequest = null
            } else {
                @Suppress("DEPRECATION")
                focusChangeListener?.let { am.abandonAudioFocus(it) }
            }
        }
        focusChangeListener = null
    }

    @SuppressLint("MissingPermission")
    fun startStream(
        scope: CoroutineScope,
        onLevelChanged: (Float) -> Unit,
        onSpeechDetectedChanged: (Boolean) -> Unit,
        onElapsedChanged: (Int) -> Unit,
        onSignalFlat: (Boolean) -> Unit,
        onAudioFrame: (samples: FloatArray, sampleRate: Int) -> Unit,
        onInterrupted: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        stop()
        stopRequested.set(false)

        val opened = openBestRecorder()
        if (opened == null) {
            onError("تعذّر فتح الميكروفون. تأكد من منح الإذن وعدم استخدام تطبيق آخر للمايك.")
            return
        }

        val recorder = opened.recorder
        val activeSampleRate = opened.sampleRate
        synchronized(lock) {
            audioRecord = recorder
        }

        requestAudioFocus { reason ->
            stop()
            onInterrupted(reason)
        }

        try {
            recorder.startRecording()
        } catch (t: Throwable) {
            stop()
            onError("تعذّر بدء التسجيل: ${t.localizedMessage ?: "خطأ غير معروف"}")
            return
        }

        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            stop()
            onError("الميكروفون لم يبدأ التسجيل. أعد المحاولة أو تحقق من صلاحيات النظام.")
            return
        }

        val job = scope.launch(Dispatchers.IO) {
            val tempBuf = ByteArray(opened.readChunkBytes)
            var lastSpeechFlag = false
            var totalRecordedMs = 0L
            var flatSignalMs = 0L
            var flatAlertSent = false
            var lastElapsedSec = -1
            var consecutiveReadErrors = 0
            var noiseFloor = 0.003f

            try {
                while (isActive && !stopRequested.get()) {
                    val read = recorder.read(tempBuf, 0, tempBuf.size)
                    if (read < 0) {
                        consecutiveReadErrors++
                        if (consecutiveReadErrors >= MAX_CONSECUTIVE_READ_ERRORS) {
                            onError("تعذّر قراءة الصوت من الميكروفون (رمز $read). تحقق من إعدادات المايك.")
                            break
                        }
                        continue
                    }
                    if (read == 0) continue
                    consecutiveReadErrors = 0

                    val pcm16k = downsamplePcm16Mono(
                        pcmData = tempBuf,
                        length = read,
                        srcSampleRate = activeSampleRate,
                        dstSampleRate = SAMPLE_RATE
                    )
                    if (pcm16k.isEmpty()) continue

                    val sliceMs = (pcm16k.size * 1000L) / (SAMPLE_RATE * BYTES_PER_SAMPLE)
                    totalRecordedMs += sliceMs
                    val elapsedSec = (totalRecordedMs / 1000L).toInt()
                    if (elapsedSec != lastElapsedSec) {
                        lastElapsedSec = elapsedSec
                        onElapsedChanged(elapsedSec)
                    }

                    val allZero = isCompletelyZero(pcm16k, pcm16k.size)
                    val floats = pcm16LeToFloatArray(pcm16k, pcm16k.size)
                    val rms = if (allZero) 0f else computeRms(floats)
                    val visualLevel = (rms * 10f).coerceIn(0f, 1f)
                    onLevelChanged(visualLevel)

                    if (allZero) {
                        flatSignalMs += sliceMs
                        if (!flatAlertSent && flatSignalMs >= FLAT_SIGNAL_ALERT_MS) {
                            flatAlertSent = true
                            onSignalFlat(true)
                        }
                    } else {
                        flatSignalMs = 0L
                        if (flatAlertSent) {
                            flatAlertSent = false
                            onSignalFlat(false)
                        }
                    }

                    val adaptiveThreshold = maxOf(
                        MIN_ADAPTIVE_THRESHOLD,
                        minOf(MAX_ADAPTIVE_THRESHOLD, maxOf(INITIAL_SPEECH_RMS_THRESHOLD, noiseFloor * NOISE_FLOOR_MULTIPLIER))
                    )
                    val isVoiced = rms >= adaptiveThreshold
                    if (!isVoiced && !allZero) {
                        noiseFloor = (noiseFloor * 0.92f) + (rms * 0.08f)
                    }
                    if (isVoiced != lastSpeechFlag) {
                        lastSpeechFlag = isVoiced
                        onSpeechDetectedChanged(isVoiced)
                    }

                    // Stream continuously to Tilawa v6 (never drop pauses or soft consonants!)
                    onAudioFrame(floats, SAMPLE_RATE)
                }
            } catch (_: Throwable) {
                // Stopped gracefully or interrupted
            } finally {
                onSpeechDetectedChanged(false)
                onLevelChanged(0f)
                onElapsedChanged(0)
                abandonAudioFocus()
                synchronized(lock) {
                    if (audioRecord === recorder) {
                        audioRecord = null
                    }
                }
                safeReleaseRecorder(recorder)
            }
        }
        synchronized(lock) {
            recordingJob = job
        }
    }

    /**
     * Stops microphone capture and releases all hardware/focus resources cleanly without blocking UI.
     */
    fun stop() {
        stopRequested.set(true)
        val recorderToRelease: AudioRecord?
        val jobToCancel: Job?
        synchronized(lock) {
            recorderToRelease = audioRecord
            audioRecord = null
            jobToCancel = recordingJob
            recordingJob = null
        }
        if (recorderToRelease != null) {
            try {
                if (recorderToRelease.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorderToRelease.stop()
                }
            } catch (_: Throwable) {
            }
        }
        jobToCancel?.cancel()
        abandonAudioFocus()
        if (recorderToRelease != null) {
            safeReleaseRecorder(recorderToRelease)
        }
    }

    private fun safeReleaseRecorder(recorder: AudioRecord) {
        try {
            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                recorder.stop()
            }
        } catch (_: Throwable) {
        }
        try {
            recorder.release()
        } catch (_: Throwable) {
        }
    }
}
