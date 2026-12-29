package com.example.data.local

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import com.example.update.UpdateManifest
import com.example.update.UpdateManifestParser
import com.example.update.UpdatePlan
import java.util.concurrent.TimeUnit

data class AppUpdateInfo(
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val downloadUrl: String,
    val apkUrl: String,
    val releaseNotes: String,
    val forceUpdate: Boolean,
    val updatedAt: String,
    val sha256: String = "",
    val contentManifestUrl: String = "",
    val manifest: UpdateManifest? = null,
    val updatePlan: UpdatePlan? = null
) {
    /**
     * Prefers direct APK URL when valid, otherwise falls back to the website download page.
     */
    val preferredUrl: String
        get() = apkUrl.takeIf { isSafeHttpUrl(it) } ?: downloadUrl

    val isDifferentialPatch: Boolean
        get() = updatePlan is UpdatePlan.PatchUpdate

    val expectedDownloadBytes: Long
        get() = when (val p = updatePlan) {
            is UpdatePlan.PatchUpdate -> p.patch.sizeBytes
            is UpdatePlan.FullApkUpdate -> p.sizeBytes
            else -> manifest?.fullApkSizeBytes ?: 0L
        }

    val fullApkSizeBytes: Long
        get() = manifest?.fullApkSizeBytes ?: 0L

    val estimatedSavedBytes: Long
        get() = (updatePlan as? UpdatePlan.PatchUpdate)?.estimatedBytesSaved ?: 0L
}

sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data class UpToDate(val currentVersionName: String) : AppUpdateState
    data class Available(
        val info: AppUpdateInfo,
        val currentVersionName: String
    ) : AppUpdateState
    data class Error(val messageAr: String) : AppUpdateState
}

sealed interface UpdateCheckResult {
    data class UpdateAvailable(val info: AppUpdateInfo) : UpdateCheckResult
    data object UpToDate : UpdateCheckResult
    data class Failed(val messageAr: String) : UpdateCheckResult
}

internal fun isSafeHttpUrl(url: String): Boolean {
    val trimmed = url.trim()
    return (trimmed.startsWith("https://", ignoreCase = true) ||
        trimmed.startsWith("http://", ignoreCase = true)) &&
        trimmed.length > 10 &&
        !trimmed.contains(" ")
}

class AppUpdateChecker(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(9, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /**
     * Reads the real installed versionCode from Android PackageManager, falling back to BuildConfig.
     */
    fun getInstalledVersionCode(): Int {
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            PackageInfoCompat.getLongVersionCode(info).toInt()
        }.getOrElse { BuildConfig.VERSION_CODE }
    }

    /**
     * Reads the real installed versionName from Android PackageManager, falling back to BuildConfig.
     */
    fun getInstalledVersionName(): String {
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            info.versionName?.takeIf { it.isNotBlank() } ?: BuildConfig.VERSION_NAME
        }.getOrElse { BuildConfig.VERSION_NAME }
    }

    fun shouldAutoCheck(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val lastCheck = prefs.getLong(KEY_LAST_CHECK_AT_MS, 0L)
        return (nowMillis - lastCheck) >= AUTO_CHECK_INTERVAL_MS
    }

    fun isVersionDismissed(versionCode: Int): Boolean {
        return prefs.getInt(KEY_DISMISSED_VERSION_CODE, -1) == versionCode
    }

    fun dismissVersion(versionCode: Int) {
        prefs.edit().putInt(KEY_DISMISSED_VERSION_CODE, versionCode).apply()
    }

    fun hasNotifiedVersion(versionCode: Int): Boolean {
        return prefs.getInt(KEY_NOTIFIED_VERSION_CODE, -1) >= versionCode
    }

    fun markNotifiedVersion(versionCode: Int) {
        prefs.edit().putInt(KEY_NOTIFIED_VERSION_CODE, versionCode).apply()
    }

    suspend fun checkForUpdate(
        currentVersionCode: Int = getInstalledVersionCode(),
        expectedPackageName: String = context.packageName.ifBlank { BuildConfig.APPLICATION_ID },
        endpointUrls: List<String> = DEFAULT_ENDPOINTS
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        var lastFailure: UpdateCheckResult.Failed? = null

        for (endpointUrl in endpointUrls.distinct()) {
            val separator = if (endpointUrl.contains("?")) "&" else "?"
            // Cache-busting query bypasses immutable CDN headers so new releases appear immediately.
            val requestUrl = "$endpointUrl${separator}t=${System.currentTimeMillis()}"

            val attempt = runCatching {
                val request = Request.Builder()
                    .url(requestUrl)
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .header("Cache-Control", "no-cache, no-store, must-revalidate")
                    .header("Pragma", "no-cache")
                    .header("Accept", "application/json")
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@use UpdateCheckResult.Failed("تعذر التحقق من التحديثات حالياً (${response.code})")
                    }
                    val body = response.body?.string().orEmpty()
                    val manifest = UpdateManifestParser.parse(body)
                        ?: return@use UpdateCheckResult.Failed("تعذر قراءة بيانات التحديث")

                    if (manifest.packageName.isNotBlank() && manifest.packageName != expectedPackageName) {
                        return@use UpdateCheckResult.UpToDate
                    }

                    prefs.edit().putLong(KEY_LAST_CHECK_AT_MS, System.currentTimeMillis()).apply()

                    val plan = UpdateManifestParser.selectBestPlan(
                        manifest = manifest,
                        installedVersionCode = currentVersionCode,
                        expectedPackageName = expectedPackageName
                    )
                    if (plan !is UpdatePlan.UpToDate) {
                        UpdateCheckResult.UpdateAvailable(fromManifest(manifest, plan))
                    } else {
                        UpdateCheckResult.UpToDate
                    }
                }
            }.getOrElse {
                UpdateCheckResult.Failed("لا يوجد اتصال بالإنترنت حالياً — التطبيق يعمل أوفلاين بشكل طبيعي")
            }

            when (attempt) {
                is UpdateCheckResult.UpdateAvailable, UpdateCheckResult.UpToDate -> return@withContext attempt
                is UpdateCheckResult.Failed -> lastFailure = attempt
            }
        }

        lastFailure ?: UpdateCheckResult.Failed("تعذر التحقق من التحديثات حالياً")
    }

    fun openDownloadUrl(url: String): Boolean {
        val safeUrl = url.trim()
        if (!isSafeHttpUrl(safeUrl)) return false
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    companion object {
        const val GITHUB_VERSION_JSON_URL =
            "https://github.com/omarmostafaeldanaf-ai/Danf-ai-studio/releases/latest/download/version.json"
        const val WEBSITE_VERSION_JSON_URL =
            "https://eldanfapps.ai.studio/apps/com.aistudio.aldanaf.qrmpzk/version.json"
        const val VERSION_JSON_URL = GITHUB_VERSION_JSON_URL

        val DEFAULT_ENDPOINTS = listOf(
            GITHUB_VERSION_JSON_URL,
            WEBSITE_VERSION_JSON_URL
        )

        private const val PREFS_NAME = "app_update_prefs"
        private const val KEY_LAST_CHECK_AT_MS = "last_check_at_ms"
        private const val KEY_DISMISSED_VERSION_CODE = "dismissed_version_code"
        private const val KEY_NOTIFIED_VERSION_CODE = "notified_version_code"
        private const val AUTO_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L

        internal fun fromManifest(manifest: UpdateManifest, plan: UpdatePlan? = null): AppUpdateInfo =
            AppUpdateInfo(
                packageName = manifest.packageName,
                versionCode = manifest.versionCode,
                versionName = manifest.versionName,
                downloadUrl = manifest.downloadUrl,
                apkUrl = manifest.fullApkUrl,
                releaseNotes = manifest.releaseNotes,
                forceUpdate = manifest.forceUpdate,
                updatedAt = manifest.updatedAt,
                sha256 = manifest.fullApkSha256,
                contentManifestUrl = manifest.contentManifestUrl,
                manifest = manifest,
                updatePlan = plan
            )

        internal fun parseUpdateJson(rawJson: String): AppUpdateInfo? {
            val manifest = UpdateManifestParser.parse(rawJson) ?: return null
            return fromManifest(manifest, null)
        }
    }
}
