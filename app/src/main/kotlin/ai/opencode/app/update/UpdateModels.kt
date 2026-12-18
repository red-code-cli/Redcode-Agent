package ai.opencode.app.update

import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.sharing.SharedKey
import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable
data class UpdateReleaseMetadata(
    val versionName: String,
    val versionCode: Long = 0L,
    val tagName: String = "",
    val title: String = "",
    val releaseNotes: String = "",
    val apkUrl: String,
    val assetSizeBytes: Long = 0L,
    val sha256: String = "",
    val signingCertSha256: String = "",
    val mandatory: Boolean = false,
    val minSupportedVersionCode: Long? = null,
    val packageName: String? = null,
    val publishedAt: String = "",
    val isPrerelease: Boolean = false,
    val source: String = "github",
    val deltaUrl: String = "",
    val deltaBaseSha256: String = "",
    val deltaSizeBytes: Long = 0L,
    val deltaSha256: String = "",
) {
    val cacheKey: String
        get() {
            val safeVersion = versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val codePart = if (versionCode > 0L) versionCode.toString() else "tag"
            return "${safeVersion}_$codePart"
        }

    fun supportsDeltaFor(baseApkSha256: String?): Boolean =
        deltaUrl.isNotBlank() &&
            deltaSizeBytes > 0L &&
            deltaBaseSha256.isNotBlank() &&
            baseApkSha256 != null &&
            baseApkSha256.trim().equals(deltaBaseSha256.trim(), ignoreCase = true)

    fun effectiveDownloadSizeBytes(baseApkSha256: String?): Long =
        if (supportsDeltaFor(baseApkSha256)) deltaSizeBytes else assetSizeBytes

    fun isMandatoryFor(currentVersionCode: Long): Boolean =
        mandatory || (minSupportedVersionCode != null && currentVersionCode > 0L && currentVersionCode < minSupportedVersionCode)
}

data class AppVersionInfo(
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val signingCertSha256: Set<String> = emptySet(),
)

enum class UpdatePhase {
    Idle,
    Checking,
    Available,
    Downloading,
    Verifying,
    PermissionRequired,
    ReadyToInstall,
    Installing,
    Failed,
}

data class UpdateState(
    val phase: UpdatePhase = UpdatePhase.Idle,
    val currentVersionName: String = "",
    val currentVersionCode: Long = 0L,
    val availableRelease: UpdateReleaseMetadata? = null,
    val isDialogVisible: Boolean = false,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val progress: Float? = null,
    val downloadedApkPath: String? = null,
    val errorMessage: String? = null,
    val lastCheckedAtMillis: Long = 0L,
) {
    val isMandatory: Boolean
        get() = availableRelease?.isMandatoryFor(currentVersionCode) == true
}

object UpdateKeys {
    val customManifestUrl: SharedKey<String> = SharedKey.appStorage("redcode_update_manifest_url", "")
    val pendingReleaseJson: SharedKey<String> = SharedKey.appStorage("redcode_update_pending_release", "")
    val lastCheckedAtMillis: SharedKey<Long> = SharedKey.appStorage("redcode_update_last_checked_ms", 0L)
    val downloadedApkPath: SharedKey<String> = SharedKey.appStorage("redcode_update_downloaded_apk_path", "")
    val downloadedApkCacheKey: SharedKey<String> = SharedKey.appStorage("redcode_update_downloaded_apk_key", "")
}

object AppVersionComparator {
    data class ParsedSemVer(
        val segments: List<Int>,
        val prerelease: String?,
    )

    fun normalizeVersionLabel(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("v", ignoreCase = true) && trimmed.length > 1 && trimmed[1].isDigit()) {
            trimmed.substring(1)
        } else {
            trimmed
        }
    }

    fun parseSemVer(raw: String): ParsedSemVer? {
        val cleaned = normalizeVersionLabel(raw).substringBefore('+')
        if (cleaned.isEmpty()) return null
        val dashIndex = cleaned.indexOf('-')
        val basePart = if (dashIndex >= 0) cleaned.substring(0, dashIndex) else cleaned
        val prePart = if (dashIndex >= 0) cleaned.substring(dashIndex + 1).takeIf { it.isNotEmpty() } else null
        val rawSegments = basePart.split('.')
        if (rawSegments.isEmpty()) return null
        val nums = rawSegments.map { it.toIntOrNull() ?: return null }
        return ParsedSemVer(nums, prePart)
    }

    fun compareBaseVersions(left: ParsedSemVer, right: ParsedSemVer): Int {
        val maxLen = maxOf(left.segments.size, right.segments.size)
        for (i in 0 until maxLen) {
            val l = left.segments.getOrElse(i) { 0 }
            val r = right.segments.getOrElse(i) { 0 }
            if (l != r) return l.compareTo(r)
        }
        return 0
    }

    fun isUpdateAvailable(
        currentPackageName: String,
        currentVersionName: String,
        currentVersionCode: Long,
        candidate: UpdateReleaseMetadata,
    ): Boolean {
        if (candidate.apkUrl.isBlank()) return false
        val targetPackage = candidate.packageName?.trim()?.takeIf { it.isNotEmpty() }
        if (targetPackage != null && currentPackageName.isNotEmpty() && targetPackage != currentPackageName) {
            return false
        }

        val currentSemVer = parseSemVer(currentVersionName)
        val remoteSemVer = parseSemVer(candidate.versionName)

        if (currentSemVer != null && remoteSemVer != null) {
            val baseComparison = compareBaseVersions(remoteSemVer, currentSemVer)
            if (baseComparison < 0) return false
        }

        // Compare integer versionCode primarily so installed builds (>= manifest code) never loop.
        if (candidate.versionCode > 0L && currentVersionCode > 0L) {
            return candidate.versionCode > currentVersionCode
        }

        if (currentSemVer != null && remoteSemVer != null) {
            val baseComparison = compareBaseVersions(remoteSemVer, currentSemVer)
            if (baseComparison > 0) return true
            return currentSemVer.prerelease != null && remoteSemVer.prerelease == null
        }

        return false
    }

    fun isBetterCandidate(
        candidate: UpdateReleaseMetadata,
        than: UpdateReleaseMetadata,
    ): Boolean {
        val left = parseSemVer(candidate.versionName)
        val right = parseSemVer(than.versionName)
        if (left != null && right != null) {
            val baseComparison = compareBaseVersions(left, right)
            if (baseComparison != 0) return baseComparison > 0
            if ((right.prerelease != null) != (left.prerelease != null)) {
                return left.prerelease == null
            }
        }
        if (candidate.versionCode != than.versionCode) {
            return candidate.versionCode > than.versionCode
        }
        return !candidate.isPrerelease && than.isPrerelease
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return ""
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }
}

interface UpdateClient {
    val state: StateFlow<UpdateState>

    fun checkOnAppLaunch()
    suspend fun checkForUpdates(force: Boolean = false): Result<UpdateReleaseMetadata?>
    fun startUpdate()
    fun dismissForLater()
    fun retry()
    fun cancelDownload()
    fun requestInstallPermissionSettings()
    fun onHostResumed(canInstallPackages: Boolean)
    fun verifyPostUpdateCleanup()
    fun handleInstallStatus(status: Int, statusMessage: String?, confirmIntent: Intent?)

    companion object Key : DependencyKey<UpdateClient> {
        private val inertState = MutableStateFlow(UpdateState())

        override val liveValue: UpdateClient by lazy { LiveUpdateManager() }

        override val testValue: UpdateClient = object : UpdateClient {
            override val state: StateFlow<UpdateState> = inertState
            override fun checkOnAppLaunch() {}
            override suspend fun checkForUpdates(force: Boolean): Result<UpdateReleaseMetadata?> = Result.success(null)
            override fun startUpdate() {}
            override fun dismissForLater() {}
            override fun retry() {}
            override fun cancelDownload() {}
            override fun requestInstallPermissionSettings() {}
            override fun onHostResumed(canInstallPackages: Boolean) {}
            override fun verifyPostUpdateCleanup() {}
            override fun handleInstallStatus(status: Int, statusMessage: String?, confirmIntent: Intent?) {}
        }
    }
}
