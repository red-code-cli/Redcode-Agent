package ai.opencode.app.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest

data class ApkArchiveMetadata(
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val signingCertSha256: Set<String>,
)

fun interface ApkArchiveInspector {
    fun inspect(apkFile: File): ApkArchiveMetadata?
}

data class VerifiedUpdatePackage(
    val apkFile: File,
    val sha256: String,
    val archiveMetadata: ApkArchiveMetadata,
)

class UpdateVerifier(
    private val contextProvider: () -> Context,
    private val inspector: ApkArchiveInspector? = null,
) {
    fun readInstalledAppInfo(): AppVersionInfo {
        val context = contextProvider()
        val pm = context.packageManager
        val flags = PackageManager.PackageInfoFlags.of(
            (PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_META_DATA).toLong(),
        )
        val info = pm.getPackageInfo(context.packageName, flags)
        return AppVersionInfo(
            packageName = info.packageName ?: context.packageName,
            versionName = info.versionName ?: "0.1.0",
            versionCode = info.longVersionCode,
            signingCertSha256 = extractSigningCertDigests(info),
        )
    }

    suspend fun verify(
        apkFile: File,
        release: UpdateReleaseMetadata,
        installed: AppVersionInfo = readInstalledAppInfo(),
    ): Result<VerifiedUpdatePackage> = withContext(Dispatchers.IO) {
        val outcome = runCatching {
            if (!apkFile.exists() || !apkFile.isFile || apkFile.length() < 64L) {
                throw SecurityException("Downloaded APK file is missing or incomplete")
            }
            if (!hasZipMagicHeader(apkFile)) {
                throw SecurityException("Downloaded file is not a valid Android APK archive")
            }

            val actualSha256 = computeSha256(apkFile)
            val expectedSha256 = release.sha256.trim().lowercase()
            if (expectedSha256.isNotEmpty() && actualSha256 != expectedSha256) {
                throw SecurityException("APK checksum verification failed")
            }

            val archive = inspectArchive(apkFile)
                ?: throw SecurityException("Unable to read package metadata from downloaded APK")

            if (installed.packageName.isNotEmpty() && archive.packageName != installed.packageName) {
                throw SecurityException(
                    "Update package ID mismatch (expected ${installed.packageName}, got ${archive.packageName})",
                )
            }

            if (installed.versionCode > 0L && archive.versionCode < installed.versionCode) {
                throw SecurityException("Downgrading from code ${installed.versionCode} to ${archive.versionCode} is not allowed")
            }
            if (release.versionCode > 0L && archive.versionCode != release.versionCode) {
                throw SecurityException(
                    "APK version code (${archive.versionCode}) does not match release metadata (${release.versionCode})",
                )
            }

            val expectedReleaseCert = release.signingCertSha256.trim().lowercase()
            if (expectedReleaseCert.isNotEmpty() && archive.signingCertSha256.none { it == expectedReleaseCert }) {
                throw SecurityException("Update package signing certificate does not match release metadata")
            }

            if (installed.signingCertSha256.isNotEmpty()) {
                if (archive.signingCertSha256.isEmpty()) {
                    throw SecurityException("Update package is missing an Android signing certificate")
                }
                val compatibleCert = archive.signingCertSha256.any { it in installed.signingCertSha256 }
                if (!compatibleCert) {
                    throw SecurityException(
                        "Update APK signing certificate is incompatible with the installed Redcode app",
                    )
                }
            }

            VerifiedUpdatePackage(
                apkFile = apkFile,
                sha256 = actualSha256,
                archiveMetadata = archive,
            )
        }

        if (outcome.isFailure) {
            runCatching { apkFile.delete() }
        }
        outcome
    }

    private fun inspectArchive(apkFile: File): ApkArchiveMetadata? {
        inspector?.let { return it.inspect(apkFile) }
        val context = contextProvider()
        val pm = context.packageManager
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        val info = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return null
        return ApkArchiveMetadata(
            packageName = info.packageName ?: return null,
            versionName = info.versionName.orEmpty(),
            versionCode = info.longVersionCode,
            signingCertSha256 = extractSigningCertDigests(info),
        )
    }

    private fun hasZipMagicHeader(file: File): Boolean {
        val header = ByteArray(4)
        FileInputStream(file).use { input ->
            if (input.read(header) != 4) return false
        }
        return header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            header[2] == 0x03.toByte() &&
            header[3] == 0x04.toByte()
    }

    companion object {
        fun computeSha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun extractSigningCertDigests(info: PackageInfo): Set<String> {
            val signingInfo = info.signingInfo ?: return emptySet()
            val signatures = buildList {
                signingInfo.apkContentsSigners?.let { addAll(it) }
                signingInfo.signingCertificateHistory?.let { addAll(it) }
            }
            if (signatures.isEmpty()) return emptySet()
            return signatures.mapNotNull { signature ->
                runCatching {
                    val digest = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                    digest.joinToString("") { "%02x".format(it) }
                }.getOrNull()
            }.toSet()
        }
    }
}
