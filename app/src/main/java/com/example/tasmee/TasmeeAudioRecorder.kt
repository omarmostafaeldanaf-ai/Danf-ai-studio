package com.example.tasmee

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Captures mono 16-bit PCM audio via Android [AudioRecord] with:
 * - Multi-source fallback (`MIC` -> `VOICE_RECOGNITION`)
 * - Multi-sample-rate fallback (`16 kHz` -> `44.1 kHz` -> `48 kHz`) with clean downsampling to 16 kHz
 * - Adaptive noise-floor RMS Voice Activity Detection tuned for soft & loud Quran recitation
 * - Safe final-chunk flush when the user taps Stop (even for quiet recordings)
 * - Explicit error and zero-signal detection so the mic never fails silently
 */
class TasmeeAudioRecorder {

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val CHANNELS = 1
        private const val BYTES_PER_SAMPLE = 2
        private const val READ_CHUNK_MS = 100

        private const val INITIAL_SPEECH_RMS_THRESHOLD = 0.008f
        private const val MIN_ADAPTIVE_THRESHOLD = 0.006f
        private const val MAX_ADAPTIVE_THRESHOLD = 0.045f
        private const val NOISE_FLOOR_MULTIPLIER = 2.4f
        private const val SILENCE_FLUSH_MS = 1_000L
        private const val MIN_SPEECH_MS = 350L
        private const val MAX_CHUNK_MS = 6_000L
        private const val FALLBACK_MAX_BYTES = SAMPLE_RATE * BYTES_PER_SAMPLE * 12 // 12s rolling cap
        private const val FLAT_SIGNAL_ALERT_MS = 2_200L
        private const val MAX_CONSECUTIVE_READ_ERRORS = 6

        private val CANDIDATE_SAMPLE_RATES = intArrayOf(16_000, 44_100, 48_000)
        private val CANDIDATE_AUDIO_SOURCES = intArrayOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION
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
                putInt(16) // PCM subchunk size
                putShort(1.toShort()) // AudioFormat = PCM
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
         * Returns the input slice directly when rates already match.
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

        private fun readSampleLE(buffer: ByteArray, offset: Int): Short {
            val low = buffer[offset].toInt() and 0xFF
            val high = buffer[offset + 1].toInt()
            return ((high shl 8) or low).toShort()
        }

        private fun computeRms(buffer: ByteArray, bytesRead: Int): Float {
            if (bytesRead < 2) return 0f
            var sumSq = 0.0
            val sampleCount = bytesRead / 2
            var i = 0
            while (i + 1 < bytesRead) {
                val sample = readSampleLE(buffer, i) / 32768.0
                sumSq += sample * sample
                i += 2
            }
            return sqrt(sumSq / sampleCount).toFloat().coerceIn(0f, 1f)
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

    private var audioRecord: AudioRecord? = null
    private var recordingJob: Job? = null
    private val stopRequested = AtomicBoolean(false)
    private val flushOnStop = AtomicBoolean(false)

    val isRecording: Boolean
        get() = recordingJob?.isActive == true && !stopRequested.get()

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

    @SuppressLint("MissingPermission")
    fun start(
        scope: CoroutineScope,
        onLevelChanged: (Float) -> Unit,
        onSpeechDetectedChanged: (Boolean) -> Unit,
        onElapsedChanged: (Int) -> Unit,
        onSignalFlat: (Boolean) -> Unit,
        onSpeechChunkReady: (wavBytes: ByteArray, isFinalFlush: Boolean) -> Unit,
        onError: (String) -> Unit
    ) {
        stop(flushPendingAudio = false)
        stopRequested.set(false)
        flushOnStop.set(false)

        val opened = openBestRecorder()
        if (opened == null) {
            onError("تعذّر فتح الميكروفون. تأكد من منح الإذن وعدم استخدام تطبيق آخر للمايك.")
            return
        }

        val recorder = opened.recorder
        val activeSampleRate = opened.sampleRate
        audioRecord = recorder

        try {
            recorder.startRecording()
        } catch (t: Throwable) {
            audioRecord = null
            safeReleaseRecorder(recorder)
            onError("تعذّر بدء التسجيل: ${t.localizedMessage ?: "خطأ غير معروف"}")
            return
        }

        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            audioRecord = null
            safeReleaseRecorder(recorder)
            onError("الميكروفون لم يبدأ التسجيل. أعد المحاولة أو تحقق من صلاحيات النظام.")
            return
        }

        recordingJob = scope.launch(Dispatchers.IO) {
            val tempBuf = ByteArray(opened.readChunkBytes)
            val speechStream = ByteArrayOutputStream(SAMPLE_RATE * BYTES_PER_SAMPLE * 4)
            val fallbackStream = ByteArrayOutputStream(SAMPLE_RATE * BYTES_PER_SAMPLE * 4)
            val preRollFrames = ArrayDeque<ByteArray>(4)
            val maxPreRollFrames = 3 // ~300ms pre-roll to preserve leading ف / و / ق consonants

            var hasSpeech = false
            var lastSpeechFlag = false
            var speechMs = 0L
            var silenceMs = 0L
            var chunkMs = 0L
            var fallbackMs = 0L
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

                    // Keep a bounded rolling buffer of un-sent audio in case the user speaks softly and taps Stop
                    if (fallbackStream.size() + pcm16k.size <= FALLBACK_MAX_BYTES) {
                        fallbackStream.write(pcm16k)
                        fallbackMs += sliceMs
                    } else if (!hasSpeech) {
                        fallbackStream.reset()
                        fallbackStream.write(pcm16k)
                        fallbackMs = sliceMs
                    }

                    val allZero = isCompletelyZero(pcm16k, pcm16k.size)
                    val rms = if (allZero) 0f else computeRms(pcm16k, pcm16k.size)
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

                    // Adaptive noise-floor threshold so quiet mics still trigger speech detection reliably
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

                    if (isVoiced) {
                        if (!hasSpeech) {
                            hasSpeech = true
                            speechMs = 0L
                            silenceMs = 0L
                            chunkMs = 0L
                            // Prepend pre-roll audio so initial consonants are never clipped
                            while (preRollFrames.isNotEmpty()) {
                                val frame = preRollFrames.removeFirst()
                                speechStream.write(frame)
                                chunkMs += (frame.size * 1000L) / (SAMPLE_RATE * BYTES_PER_SAMPLE)
                            }
                        }
                        speechStream.write(pcm16k)
                        speechMs += sliceMs
                        silenceMs = 0L
                        chunkMs += sliceMs
                    } else if (hasSpeech) {
                        speechStream.write(pcm16k)
                        silenceMs += sliceMs
                        chunkMs += sliceMs
                    } else {
                        if (preRollFrames.size >= maxPreRollFrames) {
                            preRollFrames.removeFirst()
                        }
                        preRollFrames.addLast(pcm16k.copyOf())
                    }

                    val shouldFlush = hasSpeech && speechMs >= MIN_SPEECH_MS && (
                        silenceMs >= SILENCE_FLUSH_MS || chunkMs >= MAX_CHUNK_MS
                        )
                    if (shouldFlush) {
                        val pcm = speechStream.toByteArray()
                        speechStream.reset()
                        fallbackStream.reset()
                        preRollFrames.clear()
                        fallbackMs = 0L
                        hasSpeech = false
                        speechMs = 0L
                        silenceMs = 0L
                        chunkMs = 0L
                        onSpeechChunkReady(encodePcm16ToWav(pcm), false)
                    }
                }
            } catch (_: Throwable) {
                // Stopped gracefully or interrupted
            } finally {
                val shouldEmitFinal = flushOnStop.get()
                if (shouldEmitFinal) {
                    val finalPcm = when {
                        hasSpeech && speechMs >= 250L && speechStream.size() >= 6_400 -> speechStream.toByteArray()
                        fallbackMs >= 450L && fallbackStream.size() >= 6_400 && !flatAlertSent -> fallbackStream.toByteArray()
                        else -> ByteArray(0)
                    }
                    if (finalPcm.isNotEmpty()) {
                        onSpeechChunkReady(encodePcm16ToWav(finalPcm), true)
                    }
                }
                onSpeechDetectedChanged(false)
                onLevelChanged(0f)
                onElapsedChanged(0)
                if (audioRecord === recorder) {
                    audioRecord = null
                }
                safeReleaseRecorder(recorder)
            }
        }
    }

    /**
     * Stops recording cleanly without deadlocking the main thread.
     * When [flushPendingAudio] is `true`, the IO loop emits the last buffered audio chunk for transcription.
     */
    fun stop(flushPendingAudio: Boolean = false) {
        flushOnStop.set(flushPendingAudio)
        stopRequested.set(true)
        val recorder = audioRecord
        if (recorder != null) {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            } catch (_: Throwable) {
            }
        }
        if (!flushPendingAudio) {
            val job = recordingJob
            recordingJob = null
            job?.cancel()
            if (recorder != null && audioRecord === recorder) {
                audioRecord = null
                safeReleaseRecorder(recorder)
            }
        } else {
            recordingJob = null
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
