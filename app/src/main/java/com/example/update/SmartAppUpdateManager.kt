package com.example.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.data.local.AppUpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

sealed class SmartUpdateStage {
    data object Idle : SmartUpdateStage()

    data class Downloading(
        val isPatch: Boolean,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val fallbackNote: String = ""
    ) : SmartUpdateStage() {
        val progress: Float
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }

    data class Patching(
        val writtenBytes: Long,
        val totalBytes: Long
    ) : SmartUpdateStage() {
        val progress: Float
            get() = if (totalBytes > 0L) (writtenBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }

    data object Verifying : SmartUpdateStage()

    data class ReadyToInstall(
        val apkFile: File,
        val versionName: String,
        val versionCode: Int,
        val usedDifferentialPatch: Boolean,
        val downloadedBytes: Long,
        val savedBytes: Long
    ) : SmartUpdateStage()

    data class NeedsInstallPermission(
        val apkFile: File,
        val versionName: String,
        val versionCode: Int
    ) : SmartUpdateStage()

    data class Failed(
        val messageAr: String,
        val code: String,
        val canRetryFullApk: Boolean = true
    ) : SmartUpdateStage()
}

/**
 * End-to-end manager for smart differential APK updates:
 * - Selects the smallest compatible patch (`BSDZST10` / `BSDIFF40`) vs full APK.
 * - Downloads with HTTP Range resume and verifies SHA-256.
 * - Reconstructs the exact signed APK locally from the installed base APK (`sourceDir`).
 * - Automatically falls back to the full APK if patching fails for any reason.
 * - Verifies reconstructed APK SHA-256, packageName, versionCode, and signing certificate match.
 * - Hands off safely to Android's supported package installer via `FileProvider` (never silent).
 */
class SmartAppUpdateManager(
    private val context: Context,
    private val downloader: ResumableDownloader = ResumableDownloader(),
    private val updatesDir: File = File(context.cacheDir, "updates"),
    private val allowInsecureForTests: Boolean = false
) {

    private val checker = AppUpdateChecker(context)
    private val _stage = MutableStateFlow<SmartUpdateStage>(SmartUpdateStage.Idle)
    val stage: StateFlow<SmartUpdateStage> = _stage.asStateFlow()

    fun resetState() {
        _stage.value = SmartUpdateStage.Idle
    }

    fun cleanupOldUpdateFiles(keepFile: File? = null) {
        if (!updatesDir.exists()) return
        updatesDir.listFiles()?.forEach { file ->
            if (keepFile == null || file.canonicalPath != keepFile.canonicalPath) {
                runCatching { file.delete() }
            }
        }
    }

    fun computeInstalledBaseApkSha256(): String? = runCatching {
        val baseApk = File(context.applicationInfo.sourceDir)
        if (baseApk.exists() && baseApk.canRead()) UpdateCryptoVerifier.sha256Hex(baseApk) else null
    }.getOrNull()

    fun canRequestPackageInstalls(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun buildManageUnknownSourcesIntent(): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        } else {
            null
        }
    }

    suspend fun downloadAndPrepareUpdate(
        plan: UpdatePlan,
        forceFullApk: Boolean = false,
        baseApkOverride: File? = null,
        installedCertsOverride: Set<String>? = null
    ): SmartUpdateStage = withContext(Dispatchers.IO) {
        val manifest = when (plan) {
            is UpdatePlan.PatchUpdate -> plan.manifest
            is UpdatePlan.FullApkUpdate -> plan.manifest
            UpdatePlan.UpToDate -> return@withContext SmartUpdateStage.Idle
        }

        val installedVersionCode = checker.getInstalledVersionCode()
        val expectedPkg = context.packageName
        updatesDir.mkdirs()

        val targetApk = File(updatesDir, "aldanaf-v${manifest.versionCode}.apk")
        var usedPatch = false
        var actualDownloadedBytes = 0L
        var savedBytes = 0L

        // Try differential patch first when applicable and not forced to full APK.
        if (!forceFullApk && plan is UpdatePlan.PatchUpdate) {
            val baseApk = baseApkOverride ?: File(context.applicationInfo.sourceDir)
            if (baseApk.exists() && baseApk.canRead()) {
                val patchFile = File(
                    updatesDir,
                    "patch-${plan.patch.fromVersionCode}-to-${plan.patch.toVersionCode}${plan.patch.format.extension}"
                )
                _stage.value = SmartUpdateStage.Downloading(
                    isPatch = true,
                    downloadedBytes = 0L,
                    totalBytes = plan.patch.sizeBytes
                )
                val patchDl = downloader.download(
                    url = plan.patch.url,
                    targetFile = patchFile,
                    expectedSizeBytes = plan.patch.sizeBytes,
                    expectedSha256 = plan.patch.sha256,
                    onProgress = { dl, total ->
                        _stage.value = SmartUpdateStage.Downloading(
                            isPatch = true,
                            downloadedBytes = dl,
                            totalBytes = if (total > 0L) total else plan.patch.sizeBytes
                        )
                    }
                )

                if (patchDl is DownloadOutcome.Success) {
                    actualDownloadedBytes = patchDl.bytesTotal
                    _stage.value = SmartUpdateStage.Patching(0L, manifest.fullApkSizeBytes)
                    val patchSucceeded = runCatching {
                        BsDiffPatcher.applyPatch(
                            oldFile = baseApk,
                            patchFile = patchFile,
                            outputFile = targetApk,
                            expectedOutputSha256 = manifest.fullApkSha256,
                            onProgress = { written, total ->
                                _stage.value = SmartUpdateStage.Patching(written, total)
                            }
                        )
                    }.isSuccess

                    runCatching { patchFile.delete() }

                    if (patchSucceeded) {
                        usedPatch = true
                        savedBytes = plan.estimatedBytesSaved
                    } else {
                        runCatching { targetApk.delete() }
                    }
                } else {
                    runCatching { patchFile.delete() }
                }
            }
        }

        // Fall back to full APK when patch isn't available or patch verification/apply failed.
        if (!usedPatch) {
            val fullUrl = when (plan) {
                is UpdatePlan.PatchUpdate -> plan.fallbackFullApkUrl
                is UpdatePlan.FullApkUpdate -> plan.url
                UpdatePlan.UpToDate -> ""
            }
            if (!isSafeUpdateUrl(fullUrl, allowInsecureForTests)) {
                val fail = SmartUpdateStage.Failed(
                    messageAr = "تعذّر العثور على رابط تحميل مباشر للتحديث.",
                    code = "MISSING_FULL_URL",
                    canRetryFullApk = false
                )
                _stage.value = fail
                return@withContext fail
            }

            val fallbackNote = if (plan is UpdatePlan.PatchUpdate && !forceFullApk) {
                "تعذّر تطبيق التحديث التفاضلي — جارٍ تحميل النسخة الكاملة كبديل آمن..."
            } else {
                ""
            }
            _stage.value = SmartUpdateStage.Downloading(
                isPatch = false,
                downloadedBytes = 0L,
                totalBytes = manifest.fullApkSizeBytes,
                fallbackNote = fallbackNote
            )
            val fullDl = downloader.download(
                url = fullUrl,
                targetFile = targetApk,
                expectedSizeBytes = manifest.fullApkSizeBytes,
                expectedSha256 = manifest.fullApkSha256,
                onProgress = { dl, total ->
                    _stage.value = SmartUpdateStage.Downloading(
                        isPatch = false,
                        downloadedBytes = dl,
                        totalBytes = if (total > 0L) total else manifest.fullApkSizeBytes,
                        fallbackNote = fallbackNote
                    )
                }
            )
            if (fullDl is DownloadOutcome.Failed) {
                val fail = SmartUpdateStage.Failed(
                    messageAr = fullDl.messageAr,
                    code = fullDl.code,
                    canRetryFullApk = true
                )
                _stage.value = fail
                return@withContext fail
            }
            actualDownloadedBytes = (fullDl as DownloadOutcome.Success).bytesTotal
        }

        // Final integrity + signature verification before ANY installation prompt.
        _stage.value = SmartUpdateStage.Verifying
        val verification = UpdateCryptoVerifier.verifyApkForInstall(
            context = context,
            apkFile = targetApk,
            expectedPackageName = expectedPkg,
            installedVersionCode = installedVersionCode,
            expectedVersionCode = manifest.versionCode,
            expectedSha256 = manifest.fullApkSha256,
            expectedManifestCertSha256 = manifest.signingCertSha256.ifBlank { null },
            installedCertsOverride = installedCertsOverride
        )

        if (verification is ApkVerificationResult.Invalid) {
            runCatching { targetApk.delete() }
            val fail = SmartUpdateStage.Failed(
                messageAr = verification.reasonAr,
                code = verification.code,
                canRetryFullApk = verification.code != "CERT_MISMATCH"
            )
            _stage.value = fail
            return@withContext fail
        }

        cleanupOldUpdateFiles(keepFile = targetApk)

        val ready = if (!canRequestPackageInstalls()) {
            SmartUpdateStage.NeedsInstallPermission(
                apkFile = targetApk,
                versionName = manifest.versionName,
                versionCode = manifest.versionCode
            )
        } else {
            SmartUpdateStage.ReadyToInstall(
                apkFile = targetApk,
                versionName = manifest.versionName,
                versionCode = manifest.versionCode,
                usedDifferentialPatch = usedPatch,
                downloadedBytes = actualDownloadedBytes,
                savedBytes = savedBytes
            )
        }
        _stage.value = ready
        ready
    }

    /**
     * Launches Android's standard package installer dialog using FileProvider.
     * Never silently installs or bypasses unknown-source permission restrictions.
     */
    fun launchInstall(apkFile: File): Result<Unit> = runCatching {
        require(apkFile.exists() && apkFile.length() > 0L) { "ملف APK غير موجود." }
        if (!canRequestPackageInstalls()) {
            buildManageUnknownSourcesIntent()?.let { context.startActivity(it) }
            error("يرجى السماح للتطبيق بتثبيت التحديثات من الإعدادات ثم إعادة المحاولة.")
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
    }
}
