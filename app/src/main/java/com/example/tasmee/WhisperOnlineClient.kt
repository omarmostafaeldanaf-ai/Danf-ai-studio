package com.example.tasmee

import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

sealed class WhisperTranscribeResult {
    data class Success(val text: String, val providerLabel: String) : WhisperTranscribeResult()
    data object MissingApiKey : WhisperTranscribeResult()
    data class Error(val messageAr: String) : WhisperTranscribeResult()
}

private data class WhisperEndpointConfig(
    val url: String,
    val model: String,
    val providerLabel: String
)

/**
 * Online Whisper transcription client supporting Groq Whisper, OpenAI Whisper,
 * and Hugging Face Router API via a single WHISPER_API_KEY injected from AI Studio Secrets.
 */
class WhisperOnlineClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun cleanApiKey(): String =
        BuildConfig.WHISPER_API_KEY
            .trim()
            .removeSurrounding("\"")
            .removeSurrounding("'")
            .trim()

    fun hasConfiguredApiKey(): Boolean {
        val key = cleanApiKey()
        if (key.isEmpty()) return false
        if (key.equals("null", ignoreCase = true)) return false
        if (key == "MY_WHISPER_API_KEY" || key.startsWith("MY_WHISPER_API_KEY")) return false
        return key.length >= 12
    }

    fun activeProviderLabel(): String {
        val key = cleanApiKey()
        return if (hasConfiguredApiKey()) resolveEndpoint(key).providerLabel else ""
    }

    suspend fun transcribeWav(wavBytes: ByteArray): WhisperTranscribeResult = withContext(Dispatchers.IO) {
        val apiKey = cleanApiKey()
        if (!hasConfiguredApiKey()) {
            return@withContext WhisperTranscribeResult.MissingApiKey
        }
        if (wavBytes.size < 44 + 6_400) {
            return@withContext WhisperTranscribeResult.Success(text = "", providerLabel = resolveEndpoint(apiKey).providerLabel)
        }
        val config = resolveEndpoint(apiKey)

        val requestBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "recitation.wav",
                wavBytes.toRequestBody("audio/wav".toMediaType())
            )
            .addFormDataPart("model", config.model)
            .addFormDataPart("language", "ar")
            .addFormDataPart("response_format", "json")
            .addFormDataPart("temperature", "0")
            .addFormDataPart("prompt", "تلاوة القرآن الكريم باللغة العربية الفصحى")
            .build()

        val request = Request.Builder()
            .url(config.url)
            .addHeader("Authorization", "Bearer $apiKey")
            .post(requestBody)
            .build()

        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val detail = parseErrorMessage(body)
                    val friendly = when (response.code) {
                        401, 403 -> "مفتاح Whisper غير صالح أو لا يملك الصلاحية المطلوبة (${response.code})."
                        402 -> "الرصيد غير كافٍ لدى المزود (جرّب مفتاح Groq المجاني)."
                        429 -> "تم تجاوز حد الطلبات مؤقتاً، حاول بعد لحظات."
                        503 -> "خادم Whisper قيد التحميل الآن، حاول مرة أخرى."
                        else -> if (detail.isNotBlank()) "تعذّر التحليل عبر Whisper: $detail" else "تعذّر الاتصال بخادم Whisper (رمز ${response.code})."
                    }
                    return@withContext WhisperTranscribeResult.Error(friendly)
                }
                val text = parseTranscriptText(body)
                WhisperTranscribeResult.Success(
                    text = text,
                    providerLabel = config.providerLabel
                )
            }
        } catch (_: SocketTimeoutException) {
            WhisperTranscribeResult.Error("انتهت مهلة الاتصال بخادم Whisper. حاول مرة أخرى.")
        } catch (_: UnknownHostException) {
            WhisperTranscribeResult.Error("لا يوجد اتصال بالإنترنت للوصول إلى خادم Whisper.")
        } catch (t: Throwable) {
            val detail = t.localizedMessage?.take(80).orEmpty()
            WhisperTranscribeResult.Error(
                if (detail.isNotBlank()) "تعذّر الاتصال بخادم Whisper: $detail"
                else "تعذّر الاتصال بالإنترنت للوصول إلى Whisper."
            )
        }
    }

    private fun parseErrorMessage(rawJson: String): String {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return ""
        return runCatching {
            val obj = JSONObject(trimmed)
            val errObj = obj.optJSONObject("error")
            errObj?.optString("message")?.takeIf { it.isNotBlank() }
                ?: obj.optString("error", "").takeIf { it.isNotBlank() }
                ?: obj.optString("message", "")
        }.getOrDefault("")
    }

    private fun resolveEndpoint(apiKey: String): WhisperEndpointConfig = when {
        apiKey.startsWith("gsk_") -> WhisperEndpointConfig(
            url = "https://api.groq.com/openai/v1/audio/transcriptions",
            model = "whisper-large-v3-turbo",
            providerLabel = "Groq Whisper Large v3 Turbo"
        )
        apiKey.startsWith("sk-") -> WhisperEndpointConfig(
            url = "https://api.openai.com/v1/audio/transcriptions",
            model = "whisper-1",
            providerLabel = "OpenAI Whisper"
        )
        else -> WhisperEndpointConfig(
            url = "https://router.huggingface.co/v1/audio/transcriptions",
            model = "openai/whisper-large-v3-turbo",
            providerLabel = "Hugging Face Whisper Large v3 Turbo"
        )
    }

    private fun parseTranscriptText(rawJson: String): String {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return ""
        return runCatching {
            JSONObject(trimmed).optString("text", "").trim()
        }.getOrDefault("")
    }
}
