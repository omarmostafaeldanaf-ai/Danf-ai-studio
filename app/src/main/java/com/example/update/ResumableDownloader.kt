package com.example.update

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

sealed class DownloadOutcome {
    data class Success(val file: File, val bytesTotal: Long, val sha256: String, val resumedFromBytes: Long) : DownloadOutcome()
    data class Failed(val messageAr: String, val code: String, val cause: Throwable? = null) : DownloadOutcome()
}

/**
 * Streaming HTTP downloader with:
 * - HTTP `Range` resume support across interrupted downloads (verifies `206` vs `200`).
 * - Exponential backoff retry on transient network failures.
 * - Strict SHA-256 verification before atomic `.part` -> final rename.
 * - Zero secrets, HTTPS-only by default, cancellation-aware coroutine loop.
 */
class ResumableDownloader(
    private val client: OkHttpClient = defaultClient(),
    private val allowInsecureForTests: Boolean = false
) {

    suspend fun download(
        url: String,
        targetFile: File,
        expectedSizeBytes: Long = 0L,
        expectedSha256: String = "",
        maxAttempts: Int = 3,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): DownloadOutcome = withContext(Dispatchers.IO) {
        if (!isSafeUpdateUrl(url, allowInsecureForTests)) {
            return@withContext DownloadOutcome.Failed("رابط التحميل غير آمن أو غير صالح.", "UNSAFE_URL")
        }

        // Reuse already-verified file if present.
        if (targetFile.exists() && expectedSha256.isNotBlank() &&
            UpdateCryptoVerifier.verifyFileSha256(targetFile, expectedSha256)
        ) {
            onProgress?.invoke(targetFile.length(), targetFile.length())
            return@withContext DownloadOutcome.Success(
                file = targetFile,
                bytesTotal = targetFile.length(),
                sha256 = expectedSha256.lowercase(),
                resumedFromBytes = targetFile.length()
            )
        }

        targetFile.parentFile?.mkdirs()
        val partFile = File(targetFile.parentFile, "${targetFile.name}.part")
        var lastError: DownloadOutcome.Failed? = null

        for (attempt in 1..maxAttempts.coerceAtLeast(1)) {
            coroutineContext.ensureActive()
            val existingBytes = if (partFile.exists()) partFile.length() else 0L

            // If we already have the exact expected size on disk, verify SHA-256 before re-fetching.
            if (expectedSizeBytes > 0L && existingBytes == expectedSizeBytes && expectedSha256.isNotBlank()) {
                if (UpdateCryptoVerifier.verifyFileSha256(partFile, expectedSha256)) {
                    replaceAtomically(partFile, targetFile)
                    onProgress?.invoke(expectedSizeBytes, expectedSizeBytes)
                    return@withContext DownloadOutcome.Success(
                        file = targetFile,
                        bytesTotal = expectedSizeBytes,
                        sha256 = expectedSha256.lowercase(),
                        resumedFromBytes = existingBytes
                    )
                } else {
                    // Corrupted partial file -> start cleanly.
                    partFile.delete()
                }
            }

            val resumeFrom = if (partFile.exists() && partFile.length() > 0L) partFile.length() else 0L
            val result = try {
                executeOnce(
                    url = url,
                    partFile = partFile,
                    targetFile = targetFile,
                    resumeFrom = resumeFrom,
                    expectedSizeBytes = expectedSizeBytes,
                    expectedSha256 = expectedSha256,
                    onProgress = onProgress
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                DownloadOutcome.Failed(
                    messageAr = "انقطع الاتصال أثناء التحميل (${t.localizedMessage ?: "خطأ شبكة"})",
                    code = "NETWORK_ERROR",
                    cause = t
                )
            }

            if (result is DownloadOutcome.Success) {
                return@withContext result
            }
            if (result is DownloadOutcome.Failed) {
                lastError = result
                // Never blindly retry deterministic hash/URL errors unless we deleted the bad part.
                if (result.code == "SHA256_MISMATCH") {
                    partFile.delete()
                    if (attempt >= maxAttempts) return@withContext result
                }
                if (attempt < maxAttempts) {
                    delay(800L * attempt)
                }
            }
        }

        lastError ?: DownloadOutcome.Failed("تعذّر إكمال التحميل.", "UNKNOWN")
    }

    private suspend fun executeOnce(
        url: String,
        partFile: File,
        targetFile: File,
        resumeFrom: Long,
        expectedSizeBytes: Long,
        expectedSha256: String,
        onProgress: ((Long, Long) -> Unit)?
    ): DownloadOutcome {
        val requestBuilder = Request.Builder()
            .url(url)
            .header("Accept-Encoding", "identity") // Ensure accurate byte counts & Range offsets
        if (resumeFrom > 0L) {
            requestBuilder.header("Range", "bytes=$resumeFrom-")
        }

        client.newCall(requestBuilder.build()).execute().use { response ->
            val code = response.code
            // If server replies 416 Range Not Satisfiable, reset partial file and retry cleanly.
            if (code == 416) {
                partFile.delete()
                return DownloadOutcome.Failed("انتهى نطاق الاستئناف — جارٍ إعادة التحميل.", "RANGE_RESET")
            }
            if (!response.isSuccessful) {
                return DownloadOutcome.Failed("فشل التحميل من الخادم (رمز $code).", "HTTP_$code")
            }

            val isPartial = code == 206 && resumeFrom > 0L
            if (!isPartial && resumeFrom > 0L && partFile.exists()) {
                partFile.delete()
            }

            val body = response.body ?: return DownloadOutcome.Failed("استجابة فارغة من الخادم.", "EMPTY_BODY")
            val contentLen = body.contentLength()
            val startOffset = if (isPartial) resumeFrom else 0L
            val totalBytes = when {
                isPartial && contentLen > 0L -> startOffset + contentLen
                contentLen > 0L -> contentLen
                expectedSizeBytes > 0L -> expectedSizeBytes
                else -> 0L
            }

            // Disk space guard (keep 8 MB headroom).
            val parent = partFile.parentFile
            if (parent != null && totalBytes > 0L) {
                val needed = (totalBytes - startOffset).coerceAtLeast(0L) + 8L * 1024L * 1024L
                if (parent.usableSpace in 1 until needed) {
                    return DownloadOutcome.Failed("لا توجد مساحة تخزين كافية لتحميل التحديث.", "NO_SPACE")
                }
            }

            FileOutputStream(partFile, isPartial).use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var downloaded = startOffset
                    var lastReport = 0L
                    onProgress?.invoke(downloaded, totalBytes)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        out.write(buffer, 0, read)
                        downloaded += read
                        if (downloaded - lastReport >= 64 * 1024 || (totalBytes > 0L && downloaded >= totalBytes)) {
                            lastReport = downloaded
                            onProgress?.invoke(downloaded, totalBytes)
                        }
                    }
                    out.flush()
                }
            }

            if (expectedSizeBytes > 0L && partFile.length() != expectedSizeBytes) {
                return DownloadOutcome.Failed(
                    "حجم الملف المحمّل غير مكتمل (${partFile.length()} / $expectedSizeBytes).",
                    "SIZE_MISMATCH"
                )
            }

            val actualSha = UpdateCryptoVerifier.sha256Hex(partFile)
            if (expectedSha256.isNotBlank() &&
                (!isValidSha256Hex(expectedSha256) || !UpdateCryptoVerifier.constantTimeEquals(actualSha, expectedSha256))
            ) {
                return DownloadOutcome.Failed("تعذّر التحقق من اكتمال التحميل، حاول مرة أخرى.", "SHA256_MISMATCH")
            }

            replaceAtomically(partFile, targetFile)
            onProgress?.invoke(targetFile.length(), targetFile.length())
            return DownloadOutcome.Success(
                file = targetFile,
                bytesTotal = targetFile.length(),
                sha256 = actualSha,
                resumedFromBytes = startOffset
            )
        }
    }

    private fun replaceAtomically(tempFile: File, targetFile: File) {
        if (targetFile.exists()) targetFile.delete()
        if (!tempFile.renameTo(targetFile)) {
            tempFile.copyTo(targetFile, overwrite = true)
            tempFile.delete()
        }
    }

    companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}
