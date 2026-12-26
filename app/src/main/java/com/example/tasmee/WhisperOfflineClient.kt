package com.example.tasmee

import android.content.Context
import dev.ffmpegkit.whisper.Whisper
import dev.ffmpegkit.whisper.WhisperConfig
import dev.ffmpegkit.whisper.WhisperModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Real on-device offline Whisper engine powered by prebuilt whisper.cpp JNI binaries
 * (`dev.ffmpegkit-maintained:whisper-android`). Loads the user-downloaded GGML Quran model
 * from app-private storage and transcribes recorded 16kHz WAV chunks completely offline.
 */
class WhisperOfflineClient(private val context: Context) {

    private val mutex = Mutex()
    private var loadedModel: WhisperModel? = null
    private var loadedPath: String? = null

    suspend fun transcribeWav(
        modelPath: String,
        wavBytes: ByteArray
    ): WhisperTranscribeResult = withContext(Dispatchers.IO) {
        val modelFile = File(modelPath)
        if (!modelFile.exists() || modelFile.length() < 1_000_000L) {
            return@withContext WhisperTranscribeResult.Error("ملف النموذج غير مكتمل أو غير موجود. أعد تحميله من القائمة.")
        }

        val tempWav = File(context.cacheDir, "tasmee_chunk_${System.nanoTime()}.wav")
        try {
            tempWav.writeBytes(wavBytes)
            mutex.withLock {
                val model = ensureModelLoadedLocked(modelFile.absolutePath)
                val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
                val config = WhisperConfig(
                    language = "ar",
                    translate = false,
                    threads = threads
                )
                val result = Whisper.transcribe(model, tempWav.absolutePath, config)
                WhisperTranscribeResult.Success(
                    text = result.text.trim(),
                    providerLabel = "Whisper أوفلاين (على الجهاز)"
                )
            }
        } catch (_: UnsatisfiedLinkError) {
            WhisperTranscribeResult.Error("التعرف المحلي بـ whisper.cpp يتطلب جهازاً بمعمارية arm64-v8a؛ استخدم وضع أونلاين على المحاكي أو هذا الجهاز.")
        } catch (t: Throwable) {
            WhisperTranscribeResult.Error("تعذّر تحليل الصوت محلياً: ${t.localizedMessage ?: "خطأ في النموذج"}")
        } finally {
            runCatching { tempWav.delete() }
        }
    }

    private suspend fun ensureModelLoadedLocked(path: String): WhisperModel {
        val existing = loadedModel
        if (existing != null && existing.isValid && loadedPath == path) {
            return existing
        }
        releaseLocked()
        val fresh = Whisper.loadModel(context, path)
        loadedModel = fresh
        loadedPath = path
        return fresh
    }

    fun release() {
        val model = loadedModel
        loadedModel = null
        loadedPath = null
        if (model != null) {
            runCatching { Whisper.releaseModel(model) }
        }
    }

    private fun releaseLocked() {
        val model = loadedModel
        loadedModel = null
        loadedPath = null
        if (model != null) {
            runCatching { Whisper.releaseModel(model) }
        }
    }
}
