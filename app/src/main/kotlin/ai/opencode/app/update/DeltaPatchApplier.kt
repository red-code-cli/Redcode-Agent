package ai.opencode.app.update

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

object DeltaPatchApplier {
    private val MAGIC = "RCDELTA1".toByteArray(Charsets.US_ASCII)
    private const val OP_END = 0
    private const val OP_COPY = 1
    private const val OP_ZDATA = 2
    private const val MAX_ZDATA_CHUNK_BYTES = 128 * 1024 * 1024
    private const val BUFFER_BYTES = 64 * 1024

    data class PatchHeader(
        val baseSha256Hex: String,
        val targetSha256Hex: String,
        val targetSizeBytes: Long,
    )

    fun readHeader(patchFile: File): PatchHeader {
        if (!patchFile.isFile || patchFile.length() < 81L) {
            throw IOException("Patch file missing or too small")
        }
        DataInputStream(BufferedInputStream(FileInputStream(patchFile))).use { input ->
            return readHeaderFromStream(input)
        }
    }

    fun apply(
        baseApk: File,
        patchFile: File,
        outputApk: File,
        onProgress: (writtenBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): File {
        if (!baseApk.isFile || !baseApk.canRead()) {
            throw IOException("Installed base APK is not readable")
        }
        if (!patchFile.isFile || patchFile.length() < 81L) {
            throw IOException("Delta patch file is invalid")
        }

        val tmpOutput = File(outputApk.parentFile ?: patchFile.parentFile, "${outputApk.name}.patchtmp")
        runCatching { tmpOutput.delete() }

        try {
            DataInputStream(BufferedInputStream(FileInputStream(patchFile))).use { patchIn ->
                val header = readHeaderFromStream(patchIn)
                val actualBaseSha = UpdateVerifier.computeSha256(baseApk).lowercase()
                if (actualBaseSha != header.baseSha256Hex) {
                    throw SecurityException("Installed APK digest does not match delta base")
                }
                if (header.targetSizeBytes <= 0L) {
                    throw IOException("Delta patch declares empty target size")
                }

                val targetDigest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(BUFFER_BYTES)
                var totalWritten = 0L

                RandomAccessFile(baseApk, "r").use { baseRaf ->
                    BufferedOutputStream(FileOutputStream(tmpOutput), BUFFER_BYTES).use { out ->
                        var sawEnd = false
                        while (!sawEnd) {
                            val op = patchIn.read()
                            if (op < 0) throw EOFException("Delta patch ended unexpectedly before OP_END")
                            when (op) {
                                OP_END -> sawEnd = true
                                OP_COPY -> {
                                    val srcOffset = patchIn.readLong()
                                    val length = patchIn.readLong()
                                    if (srcOffset < 0L || length < 0L || srcOffset + length > baseRaf.length()) {
                                        throw IOException("Invalid OP_COPY bounds in delta patch")
                                    }
                                    baseRaf.seek(srcOffset)
                                    var remaining = length
                                    while (remaining > 0L) {
                                        val chunkLimit = minOf(remaining, buffer.size.toLong()).toInt()
                                        val n = baseRaf.read(buffer, 0, chunkLimit)
                                        if (n <= 0) throw EOFException("Unexpected base APK EOF during OP_COPY")
                                        out.write(buffer, 0, n)
                                        targetDigest.update(buffer, 0, n)
                                        totalWritten += n
                                        remaining -= n
                                    }
                                    onProgress(totalWritten, header.targetSizeBytes)
                                }

                                OP_ZDATA -> {
                                    val compLen = patchIn.readInt()
                                    if (compLen <= 0 || compLen > MAX_ZDATA_CHUNK_BYTES) {
                                        throw IOException("Invalid OP_ZDATA length: $compLen")
                                    }
                                    val limited = BoundedInputStream(patchIn, compLen.toLong())
                                    GZIPInputStream(limited, BUFFER_BYTES).use { gzip ->
                                        while (true) {
                                            val n = gzip.read(buffer)
                                            if (n <= 0) break
                                            out.write(buffer, 0, n)
                                            targetDigest.update(buffer, 0, n)
                                            totalWritten += n
                                        }
                                    }
                                    // Ensure any trailing gzip trailer bytes inside compLen were consumed cleanly.
                                    limited.drainRemaining()
                                    onProgress(totalWritten, header.targetSizeBytes)
                                }

                                else -> throw IOException("Unknown delta opcode: $op")
                            }
                        }
                        out.flush()
                    }
                }

                if (totalWritten != header.targetSizeBytes) {
                    throw IOException("Reconstructed APK size mismatch: $totalWritten != ${header.targetSizeBytes}")
                }
                val actualTargetSha = targetDigest.digest().toHexString()
                if (actualTargetSha != header.targetSha256Hex) {
                    throw SecurityException("Reconstructed APK SHA-256 mismatch")
                }
            }

            if (outputApk.exists() && !outputApk.delete()) {
                throw IOException("Could not replace stale output APK")
            }
            if (!tmpOutput.renameTo(outputApk)) {
                tmpOutput.copyTo(outputApk, overwrite = true)
                tmpOutput.delete()
            }
            return outputApk
        } catch (t: Throwable) {
            runCatching { tmpOutput.delete() }
            throw t
        }
    }

    private fun readHeaderFromStream(input: DataInputStream): PatchHeader {
        val magic = ByteArray(MAGIC.size)
        input.readFully(magic)
        if (!magic.contentEquals(MAGIC)) {
            throw IOException("Unsupported delta patch format")
        }
        val baseSha = ByteArray(32)
        val targetSha = ByteArray(32)
        input.readFully(baseSha)
        input.readFully(targetSha)
        val targetSize = input.readLong()
        return PatchHeader(
            baseSha256Hex = baseSha.toHexString(),
            targetSha256Hex = targetSha.toHexString(),
            targetSizeBytes = targetSize,
        )
    }

    private fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it) }

    private class BoundedInputStream(
        private val delegate: InputStream,
        private var remaining: Long,
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = delegate.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val clamped = minOf(len.toLong(), remaining).toInt()
            val n = delegate.read(b, off, clamped)
            if (n > 0) remaining -= n
            return n
        }

        fun drainRemaining() {
            if (remaining <= 0L) return
            val sink = ByteArray(1024)
            while (remaining > 0L) {
                val n = read(sink, 0, minOf(sink.size.toLong(), remaining).toInt())
                if (n < 0) break
            }
        }
    }
}
