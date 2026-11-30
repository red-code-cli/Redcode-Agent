package ai.opencode.app.runtime

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.core.sharing.SharedStore
import ai.opencode.server.OpenCodeServer
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process as AndroidProcess
import android.os.StatFs
import android.system.Os
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

class LiveLocalRuntimeClient(
    private val contextProvider: () -> Context = { dependency(AppContext) },
    private val storeProvider: () -> SharedStore = { dependency(SharedStore) },
    private val serverPort: Int = LOCAL_SERVER_PORT,
    private val runtimeBaseDirOverride: File? = null,
    private val nativeLibDirOverride: File? = null,
) : LocalRuntimeClient {

    override val isManagedRuntimeEnabled: Boolean = true

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operationMutex = Mutex()
    private val passwordLock = Any()
    private val installStateLock = Any()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val _state = MutableStateFlow(LocalRuntimeState())
    override val state: StateFlow<LocalRuntimeState> = _state.asStateFlow()

    @Volatile
    private var serverProcess: Process? = null

    @Volatile
    private var activeSetupJob: Deferred<Result<OpenCodeServer>>? = null

    private val setupJobLock = Any()

    private val serverBaseUrl: String
        get() = "http://$LOCAL_SERVER_HOST:$serverPort"

    private val downloadHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val probeHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    private val context: Context
        get() = contextProvider()

    private val sharedStore: SharedStore
        get() = storeProvider()

    private val filesBaseDir: File
        get() = runtimeBaseDirOverride ?: context.filesDir

    private val runtimeRootDir: File
        get() = File(filesBaseDir, "ubuntu-rootfs")

    private val runtimeMetaDir: File
        get() = File(filesBaseDir, "redcode-runtime").apply { mkdirs() }

    private val downloadsDir: File
        get() = File(runtimeMetaDir, "downloads").apply { mkdirs() }

    private val installStateFile: File
        get() = File(runtimeMetaDir, "install-state.json")

    private val prootTmpDir: File
        get() = runtimeBaseDirOverride?.let { File(it, "proot-tmp") } ?: File(context.cacheDir, "proot-tmp")

    private val rootfsMarkerFile: File
        get() = File(runtimeRootDir, ".rootfs-extracted.ok")

    private val packagesMarkerFile: File
        get() = File(runtimeRootDir, ".ubuntu-packages.ok")

    private val readyMarkerFile: File
        get() = File(runtimeRootDir, ".redcode-runtime-v1.ready")

    private val opencodeBinaryFile: File
        get() = File(runtimeRootDir, "usr/local/bin/opencode")

    private val pidFile: File
        get() = File(runtimeRootDir, "tmp/redcode-server.pid")

    override fun isSetupComplete(): Boolean {
        val state = readInstallState()
        val setupFlag = isSetupFlagSet() || CORE_INSTALL_STEPS.all { it in state.completedSteps }
        return setupFlag && hasInstalledRuntimeOnDisk()
    }

    override fun hasInstalledRuntimeOnDisk(): Boolean =
        isRootfsIntact() &&
            opencodeBinaryFile.exists() &&
            (readyMarkerFile.exists() || RuntimeInstallStep.InstallOpenCode in readInstallState().completedSteps)

    override fun markPermissionsPrompted() {
        _state.update { it.copy(permissionsPrompted = true) }
    }

    override fun getOrCreateServerPassword(): String {
        synchronized(passwordLock) {
            val ref = sharedStore.reference(LocalRuntimeKeys.serverPassword)
            val existing = ref.value
            val installState = readInstallState()
            val hasConfiguredCreds = RuntimeInstallStep.ConfigureCredentials in installState.completedSteps || isSetupFlagSet()
            if (existing.isNotEmpty() && (hasConfiguredCreds || existing == LOCAL_SERVER_DEFAULT_PASSWORD)) {
                return existing
            }
            ref.set(LOCAL_SERVER_DEFAULT_PASSWORD)
            sharedStore.flush()
            AppLog.app.info { "configured permanent default local server credential" }
            return LOCAL_SERVER_DEFAULT_PASSWORD
        }
    }

    override fun buildLocalServer(): OpenCodeServer = OpenCodeServer(
        url = serverBaseUrl,
        username = LOCAL_SERVER_USERNAME,
        password = getOrCreateServerPassword(),
        name = LOCAL_SERVER_DISPLAY_NAME,
    )

    override suspend fun isServerHealthy(): Boolean = withContext(Dispatchers.IO) {
        probePort() is PortProbeResult.Healthy
    }

    internal suspend fun probePort(): PortProbeResult = withContext(Dispatchers.IO) {
        if (!isTcpPortOpen(LOCAL_SERVER_HOST, serverPort)) {
            return@withContext PortProbeResult.Free
        }
        val configuredServer = buildLocalServer()
        val withAuth = queryInfoEndpoint(configuredServer.basicAuthorization)
        when (withAuth.status) {
            in 200..299 -> PortProbeResult.Healthy(configuredServer)
            503 -> PortProbeResult.Starting(configuredServer)
            401, 403 -> {
                val withoutAuth = queryInfoEndpoint(authHeader = null)
                when (withoutAuth.status) {
                    in 200..299 -> PortProbeResult.Healthy(
                        OpenCodeServer(
                            url = serverBaseUrl,
                            username = LOCAL_SERVER_USERNAME,
                            password = "",
                            name = LOCAL_SERVER_DISPLAY_NAME,
                        ),
                    )
                    503 -> PortProbeResult.Starting(
                        OpenCodeServer(
                            url = serverBaseUrl,
                            username = LOCAL_SERVER_USERNAME,
                            password = "",
                            name = LOCAL_SERVER_DISPLAY_NAME,
                        ),
                    )
                    else -> PortProbeResult.Unauthorized
                }
            }
            null -> PortProbeResult.Busy(withAuth.errorDetail ?: "Port $serverPort did not answer health probe")
            else -> PortProbeResult.Busy("Port $serverPort returned HTTP ${withAuth.status}")
        }
    }

    override suspend fun ensureSetupAndStart(): Result<OpenCodeServer> {
        val job = synchronized(setupJobLock) {
            val current = activeSetupJob
            if (current != null && current.isActive) {
                current
            } else {
                // Run on runtime scope so backgrounding or Activity recreation never cancels an active install.
                scope.async {
                    operationMutex.withLock {
                        val wakeLock = acquireSetupWakeLock()
                        try {
                            runCatching {
                                val installState = readInstallState()
                                _state.update {
                                    it.copy(
                                        completedSteps = installState.completedSteps,
                                        currentStep = installState.currentStep,
                                        opencodeVersion = installState.opencodeVersion.ifBlank { it.opencodeVersion },
                                    )
                                }

                                if (!isSetupComplete()) {
                                    performResumableSetupLocked()
                                } else {
                                    appendLog("Ubuntu runtime and OpenCode already installed. Preserving user data.")
                                }

                                val server = startServerLocked()
                                markStepCompleted(RuntimeInstallStep.StartServer)
                                sharedStore.reference(LocalRuntimeKeys.setupComplete).set(true)
                                sharedStore.flush()
                                server
                            }.onFailure { error ->
                                val readable = error.message ?: error.javaClass.simpleName
                                AppLog.app.error { "local runtime setup/start failed: $readable" }
                                appendLog("ERROR: $readable")
                                _state.update {
                                    it.copy(
                                        phase = LocalRuntimePhase.Failed,
                                        stepTitle = "Setup interrupted",
                                        detail = readable,
                                        errorMessage = readable,
                                        serverReady = false,
                                    )
                                }
                            }
                        } finally {
                            runCatching {
                                if (wakeLock?.isHeld == true) wakeLock.release()
                            }
                        }
                    }
                }.also { created ->
                    activeSetupJob = created
                    created.invokeOnCompletion {
                        synchronized(setupJobLock) {
                            if (activeSetupJob === created) activeSetupJob = null
                        }
                    }
                }
            }
        }
        return job.await()
    }

    private fun acquireSetupWakeLock(): PowerManager.WakeLock? = runCatching {
        val pm = context.getSystemService(PowerManager::class.java) ?: return null
        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Redcode:LocalRuntimeSetup").apply {
            setReferenceCounted(false)
            acquire(15 * 60 * 1000L)
        }
    }.getOrNull()

    override suspend fun startServerIfReady(): Result<OpenCodeServer> = withContext(Dispatchers.IO) {
        operationMutex.withLock {
            runCatching {
                if (!hasInstalledRuntimeOnDisk()) {
                    throw IllegalStateException("Local Ubuntu runtime is not installed yet")
                }
                val server = startServerLocked()
                markStepCompleted(RuntimeInstallStep.StartServer)
                sharedStore.reference(LocalRuntimeKeys.setupComplete).set(true)
                sharedStore.flush()
                server
            }.onFailure { error ->
                val readable = error.message ?: error.javaClass.simpleName
                AppLog.app.error { "local server auto-start failed: $readable" }
                appendLog("Server start error: $readable")
            }
        }
    }

    override fun stopServer() {
        val process = serverProcess
        serverProcess = null
        terminateProcessHandle(process)
        terminateOwnedProcesses()
        runCatching { pidFile.delete() }
        _state.update { it.copy(serverReady = false) }
    }

    internal suspend fun performResumableSetupLocked(
        stepExecutor: SetupStepExecutor = defaultSetupStepExecutor(),
    ) {
        var installState = syncInstallStateWithDisk(readInstallState())

        // Step 1: Prepare runtime
        if (RuntimeInstallStep.PrepareRuntime !in installState.completedSteps) {
            beginStep(
                step = RuntimeInstallStep.PrepareRuntime,
                phase = LocalRuntimePhase.CheckingEnvironment,
                detail = "Checking device compatibility",
            )
            appendLog("Preparing local runtime environment...")
            stepExecutor.prepareRuntime(needRootfsSpace = !isRootfsIntact(), needPackageSpace = !packagesMarkerFile.exists())
            installState = markStepCompleted(RuntimeInstallStep.PrepareRuntime)
        } else {
            appendLog("Step 1/8 already completed; skipping environment check.")
        }

        // Step 2: Download Ubuntu 24.04 ARM64
        val needsRootfsInstall = !isRootfsIntact() || RuntimeInstallStep.VerifyAndExtractRootfs !in installState.completedSteps
        var resolvedRootfs: RootfsRelease? = null
        if (needsRootfsInstall) {
            val savedFile = installState.rootfsFileName.takeIf { it.isNotBlank() }?.let { File(downloadsDir, it) }
            val savedDownloadedValid = RuntimeInstallStep.DownloadRootfs in installState.completedSteps &&
                savedFile != null && savedFile.exists() &&
                installState.rootfsSha256.isNotBlank() &&
                runCatching { computeSha256(savedFile).equals(installState.rootfsSha256, ignoreCase = true) }.getOrDefault(false)

            if (savedDownloadedValid) {
                resolvedRootfs = RootfsRelease(
                    fileName = installState.rootfsFileName,
                    url = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/${installState.rootfsFileName}",
                    sha256 = installState.rootfsSha256,
                )
                appendLog("Ubuntu archive already downloaded and verified (${resolvedRootfs.fileName}); resuming extraction.")
            } else {
                beginStep(
                    step = RuntimeInstallStep.DownloadRootfs,
                    phase = LocalRuntimePhase.DownloadingRootfs,
                    detail = "Fetching Ubuntu base image",
                )
                resolvedRootfs = stepExecutor.downloadRootfs()
                installState = updateInstallState {
                    it.copy(
                        rootfsFileName = resolvedRootfs.fileName,
                        rootfsSha256 = resolvedRootfs.sha256,
                        completedSteps = it.completedSteps + RuntimeInstallStep.DownloadRootfs,
                        currentStep = null,
                    )
                }
            }
        } else {
            installState = markStepCompleted(RuntimeInstallStep.DownloadRootfs)
            appendLog("Step 2/8 skipped; Ubuntu rootfs is already installed.")
        }

        // Step 3: Verify and extract Ubuntu
        if (!isRootfsIntact() || RuntimeInstallStep.VerifyAndExtractRootfs !in installState.completedSteps) {
            beginStep(
                step = RuntimeInstallStep.VerifyAndExtractRootfs,
                phase = LocalRuntimePhase.VerifyingRootfs,
                detail = "Checking archive integrity",
            )
            val release = resolvedRootfs ?: run {
                val r = stepExecutor.downloadRootfs()
                installState = updateInstallState {
                    it.copy(
                        rootfsFileName = r.fileName,
                        rootfsSha256 = r.sha256,
                        completedSteps = it.completedSteps + RuntimeInstallStep.DownloadRootfs,
                    )
                }
                r
            }
            val archiveFile = File(downloadsDir, release.fileName)
            if (!archiveFile.exists() || !runCatching { computeSha256(archiveFile).equals(release.sha256, ignoreCase = true) }.getOrDefault(false)) {
                appendLog("Downloaded rootfs archive missing or incomplete; repairing download step...")
                archiveFile.delete()
                invalidateStep(RuntimeInstallStep.DownloadRootfs)
                val repaired = stepExecutor.downloadRootfs()
                updateInstallState {
                    it.copy(
                        rootfsFileName = repaired.fileName,
                        rootfsSha256 = repaired.sha256,
                        completedSteps = it.completedSteps + RuntimeInstallStep.DownloadRootfs,
                    )
                }
            }
            stepExecutor.verifyAndExtractRootfs(release)
            installState = markStepCompleted(RuntimeInstallStep.VerifyAndExtractRootfs)
        } else {
            appendLog("Step 3/8 already completed; preserving existing Ubuntu rootfs.")
        }

        // Step 4: Configure Android runtime and permissions
        if (RuntimeInstallStep.ConfigureRuntime !in installState.completedSteps || !isRuntimeConfigIntact()) {
            beginStep(
                step = RuntimeInstallStep.ConfigureRuntime,
                phase = LocalRuntimePhase.ConfiguringUbuntu,
                detail = "Preparing runtime configuration",
            )
            stepExecutor.configureRuntime()
            installState = markStepCompleted(RuntimeInstallStep.ConfigureRuntime)
        } else {
            appendLog("Step 4/8 already completed; keeping workspace configuration.")
        }

        // Step 5: Install required packages
        if (RuntimeInstallStep.InstallPackages !in installState.completedSteps || !areCorePackageBinariesPresent()) {
            beginStep(
                step = RuntimeInstallStep.InstallPackages,
                phase = LocalRuntimePhase.InstallingPackages,
                detail = "Checking installed packages",
            )
            stepExecutor.installPackages()
            packagesMarkerFile.writeText("packages-v1\n")
            installState = markStepCompleted(RuntimeInstallStep.InstallPackages)
        } else {
            appendLog("Step 5/8 already completed; skipping package installation.")
        }

        // Step 6: Install latest compatible OpenCode v2
        if (RuntimeInstallStep.InstallOpenCode !in installState.completedSteps || !opencodeBinaryFile.exists()) {
            beginStep(
                step = RuntimeInstallStep.InstallOpenCode,
                phase = LocalRuntimePhase.InstallingOpenCode,
                detail = "Checking assistant runtime",
            )
            val version = stepExecutor.installOpenCode()
            sharedStore.reference(LocalRuntimeKeys.opencodeVersion).set(version)
            installState = updateInstallState {
                it.copy(
                    opencodeVersion = version,
                    completedSteps = it.completedSteps + RuntimeInstallStep.InstallOpenCode,
                    currentStep = null,
                )
            }
            _state.update { it.copy(opencodeVersion = version) }
        } else {
            val savedVer = installState.opencodeVersion.ifBlank {
                runCatching { sharedStore.reference(LocalRuntimeKeys.opencodeVersion).value }.getOrDefault("v2")
            }
            _state.update { it.copy(opencodeVersion = savedVer) }
            appendLog("Step 6/8 already completed; OpenCode binary preserved.")
        }

        // Step 7: Configure permanent credentials
        if (RuntimeInstallStep.ConfigureCredentials !in installState.completedSteps ||
            sharedStore.reference(LocalRuntimeKeys.serverPassword).value.isBlank()
        ) {
            beginStep(
                step = RuntimeInstallStep.ConfigureCredentials,
                phase = LocalRuntimePhase.ConfiguringServer,
                detail = "Securing permanent credentials",
            )
            stepExecutor.configureCredentials()
            installState = markStepCompleted(RuntimeInstallStep.ConfigureCredentials)
        } else {
            appendLog("Step 7/8 already completed; permanent credentials preserved.")
        }

        readyMarkerFile.writeText("ready-v1\n")
        sharedStore.reference(LocalRuntimeKeys.setupComplete).set(true)
        sharedStore.flush()
        AppLog.app.info { "Resumable Ubuntu runtime + OpenCode v2 setup verified through step 7" }
    }

    internal suspend fun tryReuseOrWaitExistingServer(existingVersion: String = ""): OpenCodeServer? {
        return when (val initialProbe = probePort()) {
            is PortProbeResult.Healthy -> {
                appendLog("Existing OpenCode server on port $serverPort is healthy; reusing instance.")
                markServerReady(initialProbe.server, existingVersion)
            }
            is PortProbeResult.Starting -> {
                appendLog("Existing server on port $serverPort is still initializing; waiting for readiness...")
                val waited = waitForStartingServer(timeoutMs = 25_000L)
                waited?.let { markServerReady(it, existingVersion) }
            }
            PortProbeResult.Unauthorized, is PortProbeResult.Busy, PortProbeResult.Free -> null
        }
    }

    private suspend fun startServerLocked(): OpenCodeServer {
        val existingVersion = runCatching { sharedStore.reference(LocalRuntimeKeys.opencodeVersion).value }.getOrDefault("")
        beginStep(
            step = RuntimeInstallStep.StartServer,
            phase = LocalRuntimePhase.StartingServer,
            detail = "Checking port $serverPort availability",
        )

        // 1. Check if an OpenCode server is already running or starting on configured port (4440).
        tryReuseOrWaitExistingServer(existingVersion)?.let { return it }

        // 2. Check port occupancy carefully: ONLY terminate processes owned by Redcode itself.
        val beforeRecovery = probePort()
        if (beforeRecovery is PortProbeResult.Unauthorized || beforeRecovery is PortProbeResult.Busy) {
            val owned = hasOwnedServerProcesses()
            if (!owned) {
                throw IllegalStateException(
                    "Port $serverPort is currently occupied by an external process outside Redcode. Stop that process on port $serverPort and tap Retry.",
                )
            }
            appendLog("Found stale Redcode server process on port $serverPort; cleaning up safely...")
        }

        val recovered = recoverOwnedPortForLaunch()
        if (recovered is PortProbeResult.Healthy) {
            appendLog("Recovered and verified Redcode server on port $serverPort.")
            return markServerReady(recovered.server, existingVersion)
        }
        if (recovered is PortProbeResult.Unauthorized || recovered is PortProbeResult.Busy) {
            throw IllegalStateException(
                "Port $serverPort is in use by an external server outside Redcode. Stop that external server on port $serverPort and tap Retry.",
            )
        }

        ensureArm64Supported()
        ensureProotAvailable()

        // 3. Launch single-instance server on port 4440 and verify /api/info readiness.
        val password = getOrCreateServerPassword()
        var lastError: Throwable? = null

        repeat(MAX_START_ATTEMPTS) { attempt ->
            if (attempt > 0) {
                appendLog("Retrying server startup on port $serverPort (attempt ${attempt + 1}/$MAX_START_ATTEMPTS)...")
                updateProgress(
                    phase = LocalRuntimePhase.StartingServer,
                    stepTitle = RuntimeInstallStep.StartServer.title,
                    detail = "Recovering and retrying startup",
                    progress = 0.96f,
                )
                val probeAfterClean = recoverOwnedPortForLaunch()
                if (probeAfterClean is PortProbeResult.Healthy) {
                    return markServerReady(probeAfterClean.server, existingVersion)
                }
                if (probeAfterClean is PortProbeResult.Unauthorized || probeAfterClean is PortProbeResult.Busy) {
                    throw IllegalStateException(
                        "Port $serverPort is in use by an external process outside Redcode. Stop it and tap Retry.",
                    )
                }
                delay(750L)
            }

            tryReuseOrWaitExistingServer(existingVersion)?.let { return it }

            updateProgress(
                phase = LocalRuntimePhase.StartingServer,
                stepTitle = RuntimeInstallStep.StartServer.title,
                detail = "Waiting for server health check",
                progress = 0.98f,
            )
            appendLog("Starting Redcode OpenCode server on $LOCAL_SERVER_HOST:$serverPort...")

            val result = launchAndVerifyProcess(password = password, existingVersion = existingVersion)
            if (result.isSuccess) {
                return result.getOrThrow()
            }
            lastError = result.exceptionOrNull()
        }

        throw IllegalStateException(
            lastError?.message ?: "Could not start local server on port $serverPort after $MAX_START_ATTEMPTS attempts",
            lastError,
        )
    }

    private suspend fun launchAndVerifyProcess(
        password: String,
        existingVersion: String,
    ): Result<OpenCodeServer> = runCatching {
        runCatching { pidFile.delete() }
        val guestCmd = listOf(
            "/bin/sh",
            "-c",
            "echo \$\$ > /tmp/redcode-server.pid && exec /usr/local/bin/opencode serve --hostname $LOCAL_SERVER_HOST --port $serverPort",
        )
        val builder = ProcessBuilder(buildProotCommand(guestCmd))
        builder.redirectErrorStream(true)
        applyProotHostEnvironment(builder.environment(), password = password)

        val process = builder.start()
        serverProcess = process

        val recentLines = ArrayList<String>(16)
        val readerJob = scope.launch {
            runCatching {
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    while (true) {
                        val rawLine = reader.readLine() ?: break
                        val safeLine = sanitizeLogLine(rawLine, password)
                        if (safeLine.isNotBlank()) {
                            synchronized(recentLines) {
                                if (recentLines.size >= 24) recentLines.removeAt(0)
                                recentLines.add(safeLine)
                            }
                            appendLog("[server] $safeLine")
                        }
                    }
                }
            }
        }

        var unauthorizedStreak = 0
        var loggedStarting = false
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (System.nanoTime() < deadlineNanos) {
            if (!process.isAlive) {
                delay(150)
                val exitCode = process.exitValue()
                val tail = synchronized(recentLines) { recentLines.takeLast(3).joinToString(" | ") }
                val message = if (tail.isNotBlank()) {
                    "Server exited (code $exitCode): $tail"
                } else {
                    "Server exited early with code $exitCode"
                }
                throw IllegalStateException(message)
            }
            when (val probe = probePort()) {
                is PortProbeResult.Healthy -> {
                    appendLog("Server health check passed on port $serverPort.")
                    return@runCatching markServerReady(probe.server, existingVersion)
                }
                is PortProbeResult.Starting -> {
                    unauthorizedStreak = 0
                    if (!loggedStarting) {
                        loggedStarting = true
                        appendLog("Server socket open on port $serverPort; waiting for readiness...")
                    }
                }
                PortProbeResult.Unauthorized -> {
                    unauthorizedStreak++
                    if (unauthorizedStreak >= 4) {
                        readerJob.cancel()
                        stopServer()
                        throw IllegalStateException("Server on port $serverPort rejected configured credentials (HTTP 401)")
                    }
                }
                else -> {
                    unauthorizedStreak = 0
                }
            }
            delay(250)
        }

        readerJob.cancel()
        stopServer()
        throw IllegalStateException("Timed out waiting for server health check on port $serverPort")
    }

    private suspend fun waitForStartingServer(timeoutMs: Long): OpenCodeServer? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            when (val probe = probePort()) {
                is PortProbeResult.Healthy -> return probe.server
                is PortProbeResult.Starting -> delay(300)
                is PortProbeResult.Free, PortProbeResult.Unauthorized, is PortProbeResult.Busy -> return null
            }
        }
        return null
    }

    private suspend fun recoverOwnedPortForLaunch(): PortProbeResult {
        val current = probePort()
        if (current is PortProbeResult.Free || current is PortProbeResult.Healthy) {
            return current
        }
        if (!hasOwnedServerProcesses()) {
            return current
        }
        terminateProcessHandle(serverProcess)
        serverProcess = null
        val terminatedCount = terminateOwnedProcesses()
        if (terminatedCount > 0) {
            appendLog("Terminated $terminatedCount stale Redcode process(es); waiting for port $serverPort release...")
        }
        waitForPortToClear(timeoutMs = 4_000L)
        return probePort()
    }

    private suspend fun waitForPortToClear(timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!isTcpPortOpen(LOCAL_SERVER_HOST, serverPort)) return
            delay(200)
        }
    }

    private fun markServerReady(server: OpenCodeServer, version: String): OpenCodeServer {
        _state.update {
            it.copy(
                phase = LocalRuntimePhase.Running,
                stepTitle = "Everything is ready",
                detail = "Connected to local server",
                progress = 1.0f,
                completedSteps = it.completedSteps + RuntimeInstallStep.StartServer,
                currentStep = null,
                opencodeVersion = version.ifBlank { it.opencodeVersion },
                serverReady = true,
                errorMessage = null,
            )
        }
        return server
    }

    private fun defaultSetupStepExecutor(): SetupStepExecutor = object : SetupStepExecutor {
        override suspend fun prepareRuntime(needRootfsSpace: Boolean, needPackageSpace: Boolean) {
            ensureArm64Supported()
            ensureProotAvailable()
            downloadsDir.mkdirs()
            runtimeRootDir.mkdirs()
            prootTmpDir.mkdirs()
            val minFreeBytes = when {
                needRootfsSpace -> 850L * 1024L * 1024L
                needPackageSpace -> 300L * 1024L * 1024L
                else -> 64L * 1024L * 1024L
            }
            validateDiskSpace(minFreeBytes)
        }

        override suspend fun downloadRootfs(): RootfsRelease {
            val release = resolveUbuntuRootfsRelease()
            val archiveFile = File(downloadsDir, release.fileName)
            val alreadyValid = archiveFile.exists() &&
                runCatching { computeSha256(archiveFile).equals(release.sha256, ignoreCase = true) }.getOrDefault(false)
            if (!alreadyValid) {
                appendLog("Downloading ${release.fileName} from Ubuntu release mirror...")
                downloadWithRetry(
                    url = release.url,
                    destination = archiveFile,
                    phase = LocalRuntimePhase.DownloadingRootfs,
                    stepTitle = RuntimeInstallStep.DownloadRootfs.title,
                    progressStart = stepBaseProgress(RuntimeInstallStep.DownloadRootfs),
                    progressEnd = stepEndProgress(RuntimeInstallStep.DownloadRootfs),
                )
            }
            return release
        }

        override suspend fun verifyAndExtractRootfs(release: RootfsRelease) {
            val archiveFile = File(downloadsDir, release.fileName)
            validateDiskSpace(650L * 1024L * 1024L)
            updateProgress(
                phase = LocalRuntimePhase.VerifyingRootfs,
                stepTitle = RuntimeInstallStep.VerifyAndExtractRootfs.title,
                detail = "Checking package integrity",
                progress = stepBaseProgress(RuntimeInstallStep.VerifyAndExtractRootfs),
            )
            appendLog("Verifying SHA-256 checksum for ${release.fileName}...")
            val actualHash = computeSha256(archiveFile)
            if (!actualHash.equals(release.sha256, ignoreCase = true)) {
                archiveFile.delete()
                invalidateStep(RuntimeInstallStep.DownloadRootfs)
                throw IllegalStateException("Ubuntu archive checksum mismatch. Tap Retry to re-download.")
            }
            appendLog("SHA-256 checksum verified OK.")

            val base = stepBaseProgress(RuntimeInstallStep.VerifyAndExtractRootfs)
            val span = stepEndProgress(RuntimeInstallStep.VerifyAndExtractRootfs) - base
            updateProgress(
                phase = LocalRuntimePhase.ExtractingRootfs,
                stepTitle = RuntimeInstallStep.VerifyAndExtractRootfs.title,
                detail = "Unpacking system files",
                progress = base,
            )
            appendLog("Extracting Ubuntu ARM64 rootfs...")
            TarExtractor.extractTarGz(archiveFile, runtimeRootDir) { readBytes, totalBytes ->
                val frac = (readBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
                _state.update {
                    it.copy(
                        phase = LocalRuntimePhase.ExtractingRootfs,
                        stepTitle = RuntimeInstallStep.VerifyAndExtractRootfs.title,
                        progress = base + frac * span,
                        detail = "Unpacking system files (${(frac * 100).toInt()}%)",
                    )
                }
            }
            if (!File(runtimeRootDir, "bin/bash").exists() || !File(runtimeRootDir, "etc/os-release").exists()) {
                throw IllegalStateException("Extracted rootfs appears incomplete. Tap Retry to repair extraction.")
            }
            rootfsMarkerFile.writeText("ubuntu-24.04-arm64\n")
            archiveFile.delete()
            appendLog("Ubuntu rootfs extracted and verified.")
        }

        override suspend fun configureRuntime() {
            configureUbuntuEnvironment()
        }

        override suspend fun installPackages() {
            installUbuntuPackagesWithResume()
        }

        override suspend fun installOpenCode(): String = installOrVerifyOpenCodeV2()

        override suspend fun configureCredentials() {
            getOrCreateServerPassword()
            appendLog("Permanent default server credentials stored securely.")
        }
    }

    private fun validateDiskSpace(minRequiredBytes: Long) {
        val availableBytes = runCatching {
            StatFs(filesBaseDir.apply { mkdirs() }.absolutePath).availableBytes
        }.getOrNull() ?: return
        if (availableBytes < minRequiredBytes) {
            val availMb = availableBytes / (1024 * 1024)
            val reqMb = minRequiredBytes / (1024 * 1024)
            throw IllegalStateException("Low storage space: ${availMb} MB available, at least ${reqMb} MB required.")
        }
    }

    private fun isRootfsIntact(): Boolean =
        rootfsMarkerFile.exists() &&
            File(runtimeRootDir, "bin/bash").exists() &&
            File(runtimeRootDir, "etc/os-release").exists() &&
            File(runtimeRootDir, "usr/bin/dpkg").exists()

    private fun isRuntimeConfigIntact(): Boolean =
        File(runtimeRootDir, "tmp").isDirectory &&
            File(runtimeRootDir, "etc/resolv.conf").exists() &&
            File(runtimeRootDir, "etc/apt/apt.conf.d/99redcode").exists()

    private fun areCorePackageBinariesPresent(): Boolean =
        packagesMarkerFile.exists() &&
            File(runtimeRootDir, "usr/bin/curl").exists() &&
            File(runtimeRootDir, "usr/bin/git").exists() &&
            File(runtimeRootDir, "usr/bin/rg").exists() &&
            File(runtimeRootDir, "usr/bin/python3").exists()

    private fun syncInstallStateWithDisk(current: RuntimeInstallState): RuntimeInstallState {
        val repaired = current.completedSteps.toMutableSet()
        // Repair broken markers if disk files were deleted/corrupted while preserving valid steps.
        if (RuntimeInstallStep.VerifyAndExtractRootfs in repaired && !isRootfsIntact()) {
            repaired.remove(RuntimeInstallStep.VerifyAndExtractRootfs)
            repaired.remove(RuntimeInstallStep.ConfigureRuntime)
            repaired.remove(RuntimeInstallStep.InstallPackages)
            repaired.remove(RuntimeInstallStep.InstallOpenCode)
        }
        if (RuntimeInstallStep.InstallPackages in repaired && !areCorePackageBinariesPresent()) {
            repaired.remove(RuntimeInstallStep.InstallPackages)
        }
        if (RuntimeInstallStep.InstallOpenCode in repaired && !opencodeBinaryFile.exists()) {
            repaired.remove(RuntimeInstallStep.InstallOpenCode)
        }
        // Adopt disk markers from previous builds cleanly so completed steps never re-run.
        if (isRootfsIntact()) {
            repaired += RuntimeInstallStep.PrepareRuntime
            repaired += RuntimeInstallStep.DownloadRootfs
            repaired += RuntimeInstallStep.VerifyAndExtractRootfs
        }
        if (isRuntimeConfigIntact()) {
            repaired += RuntimeInstallStep.ConfigureRuntime
        }
        if (areCorePackageBinariesPresent()) {
            repaired += RuntimeInstallStep.InstallPackages
        }
        return if (repaired != current.completedSteps) {
            updateInstallState { it.copy(completedSteps = repaired) }
        } else {
            current
        }
    }

    private fun isSetupFlagSet(): Boolean =
        runCatching { sharedStore.reference(LocalRuntimeKeys.setupComplete).value }.getOrDefault(false)

    internal fun readInstallState(): RuntimeInstallState = synchronized(installStateLock) {
        val fileText = runCatching { installStateFile.takeIf { it.exists() }?.readText() }.getOrNull()
        if (!fileText.isNullOrBlank()) {
            runCatching { json.decodeFromString(RuntimeInstallState.serializer(), fileText) }.getOrNull()
                ?.let { return@synchronized it }
        }
        val sharedText = runCatching { sharedStore.reference(LocalRuntimeKeys.installStateJson).value }.getOrNull()
        if (!sharedText.isNullOrBlank()) {
            runCatching { json.decodeFromString(RuntimeInstallState.serializer(), sharedText) }.getOrNull()
                ?.let { return@synchronized it }
        }
        RuntimeInstallState()
    }

    private fun updateInstallState(transform: (RuntimeInstallState) -> RuntimeInstallState): RuntimeInstallState =
        synchronized(installStateLock) {
            val next = transform(readInstallState())
            val encoded = json.encodeToString(RuntimeInstallState.serializer(), next)
            runtimeMetaDir.mkdirs()
            val tmpFile = File(runtimeMetaDir, "install-state.json.tmp")
            FileOutputStream(tmpFile).use { fos ->
                fos.write(encoded.toByteArray(Charsets.UTF_8))
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (installStateFile.exists()) installStateFile.delete()
            if (!tmpFile.renameTo(installStateFile)) {
                tmpFile.copyTo(installStateFile, overwrite = true)
                tmpFile.delete()
            }
            runCatching {
                sharedStore.reference(LocalRuntimeKeys.installStateJson).set(encoded)
                sharedStore.flush()
            }
            _state.update {
                it.copy(
                    completedSteps = next.completedSteps,
                    currentStep = next.currentStep,
                )
            }
            next
        }

    private fun markStepCompleted(step: RuntimeInstallStep): RuntimeInstallState = updateInstallState { state ->
        state.copy(
            completedSteps = state.completedSteps + step,
            currentStep = if (state.currentStep == step) null else state.currentStep,
        )
    }

    private fun invalidateStep(step: RuntimeInstallStep): RuntimeInstallState = updateInstallState { state ->
        state.copy(completedSteps = state.completedSteps - step)
    }

    private fun beginStep(
        step: RuntimeInstallStep,
        phase: LocalRuntimePhase,
        detail: String,
    ) {
        updateInstallState { it.copy(currentStep = step) }
        updateProgress(
            phase = phase,
            stepTitle = step.title,
            detail = detail,
            progress = stepBaseProgress(step),
        )
    }

    private fun stepBaseProgress(step: RuntimeInstallStep): Float =
        ((step.order - 1).toFloat() / RuntimeInstallStep.entries.size.toFloat()).coerceIn(0.02f, 0.96f)

    private fun stepEndProgress(step: RuntimeInstallStep): Float =
        (step.order.toFloat() / RuntimeInstallStep.entries.size.toFloat()).coerceIn(0.05f, 0.99f)

    private fun hasOwnedServerProcesses(): Boolean =
        serverProcess?.isAlive == true || findOwnedRuntimePids().isNotEmpty()

    private fun findOwnedRuntimePids(): Set<Int> {
        val myPid = AndroidProcess.myPid()
        val targetPids = LinkedHashSet<Int>()
        val trackedPid = runCatching {
            pidFile.takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull()
        }.getOrNull()
        if (trackedPid != null && trackedPid > 1 && trackedPid != myPid && File("/proc/$trackedPid").exists()) {
            targetPids += trackedPid
        }
        runCatching {
            val entries = File("/proc").listFiles() ?: return@runCatching
            for (entry in entries) {
                val pid = entry.name.toIntOrNull() ?: continue
                if (pid <= 1 || pid == myPid) continue
                val cmdline = runCatching { File(entry, "cmdline").readBytes().toString(Charsets.UTF_8) }.getOrNull() ?: continue
                val normalized = cmdline.replace('\u0000', ' ').trim()
                if (normalized.isEmpty()) continue
                val isOurs = normalized.contains("ubuntu-rootfs") ||
                    normalized.contains("libproot.so") ||
                    (normalized.contains("/usr/local/bin/opencode") && normalized.contains("serve"))
                if (isOurs) {
                    targetPids += pid
                }
            }
        }
        return targetPids
    }

    private fun terminateProcessHandle(process: Process?) {
        if (process == null) return
        runCatching {
            if (process.isAlive) {
                process.destroy()
                if (!process.waitFor(1200, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    process.waitFor(800, TimeUnit.MILLISECONDS)
                }
            }
        }
    }

    private fun terminateOwnedProcesses(): Int {
        var killed = 0
        val targetPids = findOwnedRuntimePids()
        for (pid in targetPids) {
            val sentTerm = runCatching {
                AndroidProcess.sendSignal(pid, 15) // SIGTERM
                true
            }.getOrDefault(false)
            if (sentTerm) killed++
        }
        if (killed > 0) {
            runCatching { Thread.sleep(450) }
            for (pid in targetPids) {
                if (File("/proc/$pid").exists()) {
                    runCatching { AndroidProcess.killProcess(pid) } // SIGKILL
                }
            }
        }
        runCatching { pidFile.delete() }
        return killed
    }

    private fun isTcpPortOpen(host: String, port: Int): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), 350)
            true
        }
    } catch (_: Throwable) {
        false
    }

    private data class ProbeHttpResponse(val status: Int?, val errorDetail: String?)

    private fun queryInfoEndpoint(authHeader: String?): ProbeHttpResponse {
        val requestBuilder = Request.Builder()
            .url("$serverBaseUrl/api/info")
            .get()
        if (!authHeader.isNullOrBlank()) {
            requestBuilder.header("Authorization", authHeader)
        }
        return try {
            probeHttpClient.newCall(requestBuilder.build()).execute().use { response ->
                ProbeHttpResponse(status = response.code, errorDetail = null)
            }
        } catch (t: Throwable) {
            ProbeHttpResponse(status = null, errorDetail = t.message ?: t.javaClass.simpleName)
        }
    }

    private fun configureUbuntuEnvironment() {
        val dirs = listOf("tmp", "root", "dev/shm", "proc", "sys", "sdcard", "etc/apt/apt.conf.d", "usr/local/bin")
        for (rel in dirs) {
            File(runtimeRootDir, rel).mkdirs()
        }
        val tmpDir = File(runtimeRootDir, "tmp")
        runCatching { Os.chmod(tmpDir.absolutePath, 1023) } // 01777

        val resolv = File(runtimeRootDir, "etc/resolv.conf")
        resolv.writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\nnameserver 9.9.9.9\n")

        val hosts = File(runtimeRootDir, "etc/hosts")
        if (!hosts.exists() || !hosts.readText().contains("localhost")) {
            hosts.writeText("127.0.0.1 localhost\n::1 localhost\n")
        }

        val aptConf = File(runtimeRootDir, "etc/apt/apt.conf.d/99redcode")
        aptConf.writeText(
            """
            APT::Sandbox::User "root";
            Acquire::Retries "3";
            Acquire::http::Timeout "30";
            Acquire::https::Timeout "30";
            DPkg::Options { "--force-confdef"; "--force-confold"; };
            """.trimIndent() + "\n",
        )
        appendLog("Configured workspace networking, hosts, and apt settings.")
    }

    private fun clearStaleAptLocks() {
        val locks = listOf(
            "var/lib/dpkg/lock",
            "var/lib/dpkg/lock-frontend",
            "var/lib/apt/lists/lock",
            "var/cache/apt/archives/lock",
        )
        for (rel in locks) {
            runCatching { File(runtimeRootDir, rel).takeIf { it.exists() }?.delete() }
        }
    }

    private suspend fun findMissingUbuntuPackages(): List<String> {
        val lines = ArrayList<String>()
        val args = listOf(
            "/bin/bash",
            "-c",
            "dpkg-query -W -f='\${Package}:\${db:Status-Abbrev}\\n' ${REQUIRED_UBUNTU_PACKAGES.joinToString(" ")} 2>/dev/null || true",
        )
        runProotLoggedCommand(
            guestArgs = args,
            phase = LocalRuntimePhase.InstallingPackages,
            stepTitle = RuntimeInstallStep.InstallPackages.title,
            detailFallback = "Checking installed packages",
            progressBase = stepBaseProgress(RuntimeInstallStep.InstallPackages),
            progressSpan = 0.02f,
            timeoutSeconds = 30,
            capturedOutput = lines,
            appendLinesToTerminal = false,
        )
        val installed = HashSet<String>()
        for (line in lines) {
            val parts = line.trim().split(':')
            if (parts.size >= 2 && parts[1].startsWith("ii")) {
                installed += parts[0].trim()
            }
        }
        return REQUIRED_UBUNTU_PACKAGES.filter { it !in installed }
    }

    private suspend fun installUbuntuPackagesWithResume() {
        validateDiskSpace(300L * 1024L * 1024L)
        clearStaleAptLocks()

        // Finish any half-configured dpkg work from a crashed previous install before checking packages.
        runCatching {
            runProotLoggedCommand(
                guestArgs = listOf("/bin/bash", "-c", "DEBIAN_FRONTEND=noninteractive dpkg --configure -a"),
                phase = LocalRuntimePhase.InstallingPackages,
                stepTitle = RuntimeInstallStep.InstallPackages.title,
                detailFallback = "Recovering package state",
                progressBase = stepBaseProgress(RuntimeInstallStep.InstallPackages),
                progressSpan = 0.02f,
                timeoutSeconds = 180,
            )
        }

        val initialMissing = findMissingUbuntuPackages()
        if (initialMissing.isEmpty()) {
            appendLog("All required system packages are already installed; skipping apt.")
            return
        }

        appendLog("Installing missing system packages: ${initialMissing.joinToString(", ")}")
        val base = stepBaseProgress(RuntimeInstallStep.InstallPackages)
        val span = stepEndProgress(RuntimeInstallStep.InstallPackages) - base

        var lastError: Throwable? = null
        repeat(2) { attempt ->
            if (attempt > 0) {
                appendLog("Retrying missing package installation (attempt ${attempt + 1}/2)...")
                delay(1500)
                clearStaleAptLocks()
            }
            try {
                val missingNow = findMissingUbuntuPackages()
                if (missingNow.isEmpty()) return

                val aptScript = """
                    export DEBIAN_FRONTEND=noninteractive
                    apt-get update -o Acquire::Retries=3 && \
                    apt-get install -y --no-install-recommends ${missingNow.joinToString(" ")}
                """.trimIndent()

                val exit = runProotLoggedCommand(
                    guestArgs = listOf("/bin/bash", "-c", aptScript),
                    phase = LocalRuntimePhase.InstallingPackages,
                    stepTitle = RuntimeInstallStep.InstallPackages.title,
                    detailFallback = "Installing core utilities",
                    progressBase = base,
                    progressSpan = span,
                    timeoutSeconds = 600,
                )
                if (exit == 0) {
                    val remaining = findMissingUbuntuPackages()
                    if (remaining.isEmpty()) return
                    lastError = IllegalStateException("Missing packages after install: ${remaining.joinToString()}")
                } else {
                    lastError = IllegalStateException("Package installer exited with code $exit")
                    runCatching {
                        runProotLoggedCommand(
                            guestArgs = listOf("/bin/bash", "-c", "DEBIAN_FRONTEND=noninteractive dpkg --configure -a && apt-get install -f -y"),
                            phase = LocalRuntimePhase.InstallingPackages,
                            stepTitle = RuntimeInstallStep.InstallPackages.title,
                            detailFallback = "Repairing package database",
                            progressBase = base + span * 0.7f,
                            progressSpan = span * 0.2f,
                            timeoutSeconds = 180,
                        )
                    }
                }
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw IllegalStateException("Failed to install core utilities: ${lastError?.message}", lastError)
    }

    private suspend fun verifyInstalledOpenCodeVersion(): String? {
        if (!opencodeBinaryFile.exists()) return null
        val versionLines = ArrayList<String>()
        val exit = runCatching {
            runProotLoggedCommand(
                guestArgs = listOf("/usr/local/bin/opencode", "--version"),
                phase = LocalRuntimePhase.InstallingOpenCode,
                stepTitle = RuntimeInstallStep.InstallOpenCode.title,
                detailFallback = "Verifying runtime binary",
                progressBase = stepBaseProgress(RuntimeInstallStep.InstallOpenCode),
                progressSpan = 0.02f,
                timeoutSeconds = 20,
                capturedOutput = versionLines,
                appendLinesToTerminal = false,
            )
        }.getOrDefault(-1)
        if (exit != 0) return null
        val ver = versionLines.lastOrNull { it.isNotBlank() }?.trim() ?: return null
        return ver.takeIf { Regex("""v?2\.\d+""").containsMatchIn(it) }
    }

    private suspend fun installOrVerifyOpenCodeV2(): String {
        verifyInstalledOpenCodeVersion()?.let { existingVer ->
            appendLog("Verified existing OpenCode v2 binary ($existingVer); skipping download.")
            return existingVer
        }

        validateDiskSpace(120L * 1024L * 1024L)
        val release = resolveLatestOpenCodeV2Release()
        appendLog("Resolved latest OpenCode v2 release: ${release.tagName}")

        val base = stepBaseProgress(RuntimeInstallStep.InstallOpenCode)
        val span = stepEndProgress(RuntimeInstallStep.InstallOpenCode) - base
        val tarball = File(downloadsDir, release.assetName)
        downloadWithRetry(
            url = release.downloadUrl,
            destination = tarball,
            phase = LocalRuntimePhase.InstallingOpenCode,
            stepTitle = RuntimeInstallStep.InstallOpenCode.title,
            progressStart = base,
            progressEnd = base + span * 0.75f,
        )

        if (!release.expectedSha256.isNullOrBlank()) {
            appendLog("Verifying OpenCode ${release.tagName} SHA-256 checksum...")
            val actual = computeSha256(tarball)
            if (!actual.equals(release.expectedSha256, ignoreCase = true)) {
                tarball.delete()
                throw IllegalStateException("Assistant binary checksum mismatch for ${release.tagName}")
            }
            appendLog("SHA-256 checksum verified OK.")
        }

        updateProgress(
            phase = LocalRuntimePhase.InstallingOpenCode,
            stepTitle = RuntimeInstallStep.InstallOpenCode.title,
            detail = "Installing binary into workspace",
            progress = base + span * 0.85f,
        )
        TarExtractor.extractSingleBinaryFromTarGz(
            archiveFile = tarball,
            binaryName = "opencode",
            destinationFile = opencodeBinaryFile,
        )
        tarball.delete()

        val verifiedVersion = verifyInstalledOpenCodeVersion()
            ?: throw IllegalStateException("Installed OpenCode binary failed v2 verification")
        appendLog("Verified OpenCode runtime: $verifiedVersion")
        return verifiedVersion
    }

    private suspend fun runProotLoggedCommand(
        guestArgs: List<String>,
        phase: LocalRuntimePhase,
        stepTitle: String,
        detailFallback: String,
        progressBase: Float,
        progressSpan: Float,
        timeoutSeconds: Long,
        capturedOutput: MutableList<String>? = null,
        appendLinesToTerminal: Boolean = true,
    ): Int = withContext(Dispatchers.IO) {
        val builder = ProcessBuilder(buildProotCommand(guestArgs))
        builder.redirectErrorStream(true)
        applyProotHostEnvironment(builder.environment(), password = null)

        val process = builder.start()
        var lineCount = 0
        val readerJob = scope.launch {
            runCatching {
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        capturedOutput?.add(line)
                        if (appendLinesToTerminal && line.isNotBlank()) {
                            appendLog(line)
                            lineCount++
                            val frac = (lineCount.coerceAtMost(250) / 250f)
                            _state.update {
                                it.copy(
                                    phase = phase,
                                    stepTitle = stepTitle,
                                    detail = detailFallback,
                                    progress = progressBase + progressSpan * frac,
                                )
                            }
                        }
                    }
                }
            }
        }

        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            readerJob.cancel()
            throw IllegalStateException("Operation timed out after ${timeoutSeconds}s")
        }
        readerJob.join()
        process.exitValue()
    }

    private fun buildProotEnvLibDir(): String =
        nativeLibDirOverride?.absolutePath ?: context.applicationInfo.nativeLibraryDir

    internal fun buildProotCommand(guestArgs: List<String>): List<String> {
        val nativeLibDir = buildProotEnvLibDir()
        val prootBin = File(nativeLibDir, "libproot.so")
        val tmpBind = File(runtimeRootDir, "tmp").apply { mkdirs() }
        val shmBind = File(runtimeRootDir, "dev/shm").apply { mkdirs() }

        val cmd = ArrayList<String>(40 + guestArgs.size)
        cmd += prootBin.absolutePath
        cmd += "--link2symlink"
        cmd += "-0"
        cmd += "-r"
        cmd += runtimeRootDir.absolutePath
        cmd += "-b"
        cmd += "/dev"
        cmd += "-b"
        cmd += "/proc"
        cmd += "-b"
        cmd += "/sys"
        cmd += "-b"
        cmd += "${tmpBind.absolutePath}:/tmp"
        cmd += "-b"
        cmd += "${shmBind.absolutePath}:/dev/shm"

        val sdcardDir = File("/storage/emulated/0")
        if (sdcardDir.exists() && sdcardDir.canRead()) {
            cmd += "-b"
            cmd += "${sdcardDir.absolutePath}:/sdcard"
        }

        cmd += "-w"
        cmd += "/root"
        cmd += "/usr/bin/env"
        // Unset host Android/PRoot variables explicitly instead of `-i` so OPENCODE_SERVER_PASSWORD passes via env cleanly.
        for (unsetVar in PROOT_UNSET_ENV_VARS) {
            cmd += "-u"
            cmd += unsetVar
        }
        cmd += "HOME=/root"
        cmd += "USER=root"
        cmd += "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        cmd += "TERM=xterm-256color"
        cmd += "LANG=C.UTF-8"
        cmd += "OPENCODE_FILEWATCHER_DISABLE=1"
        cmd.addAll(guestArgs)
        return cmd
    }

    internal fun applyProotHostEnvironment(env: MutableMap<String, String>, password: String?) {
        val nativeLibDir = buildProotEnvLibDir()
        env["LD_LIBRARY_PATH"] = nativeLibDir
        env["PROOT_LOADER"] = File(nativeLibDir, "libproot-loader.so").absolutePath
        env["PROOT_LOADER_32"] = File(nativeLibDir, "libproot-loader32.so").absolutePath
        env["PROOT_TMP_DIR"] = prootTmpDir.apply { mkdirs() }.absolutePath
        env["PROOT_NO_SECCOMP"] = "1"
        if (!password.isNullOrBlank()) {
            env["OPENCODE_SERVER_PASSWORD"] = password
            env["OPENCODE_PASSWORD"] = password
            val connectorEnv = runCatching {
                (dependency(ai.opencode.server.connectors.ConnectorMarketplaceClient)
                    as? ai.opencode.app.connectors.UniversalConnectorManager)?.buildOpenCodeEnvVars()
            }.getOrNull().orEmpty()
            env.putAll(connectorEnv)
        }
    }

    private suspend fun resolveUbuntuRootfsRelease(): RootfsRelease {
        val checksumUrl = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/SHA256SUMS"
        appendLog("Fetching Ubuntu release manifest...")
        val body = runCatching { fetchTextWithRetry(checksumUrl) }.getOrNull()
        if (!body.isNullOrBlank()) {
            val regex = Regex("""^([0-9a-fA-F]{64})\s+\*?(ubuntu-base-24\.04(?:\.\d+)?-base-arm64\.tar\.gz)$""")
            for (line in body.lineSequence()) {
                val match = regex.find(line.trim()) ?: continue
                val sha = match.groupValues[1]
                val file = match.groupValues[2]
                return RootfsRelease(
                    fileName = file,
                    url = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/$file",
                    sha256 = sha,
                )
            }
        }
        appendLog("Manifest lookup unavailable; using verified Ubuntu 24.04.5 release.")
        return RootfsRelease(
            fileName = "ubuntu-base-24.04.5-base-arm64.tar.gz",
            url = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
            sha256 = "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2",
        )
    }

    private suspend fun resolveLatestOpenCodeV2Release(): OpenCodeRelease {
        val apiUrl = "https://api.github.com/repos/anomalyco/opencode/releases?per_page=25"
        val jsonBody = runCatching {
            fetchTextWithRetry(
                url = apiUrl,
                headers = mapOf(
                    "Accept" to "application/vnd.github+json",
                    "User-Agent" to "Redcode-Android",
                ),
            )
        }.getOrNull()

        if (!jsonBody.isNullOrBlank()) {
            val array = runCatching { JSONArray(jsonBody) }.getOrNull()
            if (array != null) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) continue
                    val tag = obj.optString("tag_name")
                    if (!tag.startsWith("v2.")) continue

                    val assets = obj.optJSONArray("assets") ?: continue
                    var assetUrl: String? = null
                    var assetName: String? = null
                    var shaAssetUrl: String? = null
                    for (j in 0 until assets.length()) {
                        val asset = assets.optJSONObject(j) ?: continue
                        val name = asset.optString("name")
                        if (name == "opencode-linux-arm64.tar.gz") {
                            assetName = name
                            assetUrl = asset.optString("browser_download_url")
                        } else if (name.equals("SHA256SUMS", ignoreCase = true) ||
                            name.equals("checksums.txt", ignoreCase = true) ||
                            name == "opencode-linux-arm64.tar.gz.sha256"
                        ) {
                            shaAssetUrl = asset.optString("browser_download_url")
                        }
                    }

                    if (!assetUrl.isNullOrBlank() && !assetName.isNullOrBlank()) {
                        val expectedSha = shaAssetUrl?.let { url ->
                            runCatching { parseSha256ForFile(fetchTextWithRetry(url), assetName) }.getOrNull()
                        }
                        return OpenCodeRelease(tag, assetName, assetUrl, expectedSha)
                    }
                }
            }
        }

        appendLog("Using pinned OpenCode v2.4.3 release.")
        return OpenCodeRelease(
            tagName = "v2.4.3",
            assetName = "opencode-linux-arm64.tar.gz",
            downloadUrl = "https://github.com/anomalyco/opencode/releases/download/v2.4.3/opencode-linux-arm64.tar.gz",
            expectedSha256 = null,
        )
    }

    private fun parseSha256ForFile(sumsText: String, fileName: String): String? {
        for (line in sumsText.lineSequence()) {
            val parts = line.trim().split(Regex("""\s+"""))
            if (parts.isEmpty()) continue
            val hash = parts[0]
            if (!Regex("""^[0-9a-fA-F]{64}$""").matches(hash)) continue
            if (parts.size == 1 || parts.last().trimStart('*').endsWith(fileName)) {
                return hash
            }
        }
        return null
    }

    private suspend fun fetchTextWithRetry(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): String {
        var lastError: Throwable? = null
        repeat(3) { attempt ->
            try {
                val reqBuilder = Request.Builder().url(url).get()
                for ((k, v) in headers) reqBuilder.header(k, v)
                downloadHttpClient.newCall(reqBuilder.build()).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code} for $url")
                    }
                    return response.body?.string() ?: throw IOException("Empty response body for $url")
                }
            } catch (t: Throwable) {
                lastError = t
                if (attempt < 2) delay(1000L * (attempt + 1))
            }
        }
        throw IOException("Failed to fetch $url: ${lastError?.message}", lastError)
    }

    private suspend fun downloadWithRetry(
        url: String,
        destination: File,
        phase: LocalRuntimePhase,
        stepTitle: String,
        progressStart: Float,
        progressEnd: Float,
    ) {
        val partFile = File(destination.parentFile, "${destination.name}.part")
        var lastError: Throwable? = null

        repeat(3) { attempt ->
            if (attempt > 0) {
                appendLog("Retrying download (${attempt + 1}/3)...")
                delay(1500L * attempt)
            }
            try {
                val existingBytes = if (partFile.exists()) partFile.length() else 0L
                val reqBuilder = Request.Builder().url(url).get()
                if (existingBytes > 0L) {
                    reqBuilder.header("Range", "bytes=$existingBytes-")
                }

                downloadHttpClient.newCall(reqBuilder.build()).execute().use { response ->
                    if (response.code == 416) {
                        partFile.delete()
                        throw IOException("Partial download out of range; restarting cleanly")
                    }
                    val isPartial = response.code == 206
                    if (!response.isSuccessful && !isPartial) {
                        throw IOException("Download failed with HTTP ${response.code}")
                    }
                    val body = response.body ?: throw IOException("Empty download response")
                    val contentLength = body.contentLength()
                    val append = isPartial && existingBytes > 0L
                    val totalBytes = when {
                        contentLength <= 0L -> -1L
                        append -> existingBytes + contentLength
                        else -> contentLength
                    }

                    if (!append && partFile.exists()) partFile.delete()

                    var downloaded = if (append) existingBytes else 0L
                    var lastReportMs = 0L
                    var unsyncedBytes = 0L
                    body.byteStream().use { input ->
                        FileOutputStream(partFile, append).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                downloaded += read
                                unsyncedBytes += read
                                if (unsyncedBytes >= 512L * 1024L) {
                                    unsyncedBytes = 0L
                                    output.flush()
                                }
                                val now = System.currentTimeMillis()
                                if (now - lastReportMs >= 200L) {
                                    lastReportMs = now
                                    val fraction = if (totalBytes > 0L) {
                                        (downloaded.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
                                    } else {
                                        null
                                    }
                                    val mbRead = ((downloaded / (1024.0 * 1024.0)) * 10).roundToLong() / 10.0
                                    val detailText = if (totalBytes > 0L) {
                                        val mbTotal = ((totalBytes / (1024.0 * 1024.0)) * 10).roundToLong() / 10.0
                                        "$mbRead MB of $mbTotal MB"
                                    } else {
                                        "$mbRead MB downloaded"
                                    }
                                    _state.update {
                                        it.copy(
                                            phase = phase,
                                            stepTitle = stepTitle,
                                            detail = detailText,
                                            bytesDownloaded = downloaded,
                                            totalBytes = totalBytes.coerceAtLeast(0L),
                                            progress = fraction?.let { f -> progressStart + f * (progressEnd - progressStart) },
                                        )
                                    }
                                }
                            }
                            output.flush()
                            runCatching { output.fd.sync() }
                        }
                    }
                }

                if (destination.exists()) destination.delete()
                if (!partFile.renameTo(destination)) {
                    partFile.copyTo(destination, overwrite = true)
                    partFile.delete()
                }
                return
            } catch (t: Throwable) {
                lastError = t
                if (t is IOException && partFile.exists() && partFile.length() == 0L) {
                    partFile.delete()
                }
            }
        }
        throw IOException("Network download failed: ${lastError?.message}", lastError)
    }

    private fun ensureArm64Supported() {
        val abis = Build.SUPPORTED_ABIS.toList()
        if (abis.none { it.equals("arm64-v8a", ignoreCase = true) }) {
            throw IllegalStateException("Local runtime requires an arm64-v8a device (found: ${abis.joinToString()})")
        }
    }

    private fun ensureProotAvailable() {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val required = listOf("libproot.so", "libtalloc_2.so", "libproot-loader.so")
        val missing = required.filter { !File(nativeLibDir, it).exists() }
        if (missing.isNotEmpty()) {
            throw IllegalStateException("Bundled runtime libraries missing (${missing.joinToString()})")
        }
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sanitizeLogLine(line: String, secret: String): String =
        if (secret.isNotBlank() && line.contains(secret)) line.replace(secret, "********") else line

    private fun updateProgress(
        phase: LocalRuntimePhase,
        stepTitle: String,
        detail: String,
        progress: Float?,
    ) {
        _state.update {
            it.copy(
                phase = phase,
                stepTitle = stepTitle,
                detail = detail,
                progress = progress ?: it.progress,
                errorMessage = null,
            )
        }
    }

    private fun appendLog(line: String) {
        _state.update { current ->
            val updated = (current.terminalLines + line).takeLast(MAX_TERMINAL_LINES)
            current.copy(terminalLines = updated)
        }
    }

    internal interface SetupStepExecutor {
        suspend fun prepareRuntime(needRootfsSpace: Boolean, needPackageSpace: Boolean)
        suspend fun downloadRootfs(): RootfsRelease
        suspend fun verifyAndExtractRootfs(release: RootfsRelease)
        suspend fun configureRuntime()
        suspend fun installPackages()
        suspend fun installOpenCode(): String
        suspend fun configureCredentials()
    }

    internal sealed interface PortProbeResult {
        data object Free : PortProbeResult
        data class Healthy(val server: OpenCodeServer) : PortProbeResult
        data class Starting(val server: OpenCodeServer) : PortProbeResult
        data object Unauthorized : PortProbeResult
        data class Busy(val detail: String) : PortProbeResult
    }

    internal data class RootfsRelease(
        val fileName: String,
        val url: String,
        val sha256: String,
    )

    private data class OpenCodeRelease(
        val tagName: String,
        val assetName: String,
        val downloadUrl: String,
        val expectedSha256: String?,
    )

    companion object {
        private const val MAX_TERMINAL_LINES = 350
        private const val MAX_START_ATTEMPTS = 3

        private val CORE_INSTALL_STEPS = setOf(
            RuntimeInstallStep.PrepareRuntime,
            RuntimeInstallStep.DownloadRootfs,
            RuntimeInstallStep.VerifyAndExtractRootfs,
            RuntimeInstallStep.ConfigureRuntime,
            RuntimeInstallStep.InstallPackages,
            RuntimeInstallStep.InstallOpenCode,
            RuntimeInstallStep.ConfigureCredentials,
        )

        private val REQUIRED_UBUNTU_PACKAGES = listOf(
            "ca-certificates",
            "curl",
            "tar",
            "gzip",
            "xz-utils",
            "git",
            "bash",
            "coreutils",
            "procps",
            "ripgrep",
            "python3",
        )

        private val PROOT_UNSET_ENV_VARS = listOf(
            "LD_LIBRARY_PATH",
            "LD_PRELOAD",
            "BOOTCLASSPATH",
            "CLASSPATH",
            "ANDROID_DATA",
            "ANDROID_ROOT",
            "ANDROID_ART_ROOT",
            "TMPDIR",
            "PROOT_LOADER",
            "PROOT_LOADER_32",
            "PROOT_TMP_DIR",
            "PROOT_NO_SECCOMP",
        )
    }
}
