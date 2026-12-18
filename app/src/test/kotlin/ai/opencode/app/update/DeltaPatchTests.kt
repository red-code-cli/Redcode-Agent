package ai.opencode.app.update

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DeltaPatchTests {
    private val servers = mutableListOf<HttpServer>()
    private val tempDirs = mutableListOf<File>()

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.stop(0) } }
        servers.clear()
        tempDirs.forEach { runCatching { it.deleteRecursively() } }
        tempDirs.clear()
    }

    private fun newTempDir(): File =
        Files.createTempDirectory("redcode-delta-test-").toFile().also { tempDirs += it }

    private fun buildSyntheticApk(dexBytes: ByteArray, rootfsBytes: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("classes.dex"))
            zos.write(dexBytes)
            zos.closeEntry()

            val entry = ZipEntry("assets/runtime/ubuntu-rootfs.tgz").apply {
                method = ZipEntry.STORED
                size = rootfsBytes.size.toLong()
                compressedSize = rootfsBytes.size.toLong()
                crc = java.util.zip.CRC32().apply { update(rootfsBytes) }.value
            }
            zos.putNextEntry(entry)
            zos.write(rootfsBytes)
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun indexOfSubarray(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun buildRcDeltaPatch(oldApk: ByteArray, newApk: ByteArray, sharedSlice: ByteArray): ByteArray {
        val oldOffset = indexOfSubarray(oldApk, sharedSlice)
        val newOffset = indexOfSubarray(newApk, sharedSlice)
        require(oldOffset >= 0 && newOffset >= 0)

        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { out ->
            out.write("RCDELTA1".toByteArray(Charsets.US_ASCII))
            out.write(MessageDigest.getInstance("SHA-256").digest(oldApk))
            out.write(MessageDigest.getInstance("SHA-256").digest(newApk))
            out.writeLong(newApk.size.toLong())

            fun writeZdata(bytes: ByteArray) {
                if (bytes.isEmpty()) return
                val gz = ByteArrayOutputStream()
                GZIPOutputStream(gz).use { it.write(bytes) }
                val compressed = gz.toByteArray()
                out.writeByte(2)
                out.writeInt(compressed.size)
                out.write(compressed)
            }

            if (newOffset > 0) writeZdata(newApk.copyOfRange(0, newOffset))
            out.writeByte(1)
            out.writeLong(oldOffset.toLong())
            out.writeLong(sharedSlice.size.toLong())
            val tailStart = newOffset + sharedSlice.size
            if (tailStart < newApk.size) writeZdata(newApk.copyOfRange(tailStart, newApk.size))
            out.writeByte(0)
        }
        return baos.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun startServer(configure: (HttpServer) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).also {
            configure(it)
            it.start()
            servers += it
        }

    private fun fastHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    @Test
    fun deltaPatchApplierReconstructsBitExactApkAndRejectsWrongBase() {
        val dir = newTempDir()
        val rootfs = ByteArray(128 * 1024) { ((it * 31) and 0xFF).toByte() }
        val oldApkBytes = buildSyntheticApk("OLD_DEX_V1".repeat(400).toByteArray(), rootfs)
        val newApkBytes = buildSyntheticApk("NEW_DEX_V2_WITH_PATCH".repeat(450).toByteArray(), rootfs)
        val patchBytes = buildRcDeltaPatch(oldApkBytes, newApkBytes, rootfs)

        assertTrue("Delta patch should be much smaller than full APK", patchBytes.size < 25_000)

        val oldFile = File(dir, "base.apk").apply { writeBytes(oldApkBytes) }
        val patchFile = File(dir, "update.rcpatch").apply { writeBytes(patchBytes) }
        val outFile = File(dir, "reconstructed.apk")

        DeltaPatchApplier.apply(oldFile, patchFile, outFile)
        assertArrayEquals(newApkBytes, outFile.readBytes())
        assertEquals(sha256(newApkBytes), UpdateVerifier.computeSha256(outFile))

        val wrongBase = File(dir, "wrong-base.apk").apply { writeBytes(newApkBytes) }
        val rejected = runCatching { DeltaPatchApplier.apply(wrongBase, patchFile, File(dir, "bad.apk")) }
        assertTrue(rejected.isFailure)
        assertFalse(File(dir, "bad.apk").exists())
    }

    @Test
    fun downloaderUsesDeltaWhenBaseMatchesAndFallsBackToFullApkOnMismatchOr404() = runTest {
        val dir = newTempDir()
        val rootfs = ByteArray(96 * 1024) { ((it * 17) and 0xFF).toByte() }
        val oldApkBytes = buildSyntheticApk("OLD_DEX".repeat(300).toByteArray(), rootfs)
        val newApkBytes = buildSyntheticApk("NEW_DEX".repeat(350).toByteArray(), rootfs)
        val patchBytes = buildRcDeltaPatch(oldApkBytes, newApkBytes, rootfs)

        val deltaHits = AtomicInteger(0)
        val fullHits = AtomicInteger(0)
        val server = startServer { srv ->
            srv.createContext("/delta.rcpatch") { ex ->
                deltaHits.incrementAndGet()
                ex.sendResponseHeaders(200, patchBytes.size.toLong())
                ex.responseBody.use { it.write(patchBytes) }
            }
            srv.createContext("/missing.rcpatch") { ex ->
                ex.sendResponseHeaders(404, -1)
            }
            srv.createContext("/full.apk") { ex ->
                fullHits.incrementAndGet()
                ex.sendResponseHeaders(200, newApkBytes.size.toLong())
                ex.responseBody.use { it.write(newApkBytes) }
            }
        }

        val baseApk = File(dir, "installed.apk").apply { writeBytes(oldApkBytes) }
        val downloader = UpdateDownloader(
            updatesDirProvider = { File(dir, "updates") },
            httpClient = fastHttpClient(),
            allowInsecureHttpForTests = true,
        )

        val baseUrl = "http://127.0.0.1:${server.address.port}"
        val releaseDelta = UpdateReleaseMetadata(
            versionName = "0.2.2",
            versionCode = 200L,
            apkUrl = "$baseUrl/full.apk",
            assetSizeBytes = newApkBytes.size.toLong(),
            sha256 = sha256(newApkBytes),
            deltaUrl = "$baseUrl/delta.rcpatch",
            deltaBaseSha256 = sha256(oldApkBytes),
            deltaSizeBytes = patchBytes.size.toLong(),
            deltaSha256 = sha256(patchBytes),
        )

        // 1. Matching base APK downloads delta only (0 full APK requests).
        val patchedFile = downloader.download(releaseDelta, baseApkFile = baseApk) {}.getOrThrow()
        assertArrayEquals(newApkBytes, patchedFile.readBytes())
        assertEquals(1, deltaHits.get())
        assertEquals(0, fullHits.get())

        // 2. Broken delta URL (404) falls back to full APK seamlessly.
        patchedFile.delete()
        val releaseFallback = releaseDelta.copy(
            versionCode = 201L,
            deltaUrl = "$baseUrl/missing.rcpatch",
        )
        val fullFile = downloader.download(releaseFallback, baseApkFile = baseApk) {}.getOrThrow()
        assertArrayEquals(newApkBytes, fullFile.readBytes())
        assertEquals(1, fullHits.get())
    }
}
