package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.update.ContentFileSpec
import com.example.update.ContentManifest
import com.example.update.ContentUpdateManager
import com.example.update.DownloadOutcome
import com.example.update.PatchFormat
import com.example.update.ResumableDownloader
import com.example.update.SmartAppUpdateManager
import com.example.update.SmartUpdateStage
import com.example.update.UpdateCryptoVerifier
import com.example.update.UpdateManifest
import com.example.update.UpdateManifestParser
import com.example.update.UpdatePatchInfo
import com.example.update.UpdatePlan
import com.example.update.isSafeUpdateUrl
import com.example.update.isValidSha256Hex
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SmartUpdateSystemTest {

    private lateinit var context: Context
    private lateinit var tempDir: File
    private var server: HttpServer? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempDir = File(context.cacheDir, "smart_update_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        server?.stop(0)
        server = null
        tempDir.deleteRecursively()
    }

    // -------------------------------------------------------------------------
    // 1. Manifest parsing, URL safety & update path selection
    // -------------------------------------------------------------------------

    @Test
    fun manifestParser_parsesV2DifferentialManifestAndSelectsSmallestValidPatch() {
        val fullSha = "a".repeat(64)
        val zstSha = "b".repeat(64)
        val bzSha = "c".repeat(64)
        val baseSha = "d".repeat(64)
        val certSha = "e".repeat(64)

        val json = """
            {
              "schemaVersion": 2,
              "packageName": "com.aistudio.aldanaf.qrmpzk",
              "versionCode": 10,
              "versionName": "2.0",
              "minSupportedVersionCode": 5,
              "releaseNotes": "تحديث جديد",
              "fullApkUrl": "https://github.com/org/repo/releases/download/v2.0/AlDanaf-release.apk",
              "fullApkSizeBytes": 200000000,
              "fullApkSha256": "$fullSha",
              "signingCertSha256": "$certSha",
              "contentManifestUrl": "https://github.com/org/repo/releases/download/v2.0/content_manifest.json",
              "patches": [
                {
                  "fromVersionCode": 8,
                  "toVersionCode": 10,
                  "format": "bsdiff40",
                  "url": "https://github.com/org/repo/releases/download/v2.0/patch-8-to-10.bsdiff",
                  "sizeBytes": 12000000,
                  "sha256": "$bzSha",
                  "baseApkSha256": "$baseSha"
                },
                {
                  "fromVersionCode": 8,
                  "toVersionCode": 10,
                  "format": "bsdzst10",
                  "url": "https://github.com/org/repo/releases/download/v2.0/patch-8-to-10.bsdz",
                  "sizeBytes": 8000000,
                  "sha256": "$zstSha",
                  "baseApkSha256": "$baseSha"
                }
              ]
            }
        """.trimIndent()

        val manifest = UpdateManifestParser.parse(json)
        assertNotNull(manifest)
        assertEquals(2, manifest!!.schemaVersion)
        assertEquals(2, manifest.patches.size)

        val plan = UpdateManifestParser.selectBestPlan(
            manifest = manifest,
            installedVersionCode = 8,
            installedBaseApkSha256 = baseSha,
            expectedPackageName = "com.aistudio.aldanaf.qrmpzk"
        )
        assertTrue(plan is UpdatePlan.PatchUpdate)
        val patchPlan = plan as UpdatePlan.PatchUpdate
        assertEquals(PatchFormat.BSDZST10, patchPlan.patch.format)
        assertEquals(8_000_000L, patchPlan.patch.sizeBytes)
        assertEquals(192_000_000L, patchPlan.estimatedBytesSaved)
    }

    @Test
    fun manifestParser_handlesLegacyV1AndRejectsUnsafeUrlsAndHashes() {
        val legacyJson = """
            {
              "packageName": "com.aistudio.aldanaf.qrmpzk",
              "versionCode": 9,
              "versionName": "1.9",
              "apkUrl": "https://github.com/org/repo/releases/latest/download/AlDanaf-release.apk",
              "downloadUrl": "https://eldanfapps.ai.studio/",
              "sha256": "${"f".repeat(64)}"
            }
        """.trimIndent()

        val legacy = UpdateManifestParser.parse(legacyJson)
        assertNotNull(legacy)
        val plan = UpdateManifestParser.selectBestPlan(legacy!!, installedVersionCode = 5)
        assertTrue(plan is UpdatePlan.FullApkUpdate)

        // Unsafe URLs must be rejected
        assertFalse(isSafeUpdateUrl("http://example.com/update.apk"))
        assertFalse(isSafeUpdateUrl("file:///sdcard/update.apk"))
        assertFalse(isSafeUpdateUrl("javascript:alert(1)"))
        assertFalse(isSafeUpdateUrl("https://user:pass@example.com/update.apk"))
        assertTrue(isSafeUpdateUrl("https://github.com/org/repo/releases/latest/download/app.apk"))
        assertFalse(isValidSha256Hex("not-a-hash"))
        assertFalse(isValidSha256Hex("g".repeat(64)))

        val badManifest = """
            {
              "versionCode": 9,
              "versionName": "1.9",
              "fullApkUrl": "http://insecure.example.com/app.apk"
            }
        """.trimIndent()
        assertNull(UpdateManifestParser.parse(badManifest))
    }

    @Test
    fun selectBestPlan_fallsBackToFullApkWhenBaseHashMismatchOrBelowMinSupportedOrTooLarge() {
        val fullSha = "a".repeat(64)
        val patchSha = "b".repeat(64)
        val manifest = UpdateManifest(
            packageName = "com.aistudio.aldanaf.qrmpzk",
            versionCode = 10,
            versionName = "2.0",
            minSupportedVersionCode = 6,
            fullApkUrl = "https://example.com/full.apk",
            fullApkSizeBytes = 100_000_000L,
            fullApkSha256 = fullSha,
            patches = listOf(
                UpdatePatchInfo(
                    fromVersionCode = 8,
                    toVersionCode = 10,
                    format = PatchFormat.BSDZST10,
                    url = "https://example.com/p8.bsdz",
                    sizeBytes = 5_000_000L,
                    sha256 = patchSha,
                    baseApkSha256 = "1".repeat(64)
                ),
                UpdatePatchInfo(
                    fromVersionCode = 9,
                    toVersionCode = 10,
                    format = PatchFormat.BSDZST10,
                    url = "https://example.com/p9.bsdz",
                    sizeBytes = 95_000_000L, // >= 90% of full APK
                    sha256 = patchSha
                )
            )
        )

        // Mismatched baseApkSha256 -> Full APK fallback
        assertTrue(
            UpdateManifestParser.selectBestPlan(
                manifest = manifest,
                installedVersionCode = 8,
                installedBaseApkSha256 = "2".repeat(64)
            ) is UpdatePlan.FullApkUpdate
        )

        // Below minSupportedVersionCode -> Full APK
        assertTrue(
            UpdateManifestParser.selectBestPlan(
                manifest = manifest,
                installedVersionCode = 5
            ) is UpdatePlan.FullApkUpdate
        )

        // Patch >= 90% of full APK -> Full APK
        assertTrue(
            UpdateManifestParser.selectBestPlan(
                manifest = manifest,
                installedVersionCode = 9
            ) is UpdatePlan.FullApkUpdate
        )

        // Already up to date
        assertTrue(
            UpdateManifestParser.selectBestPlan(
                manifest = manifest,
                installedVersionCode = 10
            ) is UpdatePlan.UpToDate
        )

        // Different packageName
        assertTrue(
            UpdateManifestParser.selectBestPlan(
                manifest = manifest,
                installedVersionCode = 8,
                expectedPackageName = "com.other.app"
            ) is UpdatePlan.UpToDate
        )
    }

    // -------------------------------------------------------------------------
    // 2. Crypto & signing certificate verification
    // -------------------------------------------------------------------------

    @Test
    fun updateCryptoVerifier_hashesAndChecksSigningCertificates() {
        val payload = "AlDanaf-verified-payload-12345".toByteArray()
        val f = File(tempDir, "hash_check.bin").apply { writeBytes(payload) }
        val expected = UpdateCryptoVerifier.sha256Hex(payload)

        assertEquals(expected, UpdateCryptoVerifier.sha256Hex(f))
        assertTrue(UpdateCryptoVerifier.verifyFileSha256(f, expected.uppercase()))
        assertFalse(UpdateCryptoVerifier.verifyFileSha256(f, "0".repeat(64)))
        assertTrue(UpdateCryptoVerifier.constantTimeEquals(expected, expected.uppercase()))
        assertFalse(UpdateCryptoVerifier.constantTimeEquals(expected, "1".repeat(64)))

        val certA = "a".repeat(64)
        val certB = "b".repeat(64)
        assertTrue(UpdateCryptoVerifier.signingCertsMatch(setOf(certA), setOf(certA.uppercase()), certA))
        assertFalse(UpdateCryptoVerifier.signingCertsMatch(setOf(certA), setOf(certB), certB))
        assertFalse(UpdateCryptoVerifier.signingCertsMatch(setOf(certA), emptySet(), certA))
        assertFalse(UpdateCryptoVerifier.signingCertsMatch(setOf(certA), setOf(certA), certB))
    }

    // -------------------------------------------------------------------------
    // 4. Real HTTP Range resume, retry & hash rejection
    // -------------------------------------------------------------------------

    @Test
    fun resumableDownloader_resumesInterruptedDownloadAndHandles200FallbackAndBadHash() = runBlocking {
        val payload = Random(99).nextBytes(200_000)
        val payloadSha = UpdateCryptoVerifier.sha256Hex(payload)
        val rangeRequests = AtomicInteger(0)

        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/resume.bin") { ex ->
                val range = ex.requestHeaders.getFirst("Range")
                if (range != null && range.startsWith("bytes=")) {
                    rangeRequests.incrementAndGet()
                    val start = range.removePrefix("bytes=").substringBefore("-").toInt()
                    val slice = payload.copyOfRange(start, payload.size)
                    ex.responseHeaders.add("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                    ex.sendResponseHeaders(206, slice.size.toLong())
                    ex.responseBody.use { it.write(slice) }
                } else {
                    ex.sendResponseHeaders(200, payload.size.toLong())
                    ex.responseBody.use { it.write(payload) }
                }
            }
            createContext("/no_range.bin") { ex ->
                // Ignores Range and returns 200 full body
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            start()
        }
        val port = server!!.address.port
        val downloader = ResumableDownloader(allowInsecureForTests = true)

        // A) Interrupted partial file resumed via HTTP 206 Range
        val resumedTarget = File(tempDir, "resumed.bin")
        File(tempDir, "resumed.bin.part").writeBytes(payload.copyOfRange(0, 65_000))
        val resumedOutcome = downloader.download(
            url = "http://127.0.0.1:$port/resume.bin",
            targetFile = resumedTarget,
            expectedSizeBytes = payload.size.toLong(),
            expectedSha256 = payloadSha
        )
        assertTrue(resumedOutcome is DownloadOutcome.Success)
        assertEquals(65_000L, (resumedOutcome as DownloadOutcome.Success).resumedFromBytes)
        assertTrue(rangeRequests.get() >= 1)
        assertArrayEquals(payload, resumedTarget.readBytes())

        // B) Server ignoring Range (200 OK) resets .part cleanly
        val noRangeTarget = File(tempDir, "norange.bin")
        File(tempDir, "norange.bin.part").writeBytes(ByteArray(32_000) { 0x7F }) // stale corrupt prefix
        val noRangeOutcome = downloader.download(
            url = "http://127.0.0.1:$port/no_range.bin",
            targetFile = noRangeTarget,
            expectedSizeBytes = payload.size.toLong(),
            expectedSha256 = payloadSha
        )
        assertTrue(noRangeOutcome is DownloadOutcome.Success)
        assertEquals(0L, (noRangeOutcome as DownloadOutcome.Success).resumedFromBytes)
        assertArrayEquals(payload, noRangeTarget.readBytes())

        // C) Wrong expected SHA-256 fails and cleans .part
        val badHashTarget = File(tempDir, "badhash.bin")
        val badHashOutcome = downloader.download(
            url = "http://127.0.0.1:$port/resume.bin",
            targetFile = badHashTarget,
            expectedSizeBytes = payload.size.toLong(),
            expectedSha256 = "0".repeat(64),
            maxAttempts = 1
        )
        assertTrue(badHashOutcome is DownloadOutcome.Failed)
        assertEquals("SHA256_MISMATCH", (badHashOutcome as DownloadOutcome.Failed).code)
        assertFalse(badHashTarget.exists())
        assertFalse(File(tempDir, "badhash.bin.part").exists())

        // D) Strict production downloader blocks plain http://
        val strictDownloader = ResumableDownloader(allowInsecureForTests = false)
        val blocked = strictDownloader.download(
            url = "http://127.0.0.1:$port/resume.bin",
            targetFile = File(tempDir, "blocked.bin")
        )
        assertTrue(blocked is DownloadOutcome.Failed)
        assertEquals("UNSAFE_URL", (blocked as DownloadOutcome.Failed).code)
    }

    // -------------------------------------------------------------------------
    // 5. Independent ContentUpdateManager (delta skip, inUseIds, cleanup, traversal)
    // -------------------------------------------------------------------------

    @Test
    fun contentUpdateManager_skipsUnchangedRespectsInUseCleansObsoleteAndBlocksTraversal() = runBlocking {
        val fileA = "audio-pack-A-v1".toByteArray()
        val fileB = "catalog-B-v1".toByteArray()
        val fileA2 = "audio-pack-A-v2".toByteArray()
        val hitsA = AtomicInteger(0)
        val hitsB = AtomicInteger(0)

        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/a1") { ex ->
                hitsA.incrementAndGet()
                ex.sendResponseHeaders(200, fileA.size.toLong())
                ex.responseBody.use { it.write(fileA) }
            }
            createContext("/a2") { ex ->
                hitsA.incrementAndGet()
                ex.sendResponseHeaders(200, fileA2.size.toLong())
                ex.responseBody.use { it.write(fileA2) }
            }
            createContext("/b1") { ex ->
                hitsB.incrementAndGet()
                ex.sendResponseHeaders(200, fileB.size.toLong())
                ex.responseBody.use { it.write(fileB) }
            }
            start()
        }
        val port = server!!.address.port
        val contentRoot = File(tempDir, "content_root")
        val manager = ContentUpdateManager(
            context = context,
            contentRoot = contentRoot,
            downloader = ResumableDownloader(allowInsecureForTests = true),
            allowInsecureForTests = true
        )

        // Path traversal guard
        assertNull(manager.resolveSafeFile("../evil.bin"))
        assertNull(manager.resolveSafeFile("/etc/passwd"))
        assertNotNull(manager.resolveSafeFile("audio/surah_001.mp3"))

        // Initial sync v1: downloads A and B
        val m1 = ContentManifest(
            contentVersion = 1,
            files = listOf(
                ContentFileSpec("a", "audio/a.bin", "audio", 1, "http://127.0.0.1:$port/a1", fileA.size.toLong(), UpdateCryptoVerifier.sha256Hex(fileA)),
                ContentFileSpec("b", "catalog/b.bin", "catalog", 1, "http://127.0.0.1:$port/b1", fileB.size.toLong(), UpdateCryptoVerifier.sha256Hex(fileB))
            )
        )
        val s1 = manager.syncContent(m1)
        assertEquals(2, s1.downloadedFiles)
        assertEquals(0, s1.skippedUnchangedFiles)
        assertEquals(1, manager.getLocalContentVersion())
        assertEquals(1, hitsA.get())
        assertEquals(1, hitsB.get())

        // Repeat sync v1 (no changes): 0 downloads!
        val sRepeat = manager.syncContent(m1)
        assertEquals(0, sRepeat.downloadedFiles)
        assertEquals(2, sRepeat.skippedUnchangedFiles)
        assertEquals(1, hitsA.get())
        assertEquals(1, hitsB.get())

        // Sync v2 while "a" is inUse: "a" is NOT overwritten, "b" is obsolete and cleaned up
        val m2InUse = ContentManifest(
            contentVersion = 2,
            files = listOf(
                ContentFileSpec("a", "audio/a.bin", "audio", 2, "http://127.0.0.1:$port/a2", fileA2.size.toLong(), UpdateCryptoVerifier.sha256Hex(fileA2))
            )
        )
        val s2Protected = manager.syncContent(m2InUse, inUseIds = setOf("a"))
        assertEquals(0, s2Protected.downloadedFiles)
        assertEquals(1, s2Protected.skippedUnchangedFiles)
        assertEquals(1, s2Protected.cleanedObsoleteFiles)
        assertArrayEquals(fileA, File(contentRoot, "audio/a.bin").readBytes())
        assertFalse(File(contentRoot, "catalog/b.bin").exists())

        // Sync v2 once "a" is no longer in use: downloads only modified "a"
        val s2Apply = manager.syncContent(m2InUse, inUseIds = emptySet())
        assertEquals(1, s2Apply.downloadedFiles)
        assertEquals(2, manager.getLocalContentVersion())
        assertArrayEquals(fileA2, File(contentRoot, "audio/a.bin").readBytes())
    }

    // -------------------------------------------------------------------------
    // 6. SmartAppUpdateManager fallback & tampered APK rejection
    // -------------------------------------------------------------------------

    @Test
    fun smartAppUpdateManager_fallsBackToFullApkWhenPatchCorruptAndDeletesInvalidArchive() = runBlocking {
        val baseApk = File(tempDir, "base.apk").apply { writeBytes(ByteArray(2048) { 0x11 }) }
        val corruptPatchBytes = "NOT-A-VALID-PATCH".toByteArray()
        val fakeFullApkBytes = "CORRUPT-APK-NOT-A-ZIP".toByteArray()
        val fullHits = AtomicInteger(0)

        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/patch.bsdz") { ex ->
                ex.sendResponseHeaders(200, corruptPatchBytes.size.toLong())
                ex.responseBody.use { it.write(corruptPatchBytes) }
            }
            createContext("/full.apk") { ex ->
                fullHits.incrementAndGet()
                ex.sendResponseHeaders(200, fakeFullApkBytes.size.toLong())
                ex.responseBody.use { it.write(fakeFullApkBytes) }
            }
            start()
        }
        val port = server!!.address.port

        val manifest = UpdateManifest(
            packageName = context.packageName,
            versionCode = 999,
            versionName = "9.9",
            fullApkUrl = "http://127.0.0.1:$port/full.apk",
            fullApkSizeBytes = fakeFullApkBytes.size.toLong(),
            fullApkSha256 = UpdateCryptoVerifier.sha256Hex(fakeFullApkBytes)
        )
        val plan = UpdatePlan.PatchUpdate(
            manifest = manifest,
            patch = UpdatePatchInfo(
                fromVersionCode = 1,
                toVersionCode = 999,
                format = PatchFormat.BSDZST10,
                url = "http://127.0.0.1:$port/patch.bsdz",
                sizeBytes = corruptPatchBytes.size.toLong(),
                sha256 = UpdateCryptoVerifier.sha256Hex(corruptPatchBytes)
            ),
            fallbackFullApkUrl = "http://127.0.0.1:$port/full.apk",
            estimatedBytesSaved = 100L
        )

        val updatesDir = File(tempDir, "updates_out")
        val manager = SmartAppUpdateManager(
            context = context,
            downloader = ResumableDownloader(allowInsecureForTests = true),
            updatesDir = updatesDir,
            allowInsecureForTests = true
        )

        val stage = manager.downloadAndPrepareUpdate(
            plan = plan,
            baseApkOverride = baseApk,
            installedCertsOverride = setOf("a".repeat(64))
        )

        // Confirmed fallback to full APK happened automatically
        assertEquals(1, fullHits.get())
        // Invalid archive must be rejected and deleted
        assertTrue(stage is SmartUpdateStage.Failed)
        assertEquals("INVALID_ARCHIVE", (stage as SmartUpdateStage.Failed).code)
        assertFalse(File(updatesDir, "aldanaf-v999.apk").exists())
    }

}
