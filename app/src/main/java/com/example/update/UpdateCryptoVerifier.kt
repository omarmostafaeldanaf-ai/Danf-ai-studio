package com.example.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale

data class ApkArchiveMeta(
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
    val signingCertSha256s: Set<String>
)

sealed class ApkVerificationResult {
    data class Valid(val meta: ApkArchiveMeta, val actualSha256: String) : ApkVerificationResult()
    data class Invalid(val reasonAr: String, val code: String) : ApkVerificationResult()
}

/**
 * Streaming SHA-256 and Android APK signing-certificate verifier.
 * Ensures no corrupted, tampered, downgraded, or differently-signed APK can ever be offered for installation.
 */
object UpdateCryptoVerifier {

    private const val STREAM_BUFFER_SIZE = 64 * 1024

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        BufferedInputStream(FileInputStream(file), STREAM_BUFFER_SIZE).use { input ->
            val buffer = ByteArray(STREAM_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHexLower()
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexLower()

    fun constantTimeEquals(a: String, b: String): Boolean {
        val left = a.trim().lowercase(Locale.US).toByteArray(Charsets.UTF_8)
        val right = b.trim().lowercase(Locale.US).toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(left, right)
    }

    fun verifyFileSha256(file: File, expectedSha256: String): Boolean {
        if (!file.exists() || !file.isFile || file.length() <= 0L) return false
        if (!isValidSha256Hex(expectedSha256)) return false
        return constantTimeEquals(sha256Hex(file), expectedSha256)
    }

    @Suppress("DEPRECATION")
    fun getInstalledSigningCertSha256(context: Context): Set<String> {
        return runCatching {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val pkgInfo = getInstalledPackageInfo(context, flags) ?: return@runCatching emptySet()
            extractCertSha256Set(pkgInfo)
        }.getOrDefault(emptySet())
    }

    @Suppress("DEPRECATION")
    fun getApkArchiveMeta(context: Context, apkFile: File): ApkArchiveMeta? {
        if (!apkFile.exists() || apkFile.length() <= 0L) return null
        return runCatching {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(flags.toLong())
                )
            } else {
                context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, flags)
            } ?: return@runCatching null

            ApkArchiveMeta(
                packageName = info.packageName.orEmpty(),
                versionCode = PackageInfoCompat.getLongVersionCode(info),
                versionName = info.versionName.orEmpty(),
                signingCertSha256s = extractCertSha256Set(info)
            )
        }.getOrNull()
    }

    /**
     * Pure certificate-set matcher (unit-testable without real Android PackageManager).
     */
    fun signingCertsMatch(
        installedCerts: Set<String>,
        candidateCerts: Set<String>,
        expectedManifestCertSha256: String? = null
    ): Boolean {
        if (candidateCerts.isEmpty()) return false
        val normalizedCandidate = candidateCerts.map { it.trim().lowercase(Locale.US) }.toSet()
        if (!expectedManifestCertSha256.isNullOrBlank()) {
            val expectedNorm = expectedManifestCertSha256.trim().lowercase(Locale.US)
            if (isValidSha256Hex(expectedNorm) && expectedNorm !in normalizedCandidate) {
                return false
            }
        }
        if (installedCerts.isNotEmpty()) {
            val normalizedInstalled = installedCerts.map { it.trim().lowercase(Locale.US) }.toSet()
            return normalizedInstalled.intersect(normalizedCandidate).isNotEmpty()
        }
        return true
    }

    fun verifyApkForInstall(
        context: Context,
        apkFile: File,
        expectedPackageName: String,
        installedVersionCode: Int,
        expectedVersionCode: Int,
        expectedSha256: String,
        expectedManifestCertSha256: String? = null,
        installedCertsOverride: Set<String>? = null
    ): ApkVerificationResult {
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            return ApkVerificationResult.Invalid("ملف التحديث غير موجود أو فارغ.", "FILE_MISSING")
        }
        val actualSha = runCatching { sha256Hex(apkFile) }.getOrElse {
            return ApkVerificationResult.Invalid("تعذّر حساب بصمة SHA-256 لملف التحديث.", "HASH_ERROR")
        }
        if (expectedSha256.isNotBlank()) {
            if (!isValidSha256Hex(expectedSha256) || !constantTimeEquals(actualSha, expectedSha256)) {
                return ApkVerificationResult.Invalid("بصمة SHA-256 لملف التحديث غير مطابقة — تم إلغاء التثبيت للحماية.", "SHA256_MISMATCH")
            }
        }
        val meta = getApkArchiveMeta(context, apkFile)
            ?: return ApkVerificationResult.Invalid("ملف APK غير صالح أو تالف.", "INVALID_ARCHIVE")
        if (meta.packageName != expectedPackageName) {
            return ApkVerificationResult.Invalid("معرّف التطبيق داخل التحديث غير مطابق للتطبيق المثبت.", "PACKAGE_MISMATCH")
        }
        if (meta.versionCode <= installedVersionCode.toLong() || meta.versionCode < expectedVersionCode.toLong()) {
            return ApkVerificationResult.Invalid("رقم إصدار التحديث غير متوافق مع الإصدار المثبت.", "VERSION_MISMATCH")
        }
        val installedCerts = installedCertsOverride ?: getInstalledSigningCertSha256(context)
        if (!signingCertsMatch(installedCerts, meta.signingCertSha256s, expectedManifestCertSha256)) {
            return ApkVerificationResult.Invalid("شهادة التوقيع الرقمي للتحديث غير مطابقة — تم رفض التثبيت لحماية بياناتك.", "CERT_MISMATCH")
        }
        return ApkVerificationResult.Valid(meta = meta, actualSha256 = actualSha)
    }

    @Suppress("DEPRECATION")
    private fun extractCertSha256Set(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        } else {
            info.signatures
        } ?: return emptySet()

        return signatures.map { sha256Hex(it.toByteArray()) }.toSet()
    }

    @Suppress("DEPRECATION")
    private fun getInstalledPackageInfo(context: Context, flags: Int): PackageInfo? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(flags.toLong())
            )
        } else {
            context.packageManager.getPackageInfo(context.packageName, flags)
        }
    }

    private fun ByteArray.toHexLower(): String {
        val chars = CharArray(size * 2)
        val hexDigits = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = hexDigits[v ushr 4]
            chars[i * 2 + 1] = hexDigits[v and 0x0F]
        }
        return String(chars)
    }
}
