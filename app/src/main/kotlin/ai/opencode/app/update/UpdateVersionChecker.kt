package ai.opencode.app.update

import ai.opencode.core.log.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

class UpdateVersionChecker(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val releasesApiUrl: String = DEFAULT_GITHUB_RELEASES_URL,
    private val allowInsecureHttpForTests: Boolean = false,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    suspend fun fetchLatestUpdate(
        current: AppVersionInfo,
        customManifestUrl: String? = null,
        includePrereleases: Boolean = current.packageName.endsWith(".debug"),
    ): Result<UpdateReleaseMetadata?> = withContext(Dispatchers.IO) {
        runCatching {
            val candidates = mutableListOf<UpdateReleaseMetadata>()

            val manifestUrl = customManifestUrl?.trim().orEmpty()
            if (manifestUrl.isNotEmpty()) {
                validateUrl(manifestUrl)
                val body = fetchTextWithRetry(manifestUrl)
                candidates += parseManifestPayload(body, current.packageName)
            }

            if (manifestUrl.isEmpty() || candidates.isEmpty()) {
                validateUrl(releasesApiUrl)
                val releasesBody = fetchTextWithRetry(releasesApiUrl, accept = "application/vnd.github+json")
                candidates += parseGitHubReleases(
                    payload = releasesBody,
                    current = current,
                    includePrereleases = includePrereleases,
                )
            }

            val eligible = candidates
                .filter { isSafeDownloadUrl(it.apkUrl) }
                .filter { candidate ->
                    AppVersionComparator.isUpdateAvailable(
                        currentPackageName = current.packageName,
                        currentVersionName = current.versionName,
                        currentVersionCode = current.versionCode,
                        candidate = candidate,
                    )
                }

            var best: UpdateReleaseMetadata? = null
            for (candidate in eligible) {
                if (best == null || AppVersionComparator.isBetterCandidate(candidate, best)) {
                    best = candidate
                }
            }

            val resolved = best ?: return@runCatching null
            // Preserve mandatory lock if any eligible newer release is mandatory for the installed version.
            val anyMandatory = eligible.any { it.isMandatoryFor(current.versionCode) }
            if (anyMandatory && !resolved.isMandatoryFor(current.versionCode)) {
                resolved.copy(mandatory = true)
            } else {
                resolved
            }
        }
    }

    internal fun parseManifestPayload(
        payload: String,
        targetPackageName: String,
    ): List<UpdateReleaseMetadata> {
        val element = json.parseToJsonElement(payload)
        val entries = when (element) {
            is JsonArray -> element.mapNotNull { parseManifestObject(it as? JsonObject ?: return@mapNotNull null, source = "manifest") }
            is JsonObject -> {
                val list = element["releases"]?.jsonArray
                    ?: element["packages"]?.jsonArray
                if (list != null) {
                    list.mapNotNull { parseManifestObject(it as? JsonObject ?: return@mapNotNull null, source = "manifest") }
                } else {
                    val nested = element["android"] as? JsonObject ?: element
                    listOfNotNull(parseManifestObject(nested, source = "manifest"))
                }
            }
            else -> emptyList()
        }
        return entries.filter { entry ->
            entry.packageName.isNullOrBlank() || targetPackageName.isBlank() || entry.packageName == targetPackageName
        }
    }

    private fun parseManifestObject(obj: JsonObject, source: String): UpdateReleaseMetadata? {
        val apkUrl = obj.stringValue("apkUrl", "apk_url", "downloadUrl", "download_url", "url") ?: return null
        val versionName = obj.stringValue("versionName", "version_name", "version", "tagName", "tag_name")
            ?.let(AppVersionComparator::normalizeVersionLabel)
            ?: return null
        val versionCode = obj.longValue("versionCode", "version_code", "code") ?: 0L
        val tagName = obj.stringValue("tagName", "tag_name") ?: versionName
        val title = obj.stringValue("title", "name") ?: "Redcode $versionName"
        val releaseNotes = obj.stringValue("releaseNotes", "release_notes", "notes", "changelog", "body").orEmpty()
        val sizeBytes = obj.longValue("assetSizeBytes", "sizeBytes", "size_bytes", "size") ?: 0L
        val sha256 = obj.stringValue("sha256", "apkSha256", "apk_sha256", "checksum").orEmpty()
        val signingCertSha256 = obj.stringValue("signingCertSha256", "signing_cert_sha256", "certSha256").orEmpty()
        val mandatory = obj.booleanValue("mandatory", "force", "required") ?: false
        val minSupported = obj.longValue("minSupportedVersionCode", "min_supported_version_code", "minVersionCode")
        val pkg = obj.stringValue("packageName", "package_name", "applicationId", "application_id")
        val publishedAt = obj.stringValue("publishedAt", "published_at").orEmpty()
        val prerelease = obj.booleanValue("prerelease", "isPrerelease") ?: false
        val deltaUrl = obj.stringValue("deltaUrl", "delta_url").orEmpty()
        val deltaBaseSha256 = obj.stringValue("deltaBaseSha256", "delta_base_sha256").orEmpty()
        val deltaSizeBytes = obj.longValue("deltaSizeBytes", "delta_size_bytes") ?: 0L
        val deltaSha256 = obj.stringValue("deltaSha256", "delta_sha256").orEmpty()
        return UpdateReleaseMetadata(
            versionName = versionName,
            versionCode = versionCode,
            tagName = tagName,
            title = title,
            releaseNotes = releaseNotes.trim(),
            apkUrl = apkUrl.trim(),
            assetSizeBytes = sizeBytes,
            sha256 = sha256.trim().lowercase(),
            signingCertSha256 = signingCertSha256.trim().lowercase(),
            mandatory = mandatory,
            minSupportedVersionCode = minSupported,
            packageName = pkg,
            publishedAt = publishedAt,
            isPrerelease = prerelease,
            source = source,
            deltaUrl = deltaUrl.trim(),
            deltaBaseSha256 = deltaBaseSha256.trim().lowercase(),
            deltaSizeBytes = deltaSizeBytes,
            deltaSha256 = deltaSha256.trim().lowercase(),
        )
    }

    private suspend fun parseGitHubReleases(
        payload: String,
        current: AppVersionInfo,
        includePrereleases: Boolean,
    ): List<UpdateReleaseMetadata> {
        val root = json.parseToJsonElement(payload)
        val array = when (root) {
            is JsonArray -> root
            is JsonObject -> JsonArray(listOf(root))
            else -> return emptyList()
        }

        val results = mutableListOf<UpdateReleaseMetadata>()
        for (item in array) {
            val obj = item as? JsonObject ?: continue
            if (obj.booleanValue("draft") == true) continue
            val isPrerelease = obj.booleanValue("prerelease") == true
            if (isPrerelease && !includePrereleases) continue

            val assets = (obj["assets"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
            val manifestAsset = assets.firstOrNull { asset ->
                val name = asset.stringValue("name").orEmpty().lowercase()
                name == "redcode-update.json" || name == "update.json" || name == "version.json"
            }

            if (manifestAsset != null) {
                val manifestDownloadUrl = manifestAsset.stringValue("browser_download_url")
                if (!manifestDownloadUrl.isNullOrBlank() && isSafeDownloadUrl(manifestDownloadUrl)) {
                    val manifestEntries = runCatching {
                        val jsonText = fetchTextWithRetry(manifestDownloadUrl)
                        parseManifestPayload(jsonText, current.packageName)
                    }.getOrNull()
                    if (!manifestEntries.isNullOrEmpty()) {
                        results += manifestEntries.map { entry ->
                            if (entry.publishedAt.isBlank()) entry.copy(publishedAt = obj.stringValue("published_at").orEmpty()) else entry
                        }
                        continue
                    }
                }
            }

            val apkAsset = pickApkAsset(assets, isDebugApp = current.packageName.endsWith(".debug")) ?: continue
            val apkUrl = apkAsset.stringValue("browser_download_url") ?: continue
            val assetSize = apkAsset.longValue("size") ?: 0L
            val tagName = obj.stringValue("tag_name").orEmpty()
            val releaseName = obj.stringValue("name").orEmpty()
            val body = obj.stringValue("body").orEmpty()
            val publishedAt = obj.stringValue("published_at").orEmpty()

            val parsedVersionName = extractVersionName(tagName, releaseName, body) ?: continue
            val parsedVersionCode = extractVersionCode(body)
            var parsedSha256 = extractSha256(body)
            if (parsedSha256.isEmpty()) {
                val shaAsset = assets.firstOrNull { asset ->
                    val name = asset.stringValue("name").orEmpty().lowercase()
                    name.endsWith(".sha256") || name == "sha256sums"
                }
                val shaUrl = shaAsset?.stringValue("browser_download_url")
                if (!shaUrl.isNullOrBlank() && isSafeDownloadUrl(shaUrl)) {
                    parsedSha256 = runCatching {
                        extractFirstHexSha256(fetchTextWithRetry(shaUrl))
                    }.getOrDefault("")
                }
            }

            val mandatory = extractMandatory(body)
            val minSupportedCode = extractMinSupportedVersionCode(body)
            val signingCertSha = extractSigningCertSha256(body)
            val cleanNotes = cleanReleaseNotes(body)

            results += UpdateReleaseMetadata(
                versionName = parsedVersionName,
                versionCode = parsedVersionCode,
                tagName = tagName,
                title = releaseName.ifBlank { "Redcode $parsedVersionName" },
                releaseNotes = cleanNotes,
                apkUrl = apkUrl,
                assetSizeBytes = assetSize,
                sha256 = parsedSha256,
                signingCertSha256 = signingCertSha,
                mandatory = mandatory,
                minSupportedVersionCode = minSupportedCode,
                packageName = null,
                publishedAt = publishedAt,
                isPrerelease = isPrerelease,
                source = "github",
            )
        }
        return results
    }

    private fun pickApkAsset(assets: List<JsonObject>, isDebugApp: Boolean): JsonObject? {
        val apks = assets.filter { asset ->
            asset.stringValue("name").orEmpty().endsWith(".apk", ignoreCase = true)
        }
        if (apks.isEmpty()) return null
        val preferred = if (isDebugApp) {
            apks.firstOrNull { it.stringValue("name").orEmpty().contains("debug", ignoreCase = true) }
                ?: apks.firstOrNull { it.stringValue("name").orEmpty().equals("redcode-android.apk", ignoreCase = true) }
        } else {
            apks.firstOrNull { !it.stringValue("name").orEmpty().contains("debug", ignoreCase = true) }
        }
        return preferred ?: apks.first()
    }

    private fun validateUrl(url: String) {
        if (!isSafeDownloadUrl(url)) {
            throw IOException("Insecure update URL rejected: HTTPS is required")
        }
    }

    internal fun isSafeDownloadUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.startsWith("https://", ignoreCase = true)) return true
        return allowInsecureHttpForTests && trimmed.startsWith("http://", ignoreCase = true)
    }

    private suspend fun fetchTextWithRetry(url: String, accept: String = "application/json"): String {
        var lastError: Throwable? = null
        val delaysMs = longArrayOf(0L, 600L, 1_400L)
        for (attempt in delaysMs.indices) {
            if (delaysMs[attempt] > 0L) delay(delaysMs[attempt])
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", accept)
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val code = response.code
                        if (code in 500..599 && attempt < delaysMs.lastIndex) {
                            lastError = IOException("HTTP $code")
                            return@use
                        }
                        throw IOException("Update server returned HTTP $code")
                    }
                    return response.body.string()
                }
            } catch (error: IOException) {
                lastError = error
                if (attempt == delaysMs.lastIndex) break
                AppLog.network.info { "update check retry ${attempt + 1}: ${error.javaClass.simpleName}" }
            }
        }
        throw lastError ?: IOException("Unable to reach update server")
    }

    private fun extractVersionName(tagName: String, releaseName: String, body: String): String? {
        BODY_VERSION_REGEX.find(body)?.groupValues?.getOrNull(1)?.let {
            return AppVersionComparator.normalizeVersionLabel(it)
        }
        if (tagName.isNotBlank() && tagName != "dev-latest" && tagName != "latest") {
            return AppVersionComparator.normalizeVersionLabel(tagName)
        }
        val titleAfterDot = releaseName.substringAfter("·", "").trim()
        if (titleAfterDot.isNotEmpty()) return titleAfterDot
        return releaseName.takeIf { it.isNotBlank() }?.let(AppVersionComparator::normalizeVersionLabel)
    }

    private fun extractVersionCode(body: String): Long {
        BODY_CODE_REGEX.find(body)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { return it }
        HEADER_CODE_REGEX.find(body)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { return it }
        return 0L
    }

    private fun extractSha256(body: String): String =
        SHA256_HEADER_REGEX.find(body)?.groupValues?.getOrNull(1)?.lowercase().orEmpty()

    private fun extractSigningCertSha256(body: String): String =
        CERT_SHA256_HEADER_REGEX.find(body)?.groupValues?.getOrNull(1)?.lowercase().orEmpty()

    private fun extractMandatory(body: String): Boolean {
        if (body.contains("[mandatory]", ignoreCase = true)) return true
        return MANDATORY_HEADER_REGEX.find(body)?.groupValues?.getOrNull(1)?.equals("true", ignoreCase = true) == true
    }

    private fun extractMinSupportedVersionCode(body: String): Long? =
        MIN_VERSION_CODE_REGEX.find(body)?.groupValues?.getOrNull(1)?.toLongOrNull()

    private fun extractFirstHexSha256(text: String): String =
        Regex("\\b([a-fA-F0-9]{64})\\b").find(text)?.groupValues?.getOrNull(1)?.lowercase().orEmpty()

    private fun cleanReleaseNotes(body: String): String {
        return body.lines()
            .filterNot { line ->
                val trimmed = line.trim()
                trimmed.startsWith("SHA256:", ignoreCase = true) ||
                    trimmed.startsWith("Version-Code:", ignoreCase = true) ||
                    trimmed.startsWith("Min-Version-Code:", ignoreCase = true) ||
                    trimmed.startsWith("Mandatory:", ignoreCase = true) ||
                    trimmed.startsWith("Signing-Cert-SHA256:", ignoreCase = true)
            }
            .joinToString("\n")
            .trim()
    }

    private fun JsonObject.stringValue(vararg keys: String): String? {
        for (k in keys) {
            val v = (this[k] as? JsonElement)?.jsonPrimitive?.contentOrNull?.trim()
            if (!v.isNullOrEmpty() && v != "null") return v
        }
        return null
    }

    private fun JsonObject.longValue(vararg keys: String): Long? {
        for (k in keys) {
            val primitive = this[k]?.jsonPrimitive ?: continue
            primitive.longOrNull?.let { return it }
            primitive.contentOrNull?.toLongOrNull()?.let { return it }
        }
        return null
    }

    private fun JsonObject.booleanValue(vararg keys: String): Boolean? {
        for (k in keys) {
            val primitive = this[k]?.jsonPrimitive ?: continue
            primitive.booleanOrNull?.let { return it }
        }
        return null
    }

    companion object {
        const val DEFAULT_GITHUB_RELEASES_URL = "https://api.github.com/repos/red-code-cli/Redcode-Agent/releases?per_page=15"
        private const val USER_AGENT = "Redcode-Android-Updater"

        private val BODY_VERSION_REGEX = Regex("""(?i)\bversion\s+([0-9]+\.[0-9]+(?:\.[0-9]+)?(?:-[A-Za-z0-9._-]+)?)""")
        private val BODY_CODE_REGEX = Regex("""(?i)\bcode\s+(\d+)\b""")
        private val HEADER_CODE_REGEX = Regex("""(?im)^Version-Code:\s*(\d+)\s*$""")
        private val MIN_VERSION_CODE_REGEX = Regex("""(?im)^Min-Version-Code:\s*(\d+)\s*$""")
        private val SHA256_HEADER_REGEX = Regex("""(?im)^SHA256:\s*([a-fA-F0-9]{64})\s*$""")
        private val CERT_SHA256_HEADER_REGEX = Regex("""(?im)^Signing-Cert-SHA256:\s*([a-fA-F0-9]{64})\s*$""")
        private val MANDATORY_HEADER_REGEX = Regex("""(?im)^Mandatory:\s*(true|false)\s*$""")

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
