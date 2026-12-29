package com.example.update

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale

enum class PatchFormat(val wireName: String, val extension: String) {
    BSDZST10("bsdzst10", ".bsdz"),
    BSDIFF40("bsdiff40", ".bsdiff");

    companion object {
        fun fromWireName(raw: String): PatchFormat? = when (raw.trim().lowercase(Locale.US)) {
            "bsdzst10", "bsdz", "bsdiff+zstd", "zstd" -> BSDZST10
            "bsdiff40", "bsdiff", "bzip2" -> BSDIFF40
            else -> null
        }
    }
}

data class UpdatePatchInfo(
    val fromVersionCode: Int,
    val toVersionCode: Int,
    val format: PatchFormat,
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
    val baseApkSha256: String = ""
) {
    val isValid: Boolean
        get() = fromVersionCode > 0 &&
            toVersionCode > fromVersionCode &&
            sizeBytes > 0L &&
            isValidSha256Hex(sha256) &&
            isSafeUpdateUrl(url)
}

data class UpdateManifest(
    val schemaVersion: Int = 2,
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val minSupportedVersionCode: Int = 1,
    val releaseNotes: String = "",
    val forceUpdate: Boolean = false,
    val updatedAt: String = "",
    val fullApkUrl: String = "",
    val fullApkSizeBytes: Long = 0L,
    val fullApkSha256: String = "",
    val downloadUrl: String = "",
    val patches: List<UpdatePatchInfo> = emptyList(),
    val contentManifestUrl: String = "",
    val signingCertSha256: String = ""
) {
    val preferredFullApkUrl: String
        get() = fullApkUrl.takeIf { isSafeUpdateUrl(it) } ?: downloadUrl
}

sealed class UpdatePlan {
    data object UpToDate : UpdatePlan()

    data class PatchUpdate(
        val manifest: UpdateManifest,
        val patch: UpdatePatchInfo,
        val fallbackFullApkUrl: String,
        val estimatedBytesSaved: Long
    ) : UpdatePlan()

    data class FullApkUpdate(
        val manifest: UpdateManifest,
        val url: String,
        val sizeBytes: Long,
        val sha256: String,
        val reason: String
    ) : UpdatePlan()
}

fun isValidSha256Hex(value: String): Boolean {
    val trimmed = value.trim()
    if (trimmed.length != 64) return false
    return trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
}

/**
 * Allows only HTTPS URLs for remote update/content downloads.
 * Rejects `http://`, `file://`, `javascript:`, `content://`, credentials-in-URL, or blank hosts.
 */
fun isSafeUpdateUrl(url: String, allowInsecureForTests: Boolean = false): Boolean {
    val trimmed = url.trim()
    if (trimmed.length < 10 || trimmed.any { it.isWhitespace() }) return false
    return runCatching {
        val uri = URI(trimmed)
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return@runCatching false
        val schemeAllowed = scheme == "https" || (allowInsecureForTests && scheme == "http")
        schemeAllowed && !uri.host.isNullOrBlank() && uri.userInfo == null
    }.getOrDefault(false)
}

object UpdateManifestParser {

    /**
     * Parses both the v2 differential update manifest and legacy v1 `version.json`.
     */
    fun parse(rawJson: String, allowInsecureForTests: Boolean = false): UpdateManifest? {
        val trimmed = rawJson.trim().removePrefix("\uFEFF")
        if (!trimmed.startsWith("{")) return null
        return runCatching {
            val obj = JSONObject(trimmed)
            val versionCode = obj.optInt("versionCode", obj.optInt("latestVersionCode", -1))
            if (versionCode < 0) return@runCatching null
            val versionName = obj.optString("versionName", obj.optString("latestVersionName", "")).trim()
            if (versionName.isBlank()) return@runCatching null

            val rawFullApkUrl = obj.optString("fullApkUrl", obj.optString("apkUrl", "")).trim()
            val rawDownloadUrl = obj.optString("downloadUrl", "").trim()
            val fullApkUrl = rawFullApkUrl.takeIf { isSafeUpdateUrl(it, allowInsecureForTests) }.orEmpty()
            val downloadUrl = rawDownloadUrl.takeIf { isSafeUpdateUrl(it, allowInsecureForTests) }.orEmpty()
            if (fullApkUrl.isBlank() && downloadUrl.isBlank()) return@runCatching null

            val fullApkSha = obj.optString("fullApkSha256", obj.optString("sha256", "")).trim().lowercase(Locale.US)
            val fullApkSize = obj.optLong("fullApkSizeBytes", obj.optLong("apkSizeBytes", 0L)).coerceAtLeast(0L)
            val rawContentUrl = obj.optString("contentManifestUrl", "").trim()
            val contentUrl = rawContentUrl.takeIf { isSafeUpdateUrl(it, allowInsecureForTests) }.orEmpty()

            val patches = parsePatches(obj.optJSONArray("patches"), versionCode, allowInsecureForTests)

            UpdateManifest(
                schemaVersion = obj.optInt("schemaVersion", if (patches.isNotEmpty()) 2 else 1),
                packageName = obj.optString("packageName", "").trim(),
                versionCode = versionCode,
                versionName = versionName,
                minSupportedVersionCode = obj.optInt("minSupportedVersionCode", 1).coerceAtLeast(1),
                releaseNotes = obj.optString("releaseNotes", "").trim(),
                forceUpdate = obj.optBoolean("forceUpdate", false),
                updatedAt = obj.optString("updatedAt", "").trim(),
                fullApkUrl = fullApkUrl,
                fullApkSizeBytes = fullApkSize,
                fullApkSha256 = fullApkSha,
                downloadUrl = downloadUrl,
                patches = patches,
                contentManifestUrl = contentUrl,
                signingCertSha256 = obj.optString("signingCertSha256", "").trim().lowercase(Locale.US)
            )
        }.getOrNull()
    }

    private fun parsePatches(
        array: JSONArray?,
        targetVersionCode: Int,
        allowInsecureForTests: Boolean
    ): List<UpdatePatchInfo> {
        if (array == null || array.length() == 0) return emptyList()
        val list = ArrayList<UpdatePatchInfo>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val fromCode = item.optInt("fromVersionCode", -1)
            val toCode = item.optInt("toVersionCode", targetVersionCode)
            val format = PatchFormat.fromWireName(item.optString("format", "bsdzst10")) ?: continue
            val url = item.optString("url", "").trim()
            val sizeBytes = item.optLong("sizeBytes", 0L)
            val sha256 = item.optString("sha256", "").trim().lowercase(Locale.US)
            val baseSha = item.optString("baseApkSha256", "").trim().lowercase(Locale.US)
            if (fromCode > 0 &&
                toCode == targetVersionCode &&
                sizeBytes > 0L &&
                isValidSha256Hex(sha256) &&
                isSafeUpdateUrl(url, allowInsecureForTests)
            ) {
                list += UpdatePatchInfo(
                    fromVersionCode = fromCode,
                    toVersionCode = toCode,
                    format = format,
                    url = url,
                    sizeBytes = sizeBytes,
                    sha256 = sha256,
                    baseApkSha256 = baseSha
                )
            }
        }
        return list
    }

    /**
     * Selects the smallest compatible update path for [installedVersionCode].
     * Automatically falls back to the full APK if no matching patch exists, if base APK hash mismatches,
     * or if patching is not meaningfully smaller than the full APK.
     */
    fun selectBestPlan(
        manifest: UpdateManifest,
        installedVersionCode: Int,
        installedBaseApkSha256: String? = null,
        expectedPackageName: String? = null,
        allowInsecureForTests: Boolean = false
    ): UpdatePlan {
        if (expectedPackageName != null &&
            manifest.packageName.isNotBlank() &&
            manifest.packageName != expectedPackageName
        ) {
            return UpdatePlan.UpToDate
        }
        if (manifest.versionCode <= installedVersionCode) {
            return UpdatePlan.UpToDate
        }

        val fullUrl = manifest.fullApkUrl.takeIf { isSafeUpdateUrl(it, allowInsecureForTests) }
            ?: manifest.downloadUrl
        val forceFull = installedVersionCode < manifest.minSupportedVersionCode

        if (!forceFull && isValidSha256Hex(manifest.fullApkSha256)) {
            val matchingPatch = manifest.patches
                .filter { patch ->
                    patch.fromVersionCode == installedVersionCode &&
                        patch.toVersionCode == manifest.versionCode &&
                        patch.sizeBytes > 0L &&
                        isValidSha256Hex(patch.sha256) &&
                        isSafeUpdateUrl(patch.url, allowInsecureForTests) &&
                        (patch.baseApkSha256.isBlank() ||
                            installedBaseApkSha256.isNullOrBlank() ||
                            patch.baseApkSha256.equals(installedBaseApkSha256, ignoreCase = true))
                }
                .minByOrNull { it.sizeBytes }

            if (matchingPatch != null) {
                val savings = if (manifest.fullApkSizeBytes > 0L) {
                    manifest.fullApkSizeBytes - matchingPatch.sizeBytes
                } else {
                    0L
                }
                val patchIsSmaller = manifest.fullApkSizeBytes <= 0L ||
                    matchingPatch.sizeBytes < (manifest.fullApkSizeBytes * 0.90).toLong()
                if (patchIsSmaller) {
                    return UpdatePlan.PatchUpdate(
                        manifest = manifest,
                        patch = matchingPatch,
                        fallbackFullApkUrl = fullUrl,
                        estimatedBytesSaved = savings.coerceAtLeast(0L)
                    )
                }
            }
        }

        val reason = when {
            forceFull -> "تحديث رئيسي يتطلب النسخة الكاملة"
            manifest.patches.none { it.fromVersionCode == installedVersionCode } -> "لا يوجد باتش مباشر لإصدارك الحالي"
            else -> "النسخة الكاملة أوفر لهذا التحديث"
        }
        return UpdatePlan.FullApkUpdate(
            manifest = manifest,
            url = fullUrl,
            sizeBytes = manifest.fullApkSizeBytes,
            sha256 = manifest.fullApkSha256,
            reason = reason
        )
    }
}

fun formatBytesArabic(bytes: Long): String {
    if (bytes <= 0L) return "غير محدد"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    return when {
        mb >= 1.0 -> String.format(Locale.US, "%.1f م.ب", mb)
        kb >= 1.0 -> String.format(Locale.US, "%.0f ك.ب", kb)
        else -> "$bytes بايت"
    }
}
