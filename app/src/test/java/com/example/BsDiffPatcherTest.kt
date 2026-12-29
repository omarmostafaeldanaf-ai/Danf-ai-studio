package com.example

import com.example.update.BsDiffPatcher
import com.example.update.UpdateCryptoVerifier
import com.github.luben.zstd.ZstdOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.random.Random

/**
 * Pure JVM tests (outside Robolectric's sandbox) verifying real native Zstandard (`BSDZST10`)
 * and bzip2 (`BSDIFF40`) streaming patch reconstruction and corruption rejection.
 */
class BsDiffPatcherTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("bsdiff_patcher_test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun bsDiffPatcher_reconstructsExactFileForBothBsdzst10AndBsdiff40() {
        val rng = Random(42)
        // > 140 KB so multi-chunk 64 KB buffering is exercised
        val oldBytes = rng.nextBytes(140_000)
        val newBytes = oldBytes.copyOf(145_500)
        for (i in 70_000 until 74_000) {
            newBytes[i] = (oldBytes[i] + 17).toByte()
        }
        val extraTail = rng.nextBytes(5_500)
        System.arraycopy(extraTail, 0, newBytes, 140_000, extraTail.size)

        val oldFile = File(tempDir, "old.bin").apply { writeBytes(oldBytes) }
        val expectedSha = UpdateCryptoVerifier.sha256Hex(newBytes)

        val ctrlPlain = ByteArrayOutputStream().apply {
            write(encodeOfft(140_000L))
            write(encodeOfft(5_500L))
            write(encodeOfft(-5_000L))
        }.toByteArray()

        val diffPlain = ByteArray(140_000) { i ->
            (newBytes[i].toInt() - oldBytes[i].toInt()).toByte()
        }

        // Real BSDZST10 (Zstandard)
        val zstPatch = File(tempDir, "update.bsdz").apply {
            writeBytes(buildSyntheticPatch("BSDZST10", ctrlPlain, diffPlain, extraTail, newBytes.size.toLong()))
        }
        val outZst = File(tempDir, "out_zst.bin")
        BsDiffPatcher.applyPatch(oldFile, zstPatch, outZst, expectedSha)
        assertArrayEquals(newBytes, outZst.readBytes())

        // Real BSDIFF40 (bzip2)
        val bzPatch = File(tempDir, "update.bsdiff").apply {
            writeBytes(buildSyntheticPatch("BSDIFF40", ctrlPlain, diffPlain, extraTail, newBytes.size.toLong()))
        }
        val outBz = File(tempDir, "out_bz.bin")
        BsDiffPatcher.applyPatch(oldFile, bzPatch, outBz, expectedSha)
        assertArrayEquals(newBytes, outBz.readBytes())
    }

    @Test
    fun bsDiffPatcher_rejectsCorruptedHeaderTruncatedFileAndWrongShaAndCleansTemp() {
        val oldFile = File(tempDir, "old2.bin").apply { writeBytes(ByteArray(128) { it.toByte() }) }

        val badMagic = File(tempDir, "bad_magic.bsdz").apply { writeBytes(ByteArray(64) { 0x41 }) }
        assertThrowsIOException { BsDiffPatcher.applyPatch(oldFile, badMagic, File(tempDir, "o1.bin")) }

        val truncated = File(tempDir, "short.bsdz").apply { writeBytes(ByteArray(12)) }
        assertThrowsIOException { BsDiffPatcher.applyPatch(oldFile, truncated, File(tempDir, "o2.bin")) }

        val negHeader = ByteArray(32).apply {
            "BSDZST10".toByteArray(Charsets.US_ASCII).copyInto(this, 0)
            encodeOfft(-10L).copyInto(this, 8)
        }
        val negFile = File(tempDir, "neg.bsdz").apply { writeBytes(negHeader) }
        assertThrowsIOException { BsDiffPatcher.applyPatch(oldFile, negFile, File(tempDir, "o3.bin")) }

        val ctrl = ByteArrayOutputStream().apply {
            write(encodeOfft(0L))
            write(encodeOfft(16L))
            write(encodeOfft(0L))
        }.toByteArray()
        val extra = ByteArray(16) { 0x55 }
        val validPatch = File(tempDir, "valid_small.bsdz").apply {
            writeBytes(buildSyntheticPatch("BSDZST10", ctrl, ByteArray(0), extra, 16L))
        }
        val outBad = File(tempDir, "out_bad.bin")
        assertThrowsIOException {
            BsDiffPatcher.applyPatch(oldFile, validPatch, outBad, expectedOutputSha256 = "0".repeat(64))
        }
        assertFalse(outBad.exists())
        assertFalse(File(tempDir, "out_bad.bin.part").exists())
    }

    private fun buildSyntheticPatch(
        magic: String,
        ctrlPlain: ByteArray,
        diffPlain: ByteArray,
        extraPlain: ByteArray,
        newSize: Long
    ): ByteArray {
        val ctrlComp = compress(ctrlPlain, magic)
        val diffComp = compress(diffPlain, magic)
        val extraComp = compress(extraPlain, magic)

        return ByteArrayOutputStream().apply {
            write(magic.toByteArray(Charsets.US_ASCII))
            write(encodeOfft(ctrlComp.size.toLong()))
            write(encodeOfft(diffComp.size.toLong()))
            write(encodeOfft(newSize))
            write(ctrlComp)
            write(diffComp)
            write(extraComp)
        }.toByteArray()
    }

    private fun compress(data: ByteArray, magic: String): ByteArray {
        if (data.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream()
        when (magic) {
            "BSDZST10" -> ZstdOutputStream(out).use { it.write(data) }
            "BSDIFF40" -> BZip2CompressorOutputStream(out).use { it.write(data) }
            else -> error("Unknown magic $magic")
        }
        return out.toByteArray()
    }

    private fun encodeOfft(value: Long): ByteArray {
        val neg = value < 0L
        var v = if (neg) -value else value
        val out = ByteArray(8)
        for (i in 0 until 8) {
            out[i] = (v and 0xFFL).toByte()
            v = v ushr 8
        }
        if (neg) {
            out[7] = (out[7].toInt() or 0x80).toByte()
        }
        return out
    }

    private fun assertThrowsIOException(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IOException to be thrown")
        } catch (_: IOException) {
            // expected
        }
    }
}
