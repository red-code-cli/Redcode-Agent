package ai.opencode.app.update

import ai.opencode.core.log.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

data class DownloadProgress(
    val bytesDownloaded: Long,
    val totalBytes: Long,
) {
    val fraction: Float?
        get() = if (totalBytes > 0L) (bytesDownloaded.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f) else null
}

class UpdateDownloader(
    private val updatesDirProvider: () -> File,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val allowInsecureHttpForTests: Boolean = false,
) {
    fun updatesDir(): File = updatesDirProvider().apply { mkdirs() }

    fun targetApkFile(release: UpdateReleaseMetadata): File =
        File(updatesDir(), "redcode-${release.cacheKey}.apk")

    fun partialApkFile(release: UpdateReleaseMetadata): File =
        File(updatesDir(), "redcode-${release.cacheKey}.apk.part")

    fun cleanupObsoleteFiles(keepCacheKey: String? = null) {
        val dir = updatesDirProvider()
        if (!dir.exists()) return
        val keepPrefix = keepCacheKey?.let { "redcode-$it." }
        dir.listFiles()?.forEach { child ->
            if (keepPrefix != null && child.name.startsWith(keepPrefix)) return@forEach
            runCatching { child.delete() }
        }
    }

    suspend fun download(
        release: UpdateReleaseMetadata,
        onProgress: (DownloadProgress) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val url = release.apkUrl.trim()
            if (!isSafeUrl(url)) {
                throw IOException("Blocked insecure update download URL (HTTPS required)")
            }

            val dir = updatesDir()
            val finalFile = targetApkFile(release)
            val partFile = partialApkFile(release)
            cleanupObsoleteFiles(keepCacheKey = release.cacheKey)

            val expectedSize = release.assetSizeBytes
            if (finalFile.exists() && finalFile.length() > 0L) {
                if (expectedSize <= 0L || finalFile.length() == expectedSize) {
                    val total = if (expectedSize > 0L) expectedSize else finalFile.length()
                    onProgress(DownloadProgress(finalFile.length(), total))
                    return@runCatching finalFile
                }
                finalFile.delete()
            }

            var lastError: Throwable? = null
            val retryDelaysMs = longArrayOf(0L, 1_000L, 2_500L)
            for (attempt in retryDelaysMs.indices) {
                coroutineContext.ensureActive()
                if (retryDelaysMs[attempt] > 0L) delay(retryDelaysMs[attempt])

                try {
                    downloadOnce(
                        url = url,
                        expectedSize = expectedSize,
                        partFile = partFile,
                        finalFile = finalFile,
                        dir = dir,
                        onProgress = onProgress,
                    )
                    return@runCatching finalFile
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: IOException) {
                    lastError = error
                    AppLog.network.info { "update download retry ${attempt + 1}: ${error.javaClass.simpleName}" }
                    if (attempt == retryDelaysMs.lastIndex) break
                }
            }
            throw lastError ?: IOException("Failed to download update package")
        }
    }

    private suspend fun downloadOnce(
        url: String,
        expectedSize: Long,
        partFile: File,
        finalFile: File,
        dir: File,
        onProgress: (DownloadProgress) -> Unit,
    ) {
        var existingBytes = if (partFile.exists()) partFile.length() else 0L
        if (expectedSize > 0L && existingBytes > expectedSize) {
            partFile.delete()
            existingBytes = 0L
        }

        val requestBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/vnd.android.package-archive, application/octet-stream, */*")
        if (existingBytes > 0L) {
            requestBuilder.header("Range", "bytes=$existingBytes-")
        }

        httpClient.newCall(requestBuilder.build()).execute().use { response ->
            val code = response.code
            if (code == 416) {
                partFile.delete()
                throw IOException("Range mismatch on partial update; restarting download")
            }
            if (!response.isSuccessful) {
                throw IOException("Download server returned HTTP $code")
            }

            val isPartial = code == 206 && existingBytes > 0L
            val body = response.body
            val contentLength = body.contentLength()
            val totalBytes = when {
                isPartial && contentLength > 0L -> existingBytes + contentLength
                !isPartial && contentLength > 0L -> contentLength
                expectedSize > 0L -> expectedSize
                else -> -1L
            }

            if (!isPartial) {
                existingBytes = 0L
            }

            if (totalBytes > 0L && dir.usableSpace > 0L && dir.usableSpace < totalBytes + MIN_FREE_MARGIN_BYTES) {
                throw IOException("Insufficient free storage space for update package")
            }

            var downloaded = existingBytes
            var lastEmitTime = 0L
            onProgress(DownloadProgress(downloaded, totalBytes))

            FileOutputStream(partFile, isPartial).use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmitTime >= PROGRESS_THROTTLE_MS) {
                            lastEmitTime = now
                            onProgress(DownloadProgress(downloaded, totalBytes))
                        }
                    }
                    output.fd.sync()
                }
            }

            if (partFile.length() <= 0L) {
                partFile.delete()
                throw IOException("Downloaded update file is empty")
            }
            if (totalBytes > 0L && partFile.length() != totalBytes) {
                throw IOException("Download incomplete (${partFile.length()} of $totalBytes bytes)")
            }

            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            val finalTotal = if (totalBytes > 0L) totalBytes else finalFile.length()
            onProgress(DownloadProgress(finalFile.length(), finalTotal))
        }
    }

    private fun isSafeUrl(url: String): Boolean {
        if (url.startsWith("https://", ignoreCase = true)) return true
        return allowInsecureHttpForTests && url.startsWith("http://", ignoreCase = true)
    }

    companion object {
        private const val USER_AGENT = "Redcode-Android-Updater"
        private const val BUFFER_SIZE = 64 * 1024
        private const val PROGRESS_THROTTLE_MS = 100L
        private const val MIN_FREE_MARGIN_BYTES = 16L * 1024L * 1024L

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
