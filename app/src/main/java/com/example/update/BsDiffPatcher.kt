package com.example.update

import com.github.luben.zstd.ZstdInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * Low-memory streaming binary differential patcher supporting:
 * - `BSDZST10`: Standard Colin Percival `bsdiff` control/diff/extra blocks compressed with Zstandard.
 * - `BSDIFF40`: Standard Colin Percival `bsdiff` control/diff/extra blocks compressed with bzip2.
 *
 * Reads the installed APK strictly via [RandomAccessFile] and streams chunks of 64 KB so even
 * 200 MB APKs reconstruct cleanly with only a few MB of heap usage.
 */
object BsDiffPatcher {

    private const val HEADER_SIZE = 32
    private const val CHUNK_SIZE = 64 * 1024
    private const val MAX_NEW_FILE_BYTES = 512L * 1024L * 1024L // 512 MB safety ceiling
    private const val MAX_STREAM_BLOCK_BYTES = 256L * 1024L * 1024L

    private val MAGIC_BSDIFF40 = "BSDIFF40".toByteArray(Charsets.US_ASCII)
    private val MAGIC_BSDZST10 = "BSDZST10".toByteArray(Charsets.US_ASCII)

    data class PatchHeader(
        val format: PatchFormat,
        val ctrlLen: Long,
        val diffLen: Long,
        val newSize: Long
    )

    fun readHeader(patchFile: File): PatchHeader {
        if (!patchFile.exists() || patchFile.length() < HEADER_SIZE) {
            throw IOException("Patch file is missing or truncated (${patchFile.length()} bytes)")
        }
        val header = ByteArray(HEADER_SIZE)
        FileInputStream(patchFile).use { input ->
            readFully(input, header, 0, HEADER_SIZE)
        }
        val magic = header.copyOfRange(0, 8)
        val format = when {
            magic.contentEquals(MAGIC_BSDZST10) -> PatchFormat.BSDZST10
            magic.contentEquals(MAGIC_BSDIFF40) -> PatchFormat.BSDIFF40
            else -> throw IOException("Unsupported or corrupted patch header magic")
        }
        val ctrlLen = readOfft(header, 8)
        val diffLen = readOfft(header, 16)
        val newSize = readOfft(header, 24)
        if (ctrlLen < 0L || diffLen < 0L || newSize < 0L) {
            throw IOException("Invalid negative length in patch header")
        }
        if (ctrlLen > MAX_STREAM_BLOCK_BYTES || diffLen > MAX_STREAM_BLOCK_BYTES || newSize > MAX_NEW_FILE_BYTES) {
            throw IOException("Patch header length exceeds safe limits")
        }
        if (HEADER_SIZE.toLong() + ctrlLen + diffLen > patchFile.length()) {
            throw IOException("Patch file is shorter than declared block lengths")
        }
        return PatchHeader(format = format, ctrlLen = ctrlLen, diffLen = diffLen, newSize = newSize)
    }

    /**
     * Applies [patchFile] against [oldFile] and writes the reconstructed bytes to [outputFile]
     * via a temporary `.part` file. If [expectedOutputSha256] is non-blank, verifies the hash
     * before atomically renaming into [outputFile].
     */
    fun applyPatch(
        oldFile: File,
        patchFile: File,
        outputFile: File,
        expectedOutputSha256: String = "",
        onProgress: ((writtenBytes: Long, totalBytes: Long) -> Unit)? = null
    ) {
        if (!oldFile.exists() || !oldFile.isFile) {
            throw IOException("Base APK file does not exist: ${oldFile.name}")
        }
        val header = readHeader(patchFile)
        val oldSize = oldFile.length()
        val extraOffset = HEADER_SIZE.toLong() + header.ctrlLen + header.diffLen
        val extraLen = patchFile.length() - extraOffset
        if (extraLen < 0L) {
            throw IOException("Corrupted patch: invalid extra stream offset")
        }

        outputFile.parentFile?.mkdirs()
        val tempFile = File(outputFile.parentFile, "${outputFile.name}.part")
        if (tempFile.exists()) tempFile.delete()

        try {
            openBlockStream(patchFile, HEADER_SIZE.toLong(), header.ctrlLen, header.format).use { ctrlRaw ->
                openBlockStream(patchFile, HEADER_SIZE.toLong() + header.ctrlLen, header.diffLen, header.format).use { diffIn ->
                    openBlockStream(patchFile, extraOffset, extraLen, header.format).use { extraIn ->
                        RandomAccessFile(oldFile, "r").use { oldRaf ->
                            BufferedOutputStream(FileOutputStream(tempFile), CHUNK_SIZE).use { out ->
                                val ctrlBuf = ByteArray(24)
                                val diffBuf = ByteArray(CHUNK_SIZE)
                                val oldBuf = ByteArray(CHUNK_SIZE)
                                val extraBuf = ByteArray(CHUNK_SIZE)

                                var oldPos = 0L
                                var newPos = 0L
                                var lastReported = -1L

                                while (newPos < header.newSize) {
                                    readFully(ctrlRaw, ctrlBuf, 0, 24)
                                    val addLen = readOfft(ctrlBuf, 0)
                                    val copyLen = readOfft(ctrlBuf, 8)
                                    val seekDelta = readOfft(ctrlBuf, 16)

                                    if (addLen < 0L || copyLen < 0L) {
                                        throw IOException("Corrupted patch control tuple (negative length)")
                                    }
                                    if (newPos + addLen > header.newSize) {
                                        throw IOException("Corrupted patch: addLen exceeds newSize")
                                    }

                                    // 1. Add block: output[i] = diff[i] + old[oldPos + i]
                                    var remainingAdd = addLen
                                    while (remainingAdd > 0L) {
                                        val chunk = minOf(remainingAdd, CHUNK_SIZE.toLong()).toInt()
                                        readFully(diffIn, diffBuf, 0, chunk)
                                        if (oldPos >= 0L && oldPos < oldSize) {
                                            val readable = minOf(chunk.toLong(), oldSize - oldPos).toInt()
                                            oldRaf.seek(oldPos)
                                            readFully(oldRaf, oldBuf, 0, readable)
                                            for (i in 0 until readable) {
                                                diffBuf[i] = (diffBuf[i].toInt() + oldBuf[i].toInt()).toByte()
                                            }
                                        } else if (oldPos < 0L) {
                                            val skip = minOf(chunk.toLong(), -oldPos).toInt()
                                            val avail = chunk - skip
                                            if (avail > 0 && oldSize > 0L) {
                                                val readable = minOf(avail.toLong(), oldSize).toInt()
                                                oldRaf.seek(0L)
                                                readFully(oldRaf, oldBuf, 0, readable)
                                                for (i in 0 until readable) {
                                                    diffBuf[skip + i] = (diffBuf[skip + i].toInt() + oldBuf[i].toInt()).toByte()
                                                }
                                            }
                                        }
                                        out.write(diffBuf, 0, chunk)
                                        newPos += chunk
                                        oldPos += chunk
                                        remainingAdd -= chunk
                                    }

                                    if (newPos + copyLen > header.newSize) {
                                        throw IOException("Corrupted patch: copyLen exceeds newSize")
                                    }

                                    // 2. Extra block: raw bytes appended directly
                                    var remainingCopy = copyLen
                                    while (remainingCopy > 0L) {
                                        val chunk = minOf(remainingCopy, CHUNK_SIZE.toLong()).toInt()
                                        readFully(extraIn, extraBuf, 0, chunk)
                                        out.write(extraBuf, 0, chunk)
                                        newPos += chunk
                                        remainingCopy -= chunk
                                    }

                                    // 3. Adjust old pointer (signed magnitude delta)
                                    oldPos += seekDelta

                                    if (onProgress != null && (newPos - lastReported >= 512 * 1024 || newPos == header.newSize)) {
                                        lastReported = newPos
                                        onProgress(newPos, header.newSize)
                                    }
                                }
                                out.flush()
                            }
                        }
                    }
                }
            }

            if (tempFile.length() != header.newSize) {
                throw IOException("Reconstructed file size mismatch: ${tempFile.length()} != ${header.newSize}")
            }

            if (expectedOutputSha256.isNotBlank() &&
                !UpdateCryptoVerifier.verifyFileSha256(tempFile, expectedOutputSha256)
            ) {
                throw IOException("Reconstructed APK SHA-256 verification failed")
            }

            if (outputFile.exists()) outputFile.delete()
            if (!tempFile.renameTo(outputFile)) {
                tempFile.copyTo(outputFile, overwrite = true)
                tempFile.delete()
            }
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    private fun openBlockStream(
        patchFile: File,
        offset: Long,
        length: Long,
        format: PatchFormat
    ): InputStream {
        if (length == 0L) return ByteArrayInputStream(ByteArray(0))
        val slice = BoundedFileInputStream(patchFile, offset, length)
        val buffered = BufferedInputStream(slice, CHUNK_SIZE)
        return when (format) {
            PatchFormat.BSDZST10 -> ZstdInputStream(buffered)
            PatchFormat.BSDIFF40 -> BZip2CompressorInputStream(buffered)
        }
    }

    /**
     * Reads standard bsdiff 8-byte little-endian signed-magnitude integer (`offtin`).
     */
    internal fun readOfft(buf: ByteArray, offset: Int): Long {
        var y = (buf[offset + 7].toLong() and 0x7FL)
        y = y * 256L + (buf[offset + 6].toLong() and 0xFFL)
        y = y * 256L + (buf[offset + 5].toLong() and 0xFFL)
        y = y * 256L + (buf[offset + 4].toLong() and 0xFFL)
        y = y * 256L + (buf[offset + 3].toLong() and 0xFFL)
        y = y * 256L + (buf[offset + 2].toLong() and 0xFFL)
        y = y * 256L + (buf[offset + 1].toLong() and 0xFFL)
        y = y * 256L + (buf[offset].toLong() and 0xFFL)
        if ((buf[offset + 7].toInt() and 0x80) != 0) y = -y
        return y
    }

    private fun readFully(input: InputStream, buf: ByteArray, offset: Int, length: Int) {
        var readTotal = 0
        while (readTotal < length) {
            val n = input.read(buf, offset + readTotal, length - readTotal)
            if (n < 0) throw EOFException("Unexpected end of patch stream")
            readTotal += n
        }
    }

    private fun readFully(raf: RandomAccessFile, buf: ByteArray, offset: Int, length: Int) {
        var readTotal = 0
        while (readTotal < length) {
            val n = raf.read(buf, offset + readTotal, length - readTotal)
            if (n < 0) throw EOFException("Unexpected end of base APK stream")
            readTotal += n
        }
    }

    private class BoundedFileInputStream(
        file: File,
        startOffset: Long,
        private var remaining: Long
    ) : InputStream() {
        private val raf = RandomAccessFile(file, "r").apply { seek(startOffset) }

        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = raf.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = raf.read(b, off, toRead)
            if (n > 0) remaining -= n
            return n
        }

        override fun close() {
            raf.close()
        }
    }
}
