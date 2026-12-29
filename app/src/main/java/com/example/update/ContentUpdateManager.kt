package com.example.update

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class ContentFileSpec(
    val id: String,
    val relativePath: String,
    val category: String,
    val version: Int,
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
    val optional: Boolean = false
)

data class ContentManifest(
    val schemaVersion: Int = 1,
    val contentVersion: Int,
    val updatedAt: String = "",
    val files: List<ContentFileSpec>
)

data class ContentSyncSummary(
    val downloadedFiles: Int,
    val skippedUnchangedFiles: Int,
    val cleanedObsoleteFiles: Int,
    val failedFiles: List<String>,
    val totalBytesDownloaded: Long,
    val contentVersion: Int
)

/**
 * Independent, atomic content update manager for downloadable large assets
 * (audio packs, catalogs, images, databases) kept outside the core APK.
 *
 * Safeguards:
 * - Strict path confinement prevents directory traversal (`..` / absolute paths).
 * - Downloads only new or modified files (skips unchanged SHA-256 matches).
 * - Supports HTTP Range resume and retry via [ResumableDownloader].
 * - Verifies SHA-256 before atomic replacement; refuses to overwrite files in [inUseIds].
 * - Cleans up obsolete files safely once no longer referenced by the active manifest.
 * - Does not move or break existing bundled `assets/` or `res/raw/` files.
 */
class ContentUpdateManager(
    context: Context,
    private val contentRoot: File = File(context.noBackupFilesDir, "content_updates"),
    private val downloader: ResumableDownloader = ResumableDownloader(),
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val allowInsecureForTests: Boolean = false
) {

    private val stateFile = File(contentRoot, STATE_FILE_NAME)

    suspend fun fetchManifest(url: String): ContentManifest? = withContext(Dispatchers.IO) {
        if (!isSafeUpdateUrl(url, allowInsecureForTests)) return@withContext null
        runCatching {
            val sep = if (url.contains("?")) "&" else "?"
            val req = Request.Builder()
                .url("$url${sep}t=${System.currentTimeMillis()}")
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Accept", "application/json")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                parseManifest(resp.body?.string().orEmpty(), allowInsecureForTests)
            }
        }.getOrNull()
    }

    fun getLocalContentVersion(): Int = readState().optInt("contentVersion", 0)

    fun resolveSafeFile(relativePath: String): File? {
        val cleaned = relativePath.trim().replace('\\', '/')
        if (cleaned.isBlank() || cleaned.startsWith("/") || cleaned.contains("..")) return null
        contentRoot.mkdirs()
        val rootCanonical = contentRoot.canonicalPath
        val candidate = File(contentRoot, cleaned)
        val candidateCanonical = candidate.canonicalPath
        return if (candidateCanonical.startsWith(rootCanonical + File.separator)) candidate else null
    }

    suspend fun syncContent(
        manifest: ContentManifest,
        includeOptional: Boolean = false,
        inUseIds: Set<String> = emptySet(),
        onFileProgress: ((fileId: String, downloaded: Long, total: Long) -> Unit)? = null
    ): ContentSyncSummary = withContext(Dispatchers.IO) {
        contentRoot.mkdirs()
        val state = readState()
        val trackedFiles = state.optJSONObject("files") ?: JSONObject()

        val activeSpecs = manifest.files.filter { includeOptional || !it.optional }
        val activeIds = activeSpecs.map { it.id }.toSet()

        var downloadedCount = 0
        var skippedCount = 0
        var bytesDownloaded = 0L
        val failed = mutableListOf<String>()

        for (spec in activeSpecs) {
            val target = resolveSafeFile(spec.relativePath)
            if (target == null) {
                failed += spec.id
                continue
            }

            // Skip unchanged files whose SHA-256 already matches on disk.
            if (target.exists() &&
                spec.sha256.isNotBlank() &&
                UpdateCryptoVerifier.verifyFileSha256(target, spec.sha256)
            ) {
                skippedCount++
                trackedFiles.put(spec.id, fileStateJson(spec))
                continue
            }

            // Never overwrite a file currently being used by audio/reader components.
            if (spec.id in inUseIds && target.exists()) {
                skippedCount++
                continue
            }

            val outcome = downloader.download(
                url = spec.url,
                targetFile = target,
                expectedSizeBytes = spec.sizeBytes,
                expectedSha256 = spec.sha256,
                onProgress = { dl, total -> onFileProgress?.invoke(spec.id, dl, total) }
            )

            when (outcome) {
                is DownloadOutcome.Success -> {
                    downloadedCount++
                    bytesDownloaded += outcome.bytesTotal
                    trackedFiles.put(spec.id, fileStateJson(spec))
                }
                is DownloadOutcome.Failed -> {
                    failed += spec.id
                }
            }
        }

        // Safely clean up obsolete tracked files that are no longer in the manifest and not in use.
        var cleanedCount = 0
        val existingKeys = trackedFiles.keys().asSequence().toList()
        for (oldId in existingKeys) {
            if (oldId in activeIds || oldId in inUseIds) continue
            val oldObj = trackedFiles.optJSONObject(oldId) ?: continue
            val oldRelPath = oldObj.optString("relativePath", "")
            val oldFile = resolveSafeFile(oldRelPath)
            if (oldFile != null && oldFile.exists() && oldFile.delete()) {
                cleanedCount++
            }
            trackedFiles.remove(oldId)
        }

        state.put("contentVersion", if (failed.isEmpty()) manifest.contentVersion else getLocalContentVersion())
        state.put("updatedAt", manifest.updatedAt)
        state.put("files", trackedFiles)
        writeStateAtomic(state)

        ContentSyncSummary(
            downloadedFiles = downloadedCount,
            skippedUnchangedFiles = skippedCount,
            cleanedObsoleteFiles = cleanedCount,
            failedFiles = failed,
            totalBytesDownloaded = bytesDownloaded,
            contentVersion = manifest.contentVersion
        )
    }

    private fun fileStateJson(spec: ContentFileSpec): JSONObject = JSONObject()
        .put("relativePath", spec.relativePath)
        .put("category", spec.category)
        .put("version", spec.version)
        .put("sizeBytes", spec.sizeBytes)
        .put("sha256", spec.sha256.lowercase())

    private fun readState(): JSONObject {
        if (!stateFile.exists()) return JSONObject()
        return runCatching { JSONObject(stateFile.readText(Charsets.UTF_8)) }.getOrElse { JSONObject() }
    }

    private fun writeStateAtomic(state: JSONObject) {
        val temp = File(contentRoot, "$STATE_FILE_NAME.tmp")
        temp.writeText(state.toString(2), Charsets.UTF_8)
        if (stateFile.exists()) stateFile.delete()
        if (!temp.renameTo(stateFile)) {
            temp.copyTo(stateFile, overwrite = true)
            temp.delete()
        }
    }

    companion object {
        private const val STATE_FILE_NAME = "content_state.json"

        fun parseManifest(rawJson: String, allowInsecureForTests: Boolean = false): ContentManifest? {
            val trimmed = rawJson.trim().removePrefix("\uFEFF")
            if (!trimmed.startsWith("{")) return null
            return runCatching {
                val obj = JSONObject(trimmed)
                val version = obj.optInt("contentVersion", 0)
                if (version <= 0) return@runCatching null
                val arr = obj.optJSONArray("files") ?: JSONArray()
                val files = ArrayList<ContentFileSpec>(arr.length())
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val id = item.optString("id", "").trim()
                    val rel = item.optString("relativePath", "").trim()
                    val url = item.optString("url", "").trim()
                    val sha = item.optString("sha256", "").trim().lowercase()
                    val size = item.optLong("sizeBytes", 0L).coerceAtLeast(0L)
                    if (id.isBlank() || rel.isBlank() || rel.contains("..") || rel.startsWith("/") ||
                        !isSafeUpdateUrl(url, allowInsecureForTests) || !isValidSha256Hex(sha)
                    ) {
                        continue
                    }
                    files += ContentFileSpec(
                        id = id,
                        relativePath = rel,
                        category = item.optString("category", "general").trim(),
                        version = item.optInt("version", version),
                        url = url,
                        sizeBytes = size,
                        sha256 = sha,
                        optional = item.optBoolean("optional", false)
                    )
                }
                ContentManifest(
                    schemaVersion = obj.optInt("schemaVersion", 1),
                    contentVersion = version,
                    updatedAt = obj.optString("updatedAt", "").trim(),
                    files = files
                )
            }.getOrNull()
        }

        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}
