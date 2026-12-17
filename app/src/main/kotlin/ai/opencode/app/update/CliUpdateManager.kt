package ai.opencode.app.update

import ai.opencode.app.runtime.LocalRuntimeClient
import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.feature.settings.AppVersion
import ai.opencode.feature.settings.UnifiedUpdateClient
import ai.opencode.feature.settings.UnifiedUpdateState
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class LiveUnifiedUpdateManager(
    private val contextProvider: () -> Context = { dependency(AppContext) },
    private val appUpdateClientProvider: () -> UpdateClient = { dependency(UpdateClient) },
    private val localRuntimeProvider: () -> LocalRuntimeClient = { dependency(LocalRuntimeClient) },
    private val cliLatestReleaseUrl: String = CLI_LATEST_RELEASE_URL,
) : UnifiedUpdateClient {

    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val _state = MutableStateFlow(UnifiedUpdateState())
    override val state: StateFlow<UnifiedUpdateState> = _state.asStateFlow()

    override fun refreshVersions() {
        val cliVer = runCatching { localRuntimeProvider().installedCliVersion() }.getOrDefault("")
        _state.update {
            it.copy(
                appVersionLabel = AppVersion.current.label,
                cliInstalledVersion = cliVer,
            )
        }
    }

    override suspend fun checkAndUpdateAll() = mutex.withLock {
        val runtime = localRuntimeProvider()
        val appUpdater = appUpdateClientProvider()
        val installedCli = runCatching { runtime.installedCliVersion() }.getOrDefault("")

        _state.update {
            it.copy(
                isChecking = true,
                isUpdatingCli = false,
                appVersionLabel = AppVersion.current.label,
                cliInstalledVersion = installedCli,
                statusMessage = "Checking for updates…",
                errorMessage = null,
            )
        }

        coroutineScope {
            val appDeferred = async {
                runCatching { appUpdater.checkForUpdates(force = true).getOrNull() }.getOrNull()
            }
            val cliDeferred = async(Dispatchers.IO) {
                runCatching { fetchLatestCliRelease() }
            }

            val appRelease = appDeferred.await()
            val cliReleaseResult = cliDeferred.await()
            val cliRelease = cliReleaseResult.getOrNull()
            val needsRedcodeMigration = !runtime.isRedcodeCliInstalled()
            val cliNeedsUpdate = cliRelease != null && (needsRedcodeMigration || isRemoteCliNewer(cliRelease.version, installedCli))

            var cliUpdatedTo: String? = null
            var cliError: String? = cliReleaseResult.exceptionOrNull()?.let { "Unable to check for updates. Please try again." }

            if (cliNeedsUpdate && cliRelease != null && runtime.hasInstalledRuntimeOnDisk()) {
                _state.update {
                    it.copy(
                        isUpdatingCli = true,
                        cliLatestVersion = cliRelease.version,
                        cliUpdateAvailable = true,
                        statusMessage = "Updating runtime…",
                    )
                }
                val installOutcome = downloadVerifyAndInstallCli(runtime, cliRelease)
                installOutcome.onSuccess {
                    cliUpdatedTo = cliRelease.version
                }.onFailure { err ->
                    cliError = "Unable to apply update. Please try again."
                    AppLog.app.error { "CLI update failed: ${err.javaClass.simpleName}: ${err.message}" }
                }
            }

            val updatedCliVer = cliUpdatedTo ?: installedCli
            val summary = when {
                appRelease != null -> "Update available"
                cliUpdatedTo != null -> "Redcode $cliUpdatedTo updated"
                cliError != null -> null
                else -> "Redcode ($updatedCliVer) up to date"
            }

            _state.update {
                it.copy(
                    isChecking = false,
                    isUpdatingCli = false,
                    cliInstalledVersion = updatedCliVer,
                    cliLatestVersion = cliRelease?.version ?: updatedCliVer,
                    appUpdateAvailable = appRelease != null,
                    cliUpdateAvailable = cliNeedsUpdate && cliUpdatedTo == null,
                    appReleaseTitle = if (appRelease != null) "Update available" else null,
                    statusMessage = summary,
                    errorMessage = if (summary == null) cliError else null,
                )
            }
        }
    }

    private data class CliRelease(
        val version: String,
        val archiveUrl: String,
        val shaUrl: String?,
    )

    private fun fetchLatestCliRelease(): CliRelease {
        val req = Request.Builder()
            .url(cliLatestReleaseUrl)
            .get()
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "Redcode-Android-Updater")
            .build()
        val raw = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("GitHub returned HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        val root = json.parseToJsonElement(raw).jsonObject
        val tagName = root["tag_name"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        if (tagName.isEmpty()) throw IllegalStateException("CLI release tag missing")
        val assets = root["assets"]?.jsonArray?.mapNotNull { it as? JsonObject }.orEmpty()
        val archiveAsset = assets.firstOrNull {
            it["name"]?.jsonPrimitive?.contentOrNull == "redcode-linux-arm64.tar.gz"
        } ?: throw IllegalStateException("ARM64 Redcode archive not found in $tagName")
        val shaAsset = assets.firstOrNull {
            it["name"]?.jsonPrimitive?.contentOrNull == "SHA256SUMS"
        }
        val archiveUrl = archiveAsset["browser_download_url"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalStateException("Redcode download URL missing")
        val shaUrl = shaAsset?.get("browser_download_url")?.jsonPrimitive?.contentOrNull
        return CliRelease(
            version = tagName,
            archiveUrl = archiveUrl,
            shaUrl = shaUrl,
        )
    }

    private suspend fun downloadVerifyAndInstallCli(
        runtime: LocalRuntimeClient,
        release: CliRelease,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val context = contextProvider()
            val stageRoot = File(context.cacheDir, "cli-update-${System.nanoTime()}").apply { mkdirs() }
            try {
                val archiveFile = File(stageRoot, "redcode-linux-arm64.tar.gz")
                downloadFile(release.archiveUrl, archiveFile)

                val shaText = release.shaUrl?.let { url ->
                    runCatching {
                        httpClient.newCall(
                            Request.Builder().url(url).header("User-Agent", "Redcode-Android-Updater").get().build(),
                        ).execute().use { resp -> if (resp.isSuccessful) resp.body?.string() else null }
                    }.getOrNull()
                }
                if (!shaText.isNullOrBlank()) {
                    val expectedHex = shaText.lineSequence()
                        .firstOrNull { it.contains("redcode-linux-arm64.tar.gz") }
                        ?.trim()
                        ?.split(Regex("\\s+"))
                        ?.firstOrNull()
                        ?.lowercase()
                    if (!expectedHex.isNullOrBlank()) {
                        val actualHex = sha256Hex(archiveFile)
                        if (actualHex != expectedHex) {
                            throw IllegalStateException("Redcode archive SHA-256 verification failed.")
                        }
                    }
                }

                val extractDir = File(stageRoot, "extracted").apply { mkdirs() }
                ai.opencode.app.runtime.TarExtractor.extractTarGz(archiveFile, extractDir)
                val binFile = File(extractDir, "redcode").takeIf { it.isFile && it.length() > 1_000_000L }
                    ?: extractDir.walkTopDown().firstOrNull { it.isFile && it.name == "redcode" && it.length() > 1_000_000L }
                    ?: throw IllegalStateException("Extracted archive does not contain a valid redcode binary.")

                runtime.installCliBinaryAndRestart(binFile, release.version).getOrThrow()
            } finally {
                runCatching { stageRoot.deleteRecursively() }
            }
        }
    }

    private fun downloadFile(url: String, outFile: File) {
        val req = Request.Builder().url(url).header("User-Agent", "Redcode-Android-Updater").get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Download failed (HTTP ${resp.code})")
            val body = resp.body ?: throw IllegalStateException("Empty download body")
            FileOutputStream(outFile).use { fos ->
                body.byteStream().copyTo(fos, bufferSize = 64 * 1024)
            }
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val CLI_LATEST_RELEASE_URL = "https://api.github.com/repos/red-code-cli/redcodecli/releases/latest"

        internal fun isRemoteCliNewer(remoteVersion: String, installedVersion: String): Boolean {
            val r = parseParts(remoteVersion)
            val l = parseParts(installedVersion)
            if (r.isEmpty()) return false
            if (l.isEmpty()) return true
            val max = maxOf(r.size, l.size)
            for (i in 0 until max) {
                val rv = r.getOrElse(i) { 0 }
                val lv = l.getOrElse(i) { 0 }
                if (rv != lv) return rv > lv
            }
            return false
        }

        private fun parseParts(raw: String): List<Int> {
            val clean = raw.trim().removePrefix("v").removePrefix("V").substringBefore("-")
            return clean.split('.').mapNotNull { it.trim().toIntOrNull() }
        }
    }
}
