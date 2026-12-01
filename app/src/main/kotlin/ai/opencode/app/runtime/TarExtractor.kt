package ai.opencode.app.runtime

import android.system.Os
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream

internal object TarExtractor {
    private const val BLOCK_SIZE = 512

    fun extractTarGz(
        archiveFile: File,
        destinationDir: File,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ) {
        val totalBytes = archiveFile.length().coerceAtLeast(1L)
        FileInputStream(archiveFile).use { rawFile ->
            extractTarGz(
                inputStream = rawFile,
                totalBytes = totalBytes,
                destinationDir = destinationDir,
                onProgress = onProgress,
            )
        }
    }

    fun extractTarGz(
        inputStream: InputStream,
        totalBytes: Long,
        destinationDir: File,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ) {
        if (!destinationDir.exists() && !destinationDir.mkdirs()) {
            throw IllegalStateException("Couldn't create extraction directory ${destinationDir.absolutePath}")
        }
        val canonicalRoot = destinationDir.canonicalPath
        val safeTotal = totalBytes.coerceAtLeast(1L)
        val hardLinkPending = ArrayList<Pair<File, String>>()

        val buffered = BufferedInputStream(inputStream, 64 * 1024)
        buffered.mark(2)
        val b0 = buffered.read()
        val b1 = buffered.read()
        buffered.reset()
        val isGzip = (b0 == 0x1F && b1 == 0x8B)

        val counting = CountingInputStream(buffered)
        val rawTarStream: InputStream = if (isGzip) GZIPInputStream(counting, 64 * 1024) else counting
        rawTarStream.use { tarStream ->
                val header = ByteArray(BLOCK_SIZE)
                var gnuLongName: String? = null
                var gnuLongLink: String? = null
                var paxPath: String? = null
                var paxLinkPath: String? = null
                var paxSize: Long? = null
                var entriesProcessed = 0

                while (true) {
                    val read = readFullyOrZero(tarStream, header)
                    if (read == 0 || header.all { it == 0.toByte() }) break
                    if (read < BLOCK_SIZE) throw EOFException("Unexpected end of tar header")

                    val rawName = readHeaderString(header, 0, 100)
                    val prefix = readHeaderString(header, 345, 155)
                    val baseName = if (prefix.isNotEmpty() && rawName.isNotEmpty()) "$prefix/$rawName" else rawName
                    val mode = parseOctal(header, 100, 8).toInt()
                    val headerSize = parseSize(header, 124, 12)
                    val typeFlag = header[156].toInt().toChar().let { if (it == '\u0000') '0' else it }
                    val rawLink = readHeaderString(header, 157, 100)

                    when (typeFlag) {
                        'L' -> {
                            gnuLongName = readTextEntry(tarStream, headerSize)
                            continue
                        }
                        'K' -> {
                            gnuLongLink = readTextEntry(tarStream, headerSize)
                            continue
                        }
                        'x' -> {
                            val pax = parsePaxHeaders(readTextEntry(tarStream, headerSize))
                            paxPath = pax["path"]
                            paxLinkPath = pax["linkpath"]
                            paxSize = pax["size"]?.toLongOrNull()
                            continue
                        }
                        'g' -> {
                            skipEntryPayload(tarStream, headerSize)
                            continue
                        }
                    }

                    val entryName = (paxPath ?: gnuLongName ?: baseName).trimStart('/')
                    val linkTarget = paxLinkPath ?: gnuLongLink ?: rawLink
                    val size = paxSize ?: headerSize

                    gnuLongName = null
                    gnuLongLink = null
                    paxPath = null
                    paxLinkPath = null
                    paxSize = null

                    if (entryName.isEmpty() || entryName == "." || entryName == "./") {
                        skipEntryPayload(tarStream, size)
                        continue
                    }

                    val normalizedName = entryName.removePrefix("./")
                    if (normalizedName.isEmpty()) {
                        skipEntryPayload(tarStream, size)
                        continue
                    }

                    val target = File(destinationDir, normalizedName)
                    val canonicalTarget = runCatching { target.canonicalPath }.getOrElse { target.absolutePath }
                    if (canonicalTarget != canonicalRoot && !canonicalTarget.startsWith(canonicalRoot + File.separator)) {
                        skipEntryPayload(tarStream, size)
                        throw SecurityException("Blocked unsafe archive entry: $normalizedName")
                    }

                    when (typeFlag) {
                        '5' -> {
                            target.mkdirs()
                            applyMode(target, mode)
                            skipEntryPayload(tarStream, size)
                        }
                        '2' -> {
                            target.parentFile?.mkdirs()
                            deleteExisting(target)
                            runCatching { Os.symlink(linkTarget, target.absolutePath) }
                            skipEntryPayload(tarStream, size)
                        }
                        '1' -> {
                            target.parentFile?.mkdirs()
                            deleteExisting(target)
                            val linkSource = File(destinationDir, linkTarget.trimStart('/').removePrefix("./"))
                            if (linkSource.exists()) {
                                val linked = runCatching { Os.link(linkSource.absolutePath, target.absolutePath) }.isSuccess
                                if (!linked) {
                                    linkSource.inputStream().use { input ->
                                        FileOutputStream(target).use { output -> input.copyTo(output) }
                                    }
                                    applyMode(target, mode)
                                }
                            } else {
                                hardLinkPending += target to linkTarget.trimStart('/').removePrefix("./")
                            }
                            skipEntryPayload(tarStream, size)
                        }
                        '0', '7' -> {
                            target.parentFile?.mkdirs()
                            deleteExisting(target)
                            writeFilePayload(tarStream, target, size)
                            applyMode(target, mode)
                        }
                        else -> {
                            skipEntryPayload(tarStream, size)
                        }
                    }

                    entriesProcessed++
                    if (entriesProcessed % 64 == 0) {
                        onProgress(counting.bytesRead.coerceAtMost(safeTotal), safeTotal)
                    }
                }
            }
            onProgress(safeTotal, safeTotal)

        for ((target, relativeSource) in hardLinkPending) {
            val source = File(destinationDir, relativeSource)
            if (source.exists() && !target.exists()) {
                val linked = runCatching { Os.link(source.absolutePath, target.absolutePath) }.isSuccess
                if (!linked) {
                    source.inputStream().use { input ->
                        FileOutputStream(target).use { output -> input.copyTo(output) }
                    }
                }
            }
        }
    }

    fun extractSingleBinaryFromTarGz(archiveFile: File, binaryName: String, destinationFile: File) {
        val tempDir = File(destinationFile.parentFile ?: archiveFile.parentFile, ".extract-${System.nanoTime()}")
        try {
            extractTarGz(archiveFile, tempDir)
            val candidate = tempDir.walkTopDown()
                .firstOrNull { it.isFile && (it.name == binaryName || it.name == "$binaryName-linux-arm64") }
                ?: throw IllegalStateException("Archive did not contain '$binaryName' binary")
            destinationFile.parentFile?.mkdirs()
            val tmpTarget = File(destinationFile.parentFile, "${destinationFile.name}.tmp")
            candidate.inputStream().use { input ->
                FileOutputStream(tmpTarget).use { output -> input.copyTo(output) }
            }
            tmpTarget.setReadable(true, false)
            tmpTarget.setExecutable(true, false)
            runCatching { Os.chmod(tmpTarget.absolutePath, 493) } // 0755
            if (destinationFile.exists()) destinationFile.delete()
            if (!tmpTarget.renameTo(destinationFile)) {
                tmpTarget.copyTo(destinationFile, overwrite = true)
                tmpTarget.delete()
            }
            destinationFile.setExecutable(true, false)
            runCatching { Os.chmod(destinationFile.absolutePath, 493) }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun deleteExisting(file: File) {
        val isSymlink = runCatching {
            val stat = Os.lstat(file.absolutePath)
            android.system.OsConstants.S_ISLNK(stat.st_mode)
        }.getOrDefault(false)
        if (isSymlink || file.exists()) {
            file.deleteRecursively()
        }
    }

    private fun applyMode(file: File, mode: Int) {
        if (mode <= 0) return
        val permissions = mode and 0b111_111_111_111
        runCatching { Os.chmod(file.absolutePath, permissions) }
        if ((permissions and 0b001_000_000) != 0) {
            file.setExecutable(true, (permissions and 0b000_001_001) == 0)
        }
    }

    private fun writeFilePayload(stream: InputStream, target: File, size: Long) {
        FileOutputStream(target).use { out ->
            val buffer = ByteArray(32 * 1024)
            var remaining = size
            while (remaining > 0) {
                val toRead = minOf(remaining, buffer.size.toLong()).toInt()
                val n = stream.read(buffer, 0, toRead)
                if (n < 0) throw EOFException("Unexpected end of file payload for ${target.name}")
                out.write(buffer, 0, n)
                remaining -= n
            }
        }
        skipPadding(stream, size)
    }

    private fun readTextEntry(stream: InputStream, size: Long): String {
        val bytes = ByteArrayOutputStream(size.toInt().coerceAtLeast(0))
        val buffer = ByteArray(8192)
        var remaining = size
        while (remaining > 0) {
            val toRead = minOf(remaining, buffer.size.toLong()).toInt()
            val n = stream.read(buffer, 0, toRead)
            if (n < 0) throw EOFException("Unexpected end of extended tar entry")
            bytes.write(buffer, 0, n)
            remaining -= n
        }
        skipPadding(stream, size)
        return bytes.toString(StandardCharsets.UTF_8.name()).trimEnd('\u0000', '\n', '\r')
    }

    private fun skipEntryPayload(stream: InputStream, size: Long) {
        skipExact(stream, size)
        skipPadding(stream, size)
    }

    private fun skipPadding(stream: InputStream, size: Long) {
        val remainder = (size % BLOCK_SIZE).toInt()
        if (remainder != 0) {
            skipExact(stream, (BLOCK_SIZE - remainder).toLong())
        }
    }

    private fun skipExact(stream: InputStream, count: Long) {
        var remaining = count
        val scratch = ByteArray(8192)
        while (remaining > 0) {
            val toRead = minOf(remaining, scratch.size.toLong()).toInt()
            val n = stream.read(scratch, 0, toRead)
            if (n < 0) throw EOFException("Unexpected EOF while skipping tar payload")
            remaining -= n
        }
    }

    private fun readFullyOrZero(stream: InputStream, target: ByteArray): Int {
        var offset = 0
        while (offset < target.size) {
            val n = stream.read(target, offset, target.size - offset)
            if (n < 0) return offset
            offset += n
        }
        return offset
    }

    private fun readHeaderString(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val max = offset + length
        while (end < max && header[end] != 0.toByte()) end++
        return String(header, offset, end - offset, StandardCharsets.UTF_8)
    }

    private fun parseOctal(header: ByteArray, offset: Int, length: Int): Long {
        var result = 0L
        var seenDigit = false
        for (i in offset until offset + length) {
            val b = header[i].toInt() and 0xFF
            if (b == 0 || b == ' '.code) {
                if (seenDigit) break
                continue
            }
            if (b in '0'.code..'7'.code) {
                seenDigit = true
                result = (result shl 3) or (b - '0'.code).toLong()
            }
        }
        return result
    }

    private fun parseSize(header: ByteArray, offset: Int, length: Int): Long {
        val first = header[offset].toInt() and 0xFF
        if ((first and 0x80) != 0) {
            var value = (first and 0x7F).toLong()
            for (i in 1 until length) {
                value = (value shl 8) or (header[offset + i].toInt() and 0xFF).toLong()
            }
            return value
        }
        return parseOctal(header, offset, length)
    }

    private fun parsePaxHeaders(raw: String): Map<String, String> {
        val result = HashMap<String, String>()
        for (line in raw.lineSequence()) {
            val space = line.indexOf(' ')
            if (space <= 0) continue
            val rest = line.substring(space + 1)
            val eq = rest.indexOf('=')
            if (eq <= 0) continue
            val key = rest.substring(0, eq)
            val value = rest.substring(eq + 1)
            result[key] = value
        }
        return result
    }

    private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) bytesRead++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) bytesRead += n
            return n
        }
    }
}
