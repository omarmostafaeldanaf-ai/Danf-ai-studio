package com.example.update

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.data.local.AppUpdateChecker

/**
 * Optional background content sync worker powered by WorkManager.
 * Downloads only new/modified content files declared in `content_manifest.json`
 * when the device has an active network connection.
 */
class ContentSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val manifestUrl = inputData.getString(KEY_CONTENT_MANIFEST_URL)?.takeIf { isSafeUpdateUrl(it) }
            ?: run {
                val checker = AppUpdateChecker(applicationContext)
                val check = checker.checkForUpdate()
                when (check) {
                    is com.example.data.local.UpdateCheckResult.UpdateAvailable -> check.info.contentManifestUrl
                    else -> ""
                }
            }

        if (manifestUrl.isBlank()) return Result.success()

        val manager = ContentUpdateManager(applicationContext)
        val manifest = manager.fetchManifest(manifestUrl) ?: return Result.retry()
        if (manifest.contentVersion <= manager.getLocalContentVersion()) {
            return Result.success()
        }
        val summary = manager.syncContent(manifest, includeOptional = false)
        return if (summary.failedFiles.isEmpty()) Result.success() else Result.retry()
    }

    companion object {
        private const val WORK_NAME = "aldanaf_content_sync"
        const val KEY_CONTENT_MANIFEST_URL = "content_manifest_url"

        fun enqueue(context: Context, contentManifestUrl: String) {
            if (!isSafeUpdateUrl(contentManifestUrl)) return
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<ContentSyncWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_CONTENT_MANIFEST_URL to contentManifestUrl))
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, req)
        }
    }
}
