package ai.opencode.app.update

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.core.sharing.SharedStore
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.io.File

class LiveUpdateManager(
    private val contextProvider: () -> Context = { dependency(AppContext) },
    private val storeProvider: () -> SharedStore = { dependency(SharedStore) },
    private val checker: UpdateVersionChecker = UpdateVersionChecker(),
    updatesDirProvider: (() -> File)? = null,
    downloaderOverride: UpdateDownloader? = null,
    verifierOverride: UpdateVerifier? = null,
    installerOverride: UpdateInstaller? = null,
    private val installedInfoProvider: (() -> AppVersionInfo)? = null,
    private val connectivityMonitorEnabled: Boolean = true,
    private val nowMillisProvider: () -> Long = { System.currentTimeMillis() },
) : UpdateClient {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val checkMutex = Mutex()
    private val installMutex = Mutex()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val resolvedUpdatesDirProvider: () -> File = updatesDirProvider ?: {
        File(contextProvider().filesDir, UPDATES_DIR_NAME)
    }

    private val downloader: UpdateDownloader = downloaderOverride ?: UpdateDownloader(
        updatesDirProvider = resolvedUpdatesDirProvider,
    )

    private val verifier: UpdateVerifier = verifierOverride ?: UpdateVerifier(
        contextProvider = contextProvider,
    )

    private val installer: UpdateInstaller = installerOverride ?: UpdateInstaller(
        platform = AndroidUpdateInstallPlatform(contextProvider),
    )

    private val _state = MutableStateFlow(UpdateState())
    override val state: StateFlow<UpdateState> = _state.asStateFlow()

    @Volatile
    private var hasInitializedLaunch = false

    @Volatile
    private var hasCheckedOnlineThisProcess = false

    @Volatile
    private var lastProcessCheckAtMs = 0L

    @Volatile
    private var pendingOfflineRetry = false

    @Volatile
    private var dismissedVersionKeyThisSession: String? = null

    @Volatile
    private var pendingInstallAfterPermission = false

    @Volatile
    private var lastInstallApkFile: File? = null

    @Volatile
    private var activeCheckJob: Job? = null

    @Volatile
    private var activeUpdateJob: Job? = null

    @Volatile
    private var connectivityRegistered = false

    private val sharedStore: SharedStore
        get() = storeProvider()

    private fun currentInstalledInfo(): AppVersionInfo =
        installedInfoProvider?.invoke() ?: verifier.readInstalledAppInfo()

    override fun verifyPostUpdateCleanup() {
        runCatching {
            val installed = currentInstalledInfo()
            _state.update {
                it.copy(
                    currentVersionName = installed.versionName,
                    currentVersionCode = installed.versionCode,
                )
            }

            val pending = loadPersistedRelease()
            if (pending != null) {
                val stillAvailable = AppVersionComparator.isUpdateAvailable(
                    currentPackageName = installed.packageName,
                    currentVersionName = installed.versionName,
                    currentVersionCode = installed.versionCode,
                    candidate = pending,
                )
                if (!stillAvailable) {
                    clearPersistedRelease()
                    clearCachedApkRef()
                    downloader.cleanupObsoleteFiles(keepCacheKey = null)
                    AppLog.app.notice { "verified app update to ${installed.versionName} (${installed.versionCode}); cleaned update cache" }
                } else {
                    downloader.cleanupObsoleteFiles(keepCacheKey = pending.cacheKey)
                }
            }
        }.onFailure { error ->
            AppLog.app.error { "post-update verification failed: ${error.javaClass.simpleName}" }
        }
    }

    override fun checkOnAppLaunch() {
        verifyPostUpdateCleanup()
        ensureConnectivityCallback()

        val installed = runCatching { currentInstalledInfo() }.getOrNull()
        val pending = loadPersistedRelease()
        val pendingStillValid = pending != null && installed != null && AppVersionComparator.isUpdateAvailable(
            currentPackageName = installed.packageName,
            currentVersionName = installed.versionName,
            currentVersionCode = installed.versionCode,
            candidate = pending,
        )

        if (!hasInitializedLaunch) {
            hasInitializedLaunch = true
            dismissedVersionKeyThisSession = null
            if (pendingStillValid && pending != null) {
                val existingApk = cachedVerifiedPathIfPresent(pending)
                _state.update {
                    it.copy(
                        currentVersionName = installed.versionName,
                        currentVersionCode = installed.versionCode,
                        availableRelease = pending,
                        phase = if (existingApk != null) UpdatePhase.ReadyToInstall else UpdatePhase.Available,
                        downloadedApkPath = existingApk,
                        isDialogVisible = true,
                        errorMessage = null,
                    )
                }
            }
        } else if (pendingStillValid && pending != null && !_state.value.isDialogVisible) {
            val alreadyDismissedSame = dismissedVersionKeyThisSession == pending.cacheKey &&
                !pending.isMandatoryFor(installed.versionCode)
            if (!alreadyDismissedSame && activeUpdateJob?.isActive != true) {
                val existingApk = cachedVerifiedPathIfPresent(pending)
                _state.update {
                    it.copy(
                        availableRelease = pending,
                        phase = if (existingApk != null) UpdatePhase.ReadyToInstall else UpdatePhase.Available,
                        downloadedApkPath = existingApk,
                        isDialogVisible = true,
                    )
                }
            }
        }

        val now = nowMillisProvider()
        val elapsed = now - lastProcessCheckAtMs
        val shouldCheckOnline = !hasCheckedOnlineThisProcess ||
            pendingOfflineRetry ||
            elapsed >= FOREGROUND_CHECK_COOLDOWN_MS

        if (!shouldCheckOnline) return
        if (activeCheckJob?.isActive == true || activeUpdateJob?.isActive == true) return

        activeCheckJob = scope.launch {
            checkForUpdates(force = !hasCheckedOnlineThisProcess)
        }
    }

    override suspend fun checkForUpdates(force: Boolean): Result<UpdateReleaseMetadata?> = checkMutex.withLock {
        val now = nowMillisProvider()
        if (!force && hasCheckedOnlineThisProcess && !pendingOfflineRetry && now - lastProcessCheckAtMs < FOREGROUND_CHECK_COOLDOWN_MS) {
            return@withLock Result.success(_state.value.availableRelease)
        }

        val installed = runCatching { currentInstalledInfo() }
            .getOrElse { error -> return@withLock Result.failure(error) }

        val customUrl = runCatching {
            sharedStore.reference(UpdateKeys.customManifestUrl).value
        }.getOrDefault("")

        val hadOngoingTransfer = _state.value.phase == UpdatePhase.Downloading ||
            _state.value.phase == UpdatePhase.Verifying ||
            _state.value.phase == UpdatePhase.Installing
        if (!hadOngoingTransfer) {
            _state.update {
                it.copy(
                    currentVersionName = installed.versionName,
                    currentVersionCode = installed.versionCode,
                    phase = if (it.availableRelease != null) it.phase else UpdatePhase.Checking,
                )
            }
        }

        val result = checker.fetchLatestUpdate(
            current = installed,
            customManifestUrl = customUrl,
        )

        result.onSuccess { remote ->
            hasCheckedOnlineThisProcess = true
            lastProcessCheckAtMs = nowMillisProvider()
            pendingOfflineRetry = false
            runCatching { sharedStore.reference(UpdateKeys.lastCheckedAtMillis).set(lastProcessCheckAtMs) }

            if (remote == null) {
                clearPersistedRelease()
                clearCachedApkRef()
                downloader.cleanupObsoleteFiles(keepCacheKey = null)
                if (!hadOngoingTransfer) {
                    _state.update {
                        it.copy(
                            phase = UpdatePhase.Idle,
                            availableRelease = null,
                            isDialogVisible = false,
                            downloadedBytes = 0L,
                            totalBytes = 0L,
                            progress = null,
                            downloadedApkPath = null,
                            errorMessage = null,
                            lastCheckedAtMillis = lastProcessCheckAtMs,
                        )
                    }
                }
                return@onSuccess
            }

            persistRelease(remote)
            val mandatory = remote.isMandatoryFor(installed.versionCode)
            val dismissedSameVersion = dismissedVersionKeyThisSession == remote.cacheKey && !mandatory
            val existingApk = cachedVerifiedPathIfPresent(remote)

            val baseApk = resolveInstalledBaseApk()
            val effectiveTotalBytes = resolveEffectiveDownloadBytes(remote, baseApk)

            if (!hadOngoingTransfer) {
                _state.update { currentState ->
                    val sameReleaseInProgress = currentState.availableRelease?.cacheKey == remote.cacheKey
                    currentState.copy(
                        currentVersionName = installed.versionName,
                        currentVersionCode = installed.versionCode,
                        availableRelease = remote,
                        phase = when {
                            sameReleaseInProgress && currentState.phase == UpdatePhase.PermissionRequired -> UpdatePhase.PermissionRequired
                            existingApk != null -> UpdatePhase.ReadyToInstall
                            else -> UpdatePhase.Available
                        },
                        downloadedApkPath = existingApk,
                        totalBytes = if (effectiveTotalBytes > 0L) effectiveTotalBytes else currentState.totalBytes,
                        isDialogVisible = force || !dismissedSameVersion || currentState.isDialogVisible,
                        errorMessage = null,
                        lastCheckedAtMillis = lastProcessCheckAtMs,
                    )
                }
            }
        }.onFailure { error ->
            pendingOfflineRetry = true
            AppLog.network.info { "update check skipped offline or unreachable: ${error.javaClass.simpleName}" }
            if (!hadOngoingTransfer) {
                _state.update { currentState ->
                    currentState.copy(
                        phase = if (currentState.availableRelease != null) currentState.phase else UpdatePhase.Idle,
                    )
                }
            }
        }

        return@withLock result
    }

    override fun startUpdate() {
        val release = _state.value.availableRelease ?: return
        if (activeUpdateJob?.isActive == true) return

        activeUpdateJob = scope.launch {
            installMutex.withLock {
                performDownloadVerifyAndInstall(release)
            }
        }
    }

    private suspend fun performDownloadVerifyAndInstall(release: UpdateReleaseMetadata) {
        val installed = runCatching { currentInstalledInfo() }
            .getOrElse { error ->
                failUpdate(error.message ?: "Unable to read installed app information.")
                return
            }

        val existingPath = cachedVerifiedPathIfPresent(release)
        val baseApk = resolveInstalledBaseApk()
        val initialExpectedBytes = resolveEffectiveDownloadBytes(release, baseApk)
        val apkFile = if (existingPath != null) {
            File(existingPath)
        } else {
            _state.update {
                it.copy(
                    phase = UpdatePhase.Downloading,
                    isDialogVisible = true,
                    errorMessage = null,
                    downloadedBytes = 0L,
                    totalBytes = initialExpectedBytes,
                    progress = 0f,
                )
            }

            val downloadResult = try {
                downloader.download(release, baseApkFile = baseApk) { prog ->
                    _state.update { st ->
                        st.copy(
                            phase = UpdatePhase.Downloading,
                            downloadedBytes = prog.bytesDownloaded,
                            totalBytes = if (prog.totalBytes > 0L) prog.totalBytes else initialExpectedBytes,
                            progress = prog.fraction,
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                _state.update { st ->
                    st.copy(
                        phase = UpdatePhase.Available,
                        progress = null,
                        errorMessage = null,
                    )
                }
                throw cancelled
            }

            downloadResult.getOrElse { error ->
                failUpdate(error.message ?: "Unable to download update. Check your connection and retry.")
                return
            }
        }

        _state.update {
            it.copy(
                phase = UpdatePhase.Verifying,
                progress = null,
                errorMessage = null,
            )
        }

        val verified = verifier.verify(apkFile, release, installed).getOrElse { error ->
            AppLog.app.error { "update verification failed: ${error.javaClass.simpleName}: ${error.message}" }
            clearCachedApkRef()
            failUpdate(UpdateInstaller.FRIENDLY_INSTALL_ERROR)
            return
        }

        saveCachedApkRef(verified.apkFile.absolutePath, release.cacheKey)
        _state.update {
            it.copy(
                downloadedApkPath = verified.apkFile.absolutePath,
                downloadedBytes = verified.apkFile.length(),
                totalBytes = verified.apkFile.length(),
                progress = 1f,
            )
        }

        triggerInstall(verified.apkFile, release)
    }

    private suspend fun triggerInstall(apkFile: File, release: UpdateReleaseMetadata) {
        if (!installer.hasPermission()) {
            pendingInstallAfterPermission = true
            _state.update {
                it.copy(
                    phase = UpdatePhase.PermissionRequired,
                    isDialogVisible = true,
                    errorMessage = null,
                )
            }
            return
        }

        pendingInstallAfterPermission = false
        lastInstallApkFile = apkFile
        _state.update {
            it.copy(
                phase = UpdatePhase.Installing,
                isDialogVisible = true,
                errorMessage = null,
            )
        }

        installer.install(apkFile, release).onFailure { error ->
            AppLog.app.error { "installer start failed: ${error.javaClass.simpleName}: ${error.message}" }
            if (installer.openSystemInstallerFallback(apkFile)) {
                _state.update {
                    it.copy(
                        phase = UpdatePhase.ReadyToInstall,
                        isDialogVisible = false,
                        errorMessage = null,
                    )
                }
            } else {
                failUpdate(UpdateInstaller.FRIENDLY_INSTALL_ERROR)
            }
        }
    }

    override fun requestInstallPermissionSettings() {
        pendingInstallAfterPermission = true
        val opened = installer.openPermissionSettings()
        if (!opened) {
            pendingInstallAfterPermission = false
            failUpdate("Could not open Android install permission settings.")
        }
    }

    override fun onHostResumed(canInstallPackages: Boolean) {
        if (!pendingInstallAfterPermission || !canInstallPackages) return
        val release = _state.value.availableRelease ?: return
        val apkPath = _state.value.downloadedApkPath ?: cachedVerifiedPathIfPresent(release) ?: return
        val file = File(apkPath)
        if (!file.exists()) {
            pendingInstallAfterPermission = false
            startUpdate()
            return
        }
        pendingInstallAfterPermission = false
        if (activeUpdateJob?.isActive == true) return
        activeUpdateJob = scope.launch {
            installMutex.withLock {
                triggerInstall(file, release)
            }
        }
    }

    override fun dismissForLater() {
        val current = _state.value
        if (current.isMandatory) return
        dismissedVersionKeyThisSession = current.availableRelease?.cacheKey
        pendingInstallAfterPermission = false
        activeUpdateJob?.cancel()
        activeUpdateJob = null
        _state.update {
            it.copy(
                isDialogVisible = false,
                phase = if (it.downloadedApkPath != null) UpdatePhase.ReadyToInstall else UpdatePhase.Available,
                progress = null,
                errorMessage = null,
            )
        }
    }

    override fun cancelDownload() {
        val current = _state.value
        activeUpdateJob?.cancel()
        activeUpdateJob = null
        pendingInstallAfterPermission = false
        _state.update {
            it.copy(
                phase = if (current.downloadedApkPath != null) UpdatePhase.ReadyToInstall else UpdatePhase.Available,
                progress = null,
                errorMessage = null,
            )
        }
    }

    override fun retry() {
        startUpdate()
    }

    override fun handleInstallStatus(status: Int, statusMessage: String?, confirmIntent: Intent?) {
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (confirmIntent != null) {
                    installer.launchConfirmation(confirmIntent)
                } else {
                    failUpdate("Android installer confirmation could not be opened.")
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                clearPersistedRelease()
                clearCachedApkRef()
                downloader.cleanupObsoleteFiles(keepCacheKey = null)
                _state.update {
                    it.copy(
                        phase = UpdatePhase.Idle,
                        availableRelease = null,
                        isDialogVisible = false,
                        downloadedApkPath = null,
                        errorMessage = null,
                    )
                }
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                _state.update {
                    it.copy(
                        phase = if (it.downloadedApkPath != null) UpdatePhase.ReadyToInstall else UpdatePhase.Available,
                        isDialogVisible = true,
                        errorMessage = null,
                        progress = null,
                    )
                }
            }
            else -> {
                val apkFallback = lastInstallApkFile?.takeIf { it.exists() }
                val shouldTrySystemInstaller = status == PackageInstaller.STATUS_FAILURE ||
                    status == PackageInstaller.STATUS_FAILURE_BLOCKED ||
                    status == PackageInstaller.STATUS_FAILURE_INVALID
                if (shouldTrySystemInstaller && apkFallback != null && installer.openSystemInstallerFallback(apkFallback)) {
                    _state.update {
                        it.copy(
                            phase = UpdatePhase.ReadyToInstall,
                            isDialogVisible = false,
                            errorMessage = null,
                            progress = null,
                        )
                    }
                } else {
                    val message = UpdateInstaller.describeFailure(status, statusMessage)
                    failUpdate(message)
                }
            }
        }
    }

    private fun failUpdate(message: String) {
        _state.update {
            it.copy(
                phase = UpdatePhase.Failed,
                isDialogVisible = true,
                errorMessage = message,
                progress = null,
            )
        }
    }

    private fun loadPersistedRelease(): UpdateReleaseMetadata? = runCatching {
        val raw = sharedStore.reference(UpdateKeys.pendingReleaseJson).value
        if (raw.isBlank()) null else json.decodeFromString(UpdateReleaseMetadata.serializer(), raw)
    }.getOrNull()

    private fun persistRelease(release: UpdateReleaseMetadata) {
        runCatching {
            val raw = json.encodeToString(UpdateReleaseMetadata.serializer(), release)
            sharedStore.reference(UpdateKeys.pendingReleaseJson).set(raw)
        }
    }

    private fun clearPersistedRelease() {
        runCatching {
            sharedStore.reference(UpdateKeys.pendingReleaseJson).set("")
        }
    }

    private fun saveCachedApkRef(path: String, cacheKey: String) {
        runCatching {
            sharedStore.reference(UpdateKeys.downloadedApkPath).set(path)
            sharedStore.reference(UpdateKeys.downloadedApkCacheKey).set(cacheKey)
        }
    }

    private fun clearCachedApkRef() {
        runCatching {
            sharedStore.reference(UpdateKeys.downloadedApkPath).set("")
            sharedStore.reference(UpdateKeys.downloadedApkCacheKey).set("")
        }
    }

    private fun cachedVerifiedPathIfPresent(release: UpdateReleaseMetadata): String? = runCatching {
        val savedKey = sharedStore.reference(UpdateKeys.downloadedApkCacheKey).value
        val savedPath = sharedStore.reference(UpdateKeys.downloadedApkPath).value
        val candidate = when {
            savedKey == release.cacheKey && savedPath.isNotBlank() -> File(savedPath)
            else -> downloader.targetApkFile(release)
        }
        if (candidate.exists() && candidate.isFile && candidate.length() > 64L) {
            if (release.assetSizeBytes > 0L && candidate.length() != release.assetSizeBytes) return@runCatching null
            candidate.absolutePath
        } else {
            null
        }
    }.getOrNull()

    private fun ensureConnectivityCallback() {
        if (!connectivityMonitorEnabled || connectivityRegistered) return
        connectivityRegistered = true
        runCatching {
            val cm = contextProvider().getSystemService(ConnectivityManager::class.java) ?: return
            cm.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val caps = cm.getNetworkCapabilities(network)
                        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != false
                        if (validated && pendingOfflineRetry && activeCheckJob?.isActive != true && activeUpdateJob?.isActive != true) {
                            activeCheckJob = scope.launch {
                                checkForUpdates(force = true)
                            }
                        }
                    }
                },
            )
        }
    }

    @Volatile
    private var cachedBaseApkKey: String? = null
    @Volatile
    private var cachedBaseApkSha256: String? = null

    private fun resolveInstalledBaseApk(): File? = runCatching {
        contextProvider().applicationInfo?.sourceDir
            ?.let(::File)
            ?.takeIf { it.isFile && it.canRead() }
    }.getOrNull()

    private fun resolveEffectiveDownloadBytes(release: UpdateReleaseMetadata, baseApk: File?): Long {
        if (baseApk == null || release.deltaUrl.isBlank() || release.deltaBaseSha256.isBlank() || release.deltaSizeBytes <= 0L) {
            return release.assetSizeBytes
        }
        val key = "${baseApk.absolutePath}:${baseApk.length()}:${baseApk.lastModified()}"
        val baseSha = if (cachedBaseApkKey == key) {
            cachedBaseApkSha256
        } else {
            runCatching { UpdateVerifier.computeSha256(baseApk).lowercase() }.getOrNull()?.also { digest ->
                cachedBaseApkKey = key
                cachedBaseApkSha256 = digest
            }
        }
        return release.effectiveDownloadSizeBytes(baseSha)
    }

    companion object {
        private const val UPDATES_DIR_NAME = "redcode-updates"
        private const val FOREGROUND_CHECK_COOLDOWN_MS = 60_000L
    }
}
