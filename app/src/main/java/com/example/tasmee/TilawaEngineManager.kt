package com.example.tasmee

import android.content.Context
import dev.tilawa.DownloadProgress
import dev.tilawa.Tilawa
import dev.tilawa.TilawaOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.UnknownHostException

/**
 * Manages the single on-device Tilawa v6 Lite engine instance (`dev.tilawa:tilawa-android:3.0.0`).
 *
 * - Downloads the v6 Lite ONNX model set (~41.7 MB total: model.onnx 25.7 MB, verifier.onnx 13.7 MB,
 *   ref-v6-45.json 2.3 MB) once into `context.noBackupFilesDir/tilawa/`, SHA-256 verified by the SDK.
 * - Runs 100% offline locally on device afterwards with `telemetry = false`.
 * - Zero API keys, zero cloud speech recognition, zero subscriptions.
 */
class TilawaEngineManager(context: Context) {

    private val appContext: Context = context.applicationContext
    private val cacheRoot: File = File(appContext.noBackupFilesDir, "tilawa")
    private val initMutex = Mutex()

    @Volatile
    private var tilawaInstance: Tilawa? = null

    private val _initState = MutableStateFlow<TilawaInitState>(readLocalCacheState())
    val initState: StateFlow<TilawaInitState> = _initState.asStateFlow()

    fun currentEngineOrNull(): Tilawa? = tilawaInstance

    fun computeCachedBytes(): Long = directorySize(cacheRoot)

    fun hasCachedModelAssets(): Boolean = computeCachedBytes() >= MIN_VALID_CACHE_BYTES

    private fun readLocalCacheState(): TilawaInitState.NotLoaded {
        val bytes = computeCachedBytes()
        return TilawaInitState.NotLoaded(
            isCachedOnDevice = bytes >= MIN_VALID_CACHE_BYTES,
            cachedBytes = bytes
        )
    }

    suspend fun ensureInitialized(): Result<Tilawa> = withContext(Dispatchers.IO) {
        tilawaInstance?.let { return@withContext Result.success(it) }

        initMutex.withLock {
            tilawaInstance?.let { return@withLock Result.success(it) }

            val alreadyCached = hasCachedModelAssets()
            _initState.value = TilawaInitState.Loading(
                stageAr = if (alreadyCached) {
                    "جارٍ تشغيل محرك Tilawa v6 محلياً..."
                } else {
                    "جارٍ تجهيز وتحميل ملفات Tilawa v6 Lite (٤١.٧ م.ب لمرة واحدة)..."
                },
                progress = if (alreadyCached) 0.5f else 0f
            )

            // Aggregate multi-file download progress across the ~41.7 MB bundle.
            val loadedByKey = HashMap<String, Long>()
            val totalByKey = HashMap<String, Long>()

            try {
                val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
                val options = TilawaOptions(
                    tier = "lite",
                    assetBase = DEFAULT_ASSET_BASE,
                    threads = threads,
                    providers = null,
                    recordEvidence = false,
                    telemetry = false,
                    onProgress = { dp: DownloadProgress ->
                        synchronized(loadedByKey) {
                            loadedByKey[dp.key] = dp.loaded.coerceAtLeast(0L)
                            if (dp.total > 0L) {
                                totalByKey[dp.key] = dp.total
                            }
                            val loadedSum = loadedByKey.values.sum()
                            val totalSum = maxOf(
                                TILAWA_V6_LITE_TOTAL_BYTES,
                                totalByKey.values.sum()
                            )
                            val prog = (loadedSum.toFloat() / totalSum.toFloat()).coerceIn(0f, 1f)
                            val stage = labelForDownloadKey(dp.key)
                            _initState.value = TilawaInitState.Loading(
                                stageAr = stage,
                                fileKey = dp.key,
                                loadedBytes = loadedSum,
                                totalBytes = totalSum,
                                progress = prog
                            )
                        }
                    }
                )

                val created = Tilawa.create(appContext, options)
                tilawaInstance = created
                val caps = created.capabilities
                val model = created.model
                val bytesNow = computeCachedBytes()
                _initState.value = TilawaInitState.Ready(
                    modelId = model.id,
                    modelVersion = model.version ?: "v6-lite",
                    referenceVersion = caps.referenceVersion,
                    backend = model.backend,
                    cachedBytes = bytesNow,
                    supportedErrorClasses = caps.supported
                )
                Result.success(created)
            } catch (t: Throwable) {
                val isNetwork = t is UnknownHostException ||
                    generateSequence(t) { it.cause }.any { cause ->
                        cause is UnknownHostException ||
                            cause.javaClass.simpleName.contains("IOException", ignoreCase = true) ||
                            (cause.message?.contains("fetch", ignoreCase = true) == true) ||
                            (cause.message?.contains("network", ignoreCase = true) == true) ||
                            (cause.message?.contains("resolve host", ignoreCase = true) == true) ||
                            (cause.message?.contains("connect", ignoreCase = true) == true)
                    }
                val messageAr = when {
                    !hasCachedModelAssets() && isNetwork ->
                        "يلزم اتصال بالإنترنت لمرة واحدة فقط لتحميل نموذج Tilawa v6 Lite (٤١.٧ م.ب). بعدها يعمل التطبيق أوفلاين بالكامل."
                    t is UnsatisfiedLinkError ->
                        "تعذّر تشغيل المكتبة الأصلية لمحرك Tilawa على معمارية هذا الجهاز."
                    else -> {
                        val detail = t.localizedMessage?.take(120).orEmpty()
                        if (detail.isNotBlank()) "تعذّر تهيئة محرك Tilawa v6: $detail"
                        else "تعذّر تهيئة محرك Tilawa v6 محلياً. أعد المحاولة."
                    }
                }
                _initState.value = TilawaInitState.Failed(
                    messageAr = messageAr,
                    isLikelyOffline = isNetwork
                )
                Result.failure(t)
            }
        }
    }

    suspend fun clearModelCache() = withContext(Dispatchers.IO) {
        initMutex.withLock {
            disposeLocked()
            runCatching {
                if (cacheRoot.exists()) {
                    cacheRoot.deleteRecursively()
                }
            }
            _initState.value = readLocalCacheState()
        }
    }

    suspend fun dispose() = withContext(Dispatchers.IO) {
        initMutex.withLock {
            disposeLocked()
            _initState.value = readLocalCacheState()
        }
    }

    private suspend fun disposeLocked() {
        val current = tilawaInstance
        tilawaInstance = null
        if (current != null) {
            runCatching { current.dispose() }
        }
    }

    private fun labelForDownloadKey(key: String): String = when {
        key.contains("verifier", ignoreCase = true) ->
            "جارٍ تحميل مدقّق الأخطاء المحلي (١٣.٧ م.ب)..."
        key.contains("ref", ignoreCase = true) ->
            "جارٍ تحميل مرجع رواية حفص (٢.٣ م.ب)..."
        key.contains("model", ignoreCase = true) || key.contains("lite", ignoreCase = true) ->
            "جارٍ تحميل نموذج التلاوة Tilawa v6 Lite (٢٥.٧ م.ب)..."
        else ->
            "جارٍ تجهيز ملفات Tilawa v6 Lite..."
    }

    private fun directorySize(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        var total = 0L
        dir.listFiles()?.forEach { child ->
            total += directorySize(child)
        }
        return total
    }

    companion object {
        const val DEFAULT_ASSET_BASE = "https://tilawa.dev/v6/"
        private const val MIN_VALID_CACHE_BYTES = 35_000_000L // ~35 MB ensures model + verifier + ref exist
    }
}
