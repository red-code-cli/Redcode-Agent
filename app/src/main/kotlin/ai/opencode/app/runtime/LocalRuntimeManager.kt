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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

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
    private val supervisorLock = Any()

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
    private var keepServerAlive: Boolean = false

    @Volatile
    private var supervisorJob: Job? = null

    @Volatile
    private var activeSetupJob: Deferred<Result<OpenCodeServer>>? = null

    private val setupJobLock = Any()

    private val serverBaseUrl: String
        get() = "http://$LOCAL_SERVER_HOST:$serverPort"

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

    private val runtimeStagingDir: File
        get() = File(filesBaseDir, "ubuntu-rootfs.staging")

    private val runtimeMetaDir: File
        get() = File(filesBaseDir, "redcode-runtime").apply { mkdirs() }

    private val runtimeVersionFile: File
        get() = File(runtimeMetaDir, "runtimeVersion")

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

    private val legacyReadyMarkerFile: File
        get() = File(runtimeRootDir, ".opencode-runtime-v1.ready")

    private val legacyUpstreamOpenCodeMarkerFile: File
        get() = File(runtimeRootDir, "usr/local/bin/.opencode-upstream-v1")

    private val redcodeBinaryFile: File
        get() = File(runtimeRootDir, "usr/local/bin/redcode")

    private val legacyOpenCodeBinaryFile: File
        get() = File(runtimeRootDir, "usr/local/bin/opencode")

    private fun resolvedCliBinary(root: File = runtimeRootDir): File =
        File(root, "usr/local/bin/redcode")

    private fun ensureRealRedcodeBinary(root: File = runtimeRootDir) {
        val target = File(root, "usr/local/bin/redcode")
        if (target.isFile && target.length() > 1_000_000L) {
            val legacyUpstream = File(root, "usr/local/bin/opencode")
            val legacyMarker = File(root, "usr/local/bin/.opencode-upstream-v1")
            if (legacyMarker.exists()) {
                runCatching { legacyMarker.delete() }
            }
            val legacySymlink = runCatching { java.nio.file.Files.isSymbolicLink(legacyUpstream.toPath()) }.getOrDefault(false)
            if (legacyUpstream.exists() || legacySymlink) {
                runCatching { legacyUpstream.delete() }
            }
        }
        markBinaryExecutable(target)
    }

    private fun markBinaryExecutable(file: File) {
        if (!file.exists()) return
        file.setExecutable(true, false)
        runCatching { Os.chmod(file.absolutePath, 493) }
    }

    private val pidFile: File
        get() = File(runtimeRootDir, "tmp/redcode-server.pid")

    override fun isSetupComplete(): Boolean {
        val state = readInstallState()
        val setupFlag = isSetupFlagSet() || CORE_INSTALL_STEPS.all { it in state.completedSteps }
        return setupFlag && hasInstalledRuntimeOnDisk()
    }

    override fun hasInstalledRuntimeOnDisk(): Boolean =
        isRootfsIntact() &&
            resolvedCliBinary().exists() &&
            (readyMarkerFile.exists() || legacyReadyMarkerFile.exists() || RuntimeInstallStep.InstallOpenCode in readInstallState().completedSteps)

    override fun isRedcodeCliInstalled(): Boolean =
        redcodeBinaryFile.exists() &&
            !legacyUpstreamOpenCodeMarkerFile.exists()

    override fun needsBundledUpgrade(): Boolean {
        if (!hasInstalledRuntimeOnDisk()) return false
        val stamped = readInstalledRuntimeVersion()
        return stamped != BundledRuntimeSource.BUNDLED_RUNTIME_VERSION
    }

    override fun runtimeRootDirectory(): File = runtimeRootDir

    override suspend fun runGuestShell(
        script: String,
        onOutputLine: (String) -> Unit,
    ): Result<String> = withContext(Dispatchers.IO) {
        var process: Process? = null
        try {
            if (!isRootfsIntact()) {
                return@withContext Result.failure(IllegalStateException("Workspace environment is not initialized yet."))
            }
            ensureArm64Supported()
            ensureProotAvailable()
            prootTmpDir.mkdirs()
            configureUbuntuEnvironment()

            val builder = ProcessBuilder(buildProotCommand(listOf("/bin/bash", "-lc", script)))
            builder.redirectErrorStream(true)
            applyProotHostEnvironment(builder.environment(), password = null)

            process = builder.start()
            val tail = ArrayDeque<String>(40)
            val readerJob = scope.launch {
                runCatching {
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            val trimmed = line.trim()
                            if (trimmed.isNotEmpty()) {
                                synchronized(tail) {
                                    if (tail.size >= 40) tail.removeFirst()
                                    tail.addLast(trimmed)
                                }
                                onOutputLine(trimmed)
                            }
                        }
                    }
                }
            }

            val finished = process.waitFor(20, TimeUnit.MINUTES)
            if (!finished) {
                terminateProcessHandle(process)
                runCatching { readerJob.cancel() }
                return@withContext Result.failure(IllegalStateException("Command timed out."))
            }
            runCatching { readerJob.join() }
            val code = process.exitValue()
            val output = synchronized(tail) { tail.joinToString("\n") }
            if (code == 0) {
                Result.success(output)
            } else {
                val reason = synchronized(tail) {
                    tail.lastOrNull {
                        it.startsWith("E:") || it.contains("error", ignoreCase = true) || it.contains("failed", ignoreCase = true)
                    } ?: tail.lastOrNull()
                }
                Result.failure(IllegalStateException(reason ?: "Command failed (exit $code)."))
            }
        } catch (t: CancellationException) {
            terminateProcessHandle(process)
            throw t
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override fun resolveHostFile(serverPath: String): File? {
        val trimmed = serverPath.trim()
        if (trimmed.isEmpty()) return null
        val normalized = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        if (normalized.split('/').any { it == ".." }) return null
        val rootCanonical = runtimeRootDir.canonicalFile
        val candidate = File(rootCanonical, normalized.removePrefix("/")).canonicalFile
        val rootPath = rootCanonical.path
        if (candidate.path != rootPath && !candidate.path.startsWith("$rootPath${File.separator}")) {
            return null
        }
        return candidate
    }

    override suspend fun restartServer(): Result<Unit> = withContext(Dispatchers.IO) {
        stopServer()
        startServerIfReady().map {}
    }

    override fun installedCliVersion(): String {
        val stored = runCatching { sharedStore.reference(LocalRuntimeKeys.opencodeVersion).value }.getOrDefault("").trim()
        return stored.ifEmpty { BundledRuntimeSource.PINNED_OPENCODE_VERSION }
    }

    override suspend fun installCliBinaryAndRestart(stagedBinary: File, newVersion: String): Result<Unit> = withContext(Dispatchers.IO) {
        operationMutex.withLock {
            runCatching {
                stopServerForUpgradeLocked()
                val targetBin = redcodeBinaryFile
                targetBin.parentFile?.mkdirs()
                val isSymlink = runCatching { java.nio.file.Files.isSymbolicLink(targetBin.toPath()) }.getOrDefault(false)
                if (isSymlink) {
                    targetBin.delete()
                }
                val tmpBin = File(targetBin.parentFile, "redcode.new.${System.nanoTime()}")
                stagedBinary.copyTo(tmpBin, overwrite = true)
                markBinaryExecutable(tmpBin)
                if (targetBin.exists() && !tmpBin.renameTo(targetBin)) {
                    tmpBin.copyTo(targetBin, overwrite = true)
                    tmpBin.delete()
                }
                markBinaryExecutable(targetBin)
                runCatching { legacyOpenCodeBinaryFile.delete() }
                runCatching { legacyUpstreamOpenCodeMarkerFile.delete() }
                val cleanTag = if (newVersion.startsWith("v") || newVersion.startsWith("V")) newVersion else "v$newVersion"
                sharedStore.reference(LocalRuntimeKeys.opencodeVersion).set(cleanTag)
                sharedStore.flush()
                updateInstallState { it.copy(opencodeVersion = cleanTag) }
                _state.update { it.copy(opencodeVersion = cleanTag) }
            }.mapCatching {
                startServerLocked()
                Unit
            }
        }
    }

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
                                        opencodeVersion = installState.opencodeVersion.ifBlank { BundledRuntimeSource.PINNED_OPENCODE_VERSION },
                                    )
                                }

                                if (!isSetupComplete()) {
                                    performResumableSetupLocked()
                                } else if (needsBundledUpgrade()) {
                                    upgradeSystemFilesLocked()
                                }

                                val server = startServerLocked()
                                markStepCompleted(RuntimeInstallStep.StartServer)
                                sharedStore.reference(LocalRuntimeKeys.setupComplete).set(true)
                                sharedStore.flush()
                                server
                            }.onFailure { error ->
                                val readable = error.message ?: error.javaClass.simpleName
                                AppLog.app.error { "local runtime setup/start failed: $readable" }
                                _state.update {
                                    it.copy(
                                        phase = LocalRuntimePhase.Failed,
                                        stepTitle = "Could not prepare Redcode",
                                        detail = "",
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
                    throw IllegalStateException("Local runtime is not extracted yet")
                }
                if (needsBundledUpgrade()) {
                    upgradeSystemFilesLocked()
                }
                val server = startServerLocked()
                markStepCompleted(RuntimeInstallStep.StartServer)
                sharedStore.reference(LocalRuntimeKeys.setupComplete).set(true)
                sharedStore.flush()
                server
            }.onFailure { error ->
                val readable = error.message ?: error.javaClass.simpleName
                AppLog.app.error { "local server auto-start failed: $readable" }
            }
        }
    }

    override fun stopServer() {
        keepServerAlive = false
        synchronized(supervisorLock) {
            supervisorJob?.cancel()
            supervisorJob = null
        }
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

        // Step 1: Prepare local storage & native libraries
        if (RuntimeInstallStep.PrepareRuntime !in installState.completedSteps) {
            beginStep(
                step = RuntimeInstallStep.PrepareRuntime,
                phase = LocalRuntimePhase.CheckingEnvironment,
                detail = "",
            )
            stepExecutor.prepareRuntime(needRootfsSpace = !isRootfsIntact(), needPackageSpace = !packagesMarkerFile.exists())
            installState = markStepCompleted(RuntimeInstallStep.PrepareRuntime)
        }

        // Step 2 & 3: Atomic extraction of bundled rootfs + pinned OpenCode + Python + tools
        if (!isRootfsIntact() || RuntimeInstallStep.VerifyAndExtractRootfs !in installState.completedSteps) {
            beginStep(
                step = RuntimeInstallStep.VerifyAndExtractRootfs,
                phase = LocalRuntimePhase.ExtractingRootfs,
                detail = "",
            )
            stepExecutor.extractBundledRootfs()
            installState = updateInstallState {
                it.copy(
                    completedSteps = it.completedSteps +
                        RuntimeInstallStep.DownloadRootfs +
                        RuntimeInstallStep.VerifyAndExtractRootfs,
                    currentStep = null,
                )
            }
        } else {
            installState = markStepCompleted(RuntimeInstallStep.DownloadRootfs)
        }

        // Step 4: Configure runtime networking & Python MCP bridge
        if (RuntimeInstallStep.ConfigureRuntime !in installState.completedSteps || !isRuntimeConfigIntact()) {
            beginStep(
                step = RuntimeInstallStep.ConfigureRuntime,
                phase = LocalRuntimePhase.ConfiguringUbuntu,
                detail = "",
            )
            stepExecutor.configureRuntime()
            installState = markStepCompleted(RuntimeInstallStep.ConfigureRuntime)
        }

        // Step 5: Verify bundled system packages
        if (RuntimeInstallStep.InstallPackages !in installState.completedSteps || !areCorePackageBinariesPresent()) {
            beginStep(
                step = RuntimeInstallStep.InstallPackages,
                phase = LocalRuntimePhase.InstallingPackages,
                detail = "",
            )
            stepExecutor.verifyPackages()
            packagesMarkerFile.writeText("packages-v1\n")
            installState = markStepCompleted(RuntimeInstallStep.InstallPackages)
        }

        // Step 6: Verify pinned OpenCode binary
        if (RuntimeInstallStep.InstallOpenCode !in installState.completedSteps || !resolvedCliBinary().exists()) {
            beginStep(
                step = RuntimeInstallStep.InstallOpenCode,
                phase = LocalRuntimePhase.InstallingOpenCode,
                detail = "",
            )
            val version = stepExecutor.verifyOrInstallBundledOpenCode()
            sharedStore.reference(LocalRuntimeKeys.opencodeVersion).set(version)
            installState = updateInstallState {
                it.copy(
                    opencodeVersion = version,
                    runtimeVersion = BundledRuntimeSource.BUNDLED_RUNTIME_VERSION,
                    completedSteps = it.completedSteps + RuntimeInstallStep.InstallOpenCode,
                    currentStep = null,
                )
            }
            _state.update { it.copy(opencodeVersion = version) }
        }

        // Step 7: Configure credentials
        if (RuntimeInstallStep.ConfigureCredentials !in installState.completedSteps ||
            sharedStore.reference(LocalRuntimeKeys.serverPassword).value.isBlank()
        ) {
            beginStep(
                step = RuntimeInstallStep.ConfigureCredentials,
                phase = LocalRuntimePhase.ConfiguringServer,
                detail = "",
            )
            stepExecutor.configureCredentials()
            installState = markStepCompleted(RuntimeInstallStep.ConfigureCredentials)
        }

        readyMarkerFile.writeText("ready-v1\n")
        writeRuntimeVersionStamp(BundledRuntimeSource.BUNDLED_RUNTIME_VERSION)
        sharedStore.reference(LocalRuntimeKeys.setupComplete).set(true)
        sharedStore.flush()
        AppLog.app.info { "Bundled Ubuntu runtime + Redcode verified offline" }
    }

    /**
     * Updates system directories (`bin`, `lib`, `usr`, `etc`, `opt`, `sbin`, `var`) when a newer
     * app version bundles a newer runtime, without ever deleting or overwriting user data in
     * `ubuntu-rootfs/root/`.
     */
    internal suspend fun upgradeSystemFilesLocked(stepExecutor: SetupStepExecutor = defaultSetupStepExecutor()) {
        runCatching {
            AppLog.app.info { "Upgrading bundled system files to ${BundledRuntimeSource.BUNDLED_RUNTIME_VERSION}" }
            stopServerForUpgradeLocked()
            stepExecutor.upgradeSystemOnly()
            configureUbuntuEnvironment()
            val cliVer = stepExecutor.verifyOrInstallBundledOpenCode()
            readyMarkerFile.writeText("ready-v1\n")
            packagesMarkerFile.writeText("packages-v1\n")
            writeRuntimeVersionStamp(BundledRuntimeSource.BUNDLED_RUNTIME_VERSION)
            sharedStore.reference(LocalRuntimeKeys.opencodeVersion).set(cliVer)
            sharedStore.flush()
        }.onFailure { err ->
            AppLog.app.error { "system runtime upgrade failed (${err.javaClass.simpleName}): ${err.message}" }
            if (!redcodeBinaryFile.exists()) {
                runCatching { readyMarkerFile.delete() }
                runCatching { legacyReadyMarkerFile.delete() }
                runCatching { sharedStore.reference(LocalRuntimeKeys.setupComplete).set(false) }
            }
        }
    }

    private fun stopServerForUpgradeLocked() {
        val process = serverProcess
        serverProcess = null
        terminateProcessHandle(process)
        terminateOwnedProcesses()
        runCatching { pidFile.delete() }
    }

    internal suspend fun tryReuseOrWaitExistingServer(existingVersion: String = ""): OpenCodeServer? {
        return when (val initialProbe = probePort()) {
            is PortProbeResult.Healthy -> markServerReady(initialProbe.server, existingVersion)
            is PortProbeResult.Starting -> waitForStartingServer(timeoutMs = 25_000L)?.let {
                markServerReady(it, existingVersion)
            }
            PortProbeResult.Unauthorized, is PortProbeResult.Busy, PortProbeResult.Free -> null
        }
    }

    private suspend fun startServerLocked(): OpenCodeServer {
        val existingVersion = runCatching { sharedStore.reference(LocalRuntimeKeys.opencodeVersion).value }
            .getOrDefault(BundledRuntimeSource.PINNED_OPENCODE_VERSION)
        beginStep(
            step = RuntimeInstallStep.StartServer,
            phase = LocalRuntimePhase.StartingServer,
            detail = "",
        )

        tryReuseOrWaitExistingServer(existingVersion)?.let {
            keepServerAlive = true
            ensureSupervisorRunning()
            return it
        }

        val beforeRecovery = probePort()
        if (beforeRecovery is PortProbeResult.Unauthorized || beforeRecovery is PortProbeResult.Busy) {
            val owned = hasOwnedServerProcesses()
            if (!owned) {
                throw IllegalStateException("Local port $serverPort is occupied by another process")
            }
        }

        val recovered = recoverOwnedPortForLaunch()
        if (recovered is PortProbeResult.Healthy) {
            keepServerAlive = true
            ensureSupervisorRunning()
            return markServerReady(recovered.server, existingVersion)
        }
        if (recovered is PortProbeResult.Unauthorized || recovered is PortProbeResult.Busy) {
            throw IllegalStateException("Local port $serverPort is unavailable")
        }

        ensureArm64Supported()
        ensureProotAvailable()

        val password = getOrCreateServerPassword()
        var lastError: Throwable? = null

        repeat(MAX_START_ATTEMPTS) { attempt ->
            if (attempt > 0) {
                val probeAfterClean = recoverOwnedPortForLaunch()
                if (probeAfterClean is PortProbeResult.Healthy) {
                    keepServerAlive = true
                    ensureSupervisorRunning()
                    return markServerReady(probeAfterClean.server, existingVersion)
                }
                delay(750L)
            }

            tryReuseOrWaitExistingServer(existingVersion)?.let {
                keepServerAlive = true
                ensureSupervisorRunning()
                return it
            }

            val result = launchAndVerifyProcess(password = password, existingVersion = existingVersion)
            if (result.isSuccess) {
                keepServerAlive = true
                ensureSupervisorRunning()
                return result.getOrThrow()
            }
            lastError = result.exceptionOrNull()
        }

        throw IllegalStateException(
            lastError?.message ?: "Could not start local server on port $serverPort",
            lastError,
        )
    }

    private fun ensureSupervisorRunning() {
        synchronized(supervisorLock) {
            if (supervisorJob?.isActive == true) return
            supervisorJob = scope.launch {
                var backoffMs = 1_500L
                while (isActive && keepServerAlive) {
                    delay(4_000L)
                    if (!keepServerAlive) break
                    val proc = serverProcess
                    val crashed = proc != null && !proc.isAlive
                    val unhealthy = crashed || !isTcpPortOpen(LOCAL_SERVER_HOST, serverPort)
                    if (unhealthy && hasInstalledRuntimeOnDisk()) {
                        AppLog.app.info { "local server stopped unexpectedly; restarting quietly" }
                        val res = startServerIfReady()
                        if (res.isSuccess) {
                            backoffMs = 1_500L
                        } else {
                            delay(backoffMs)
                            backoffMs = (backoffMs * 2).coerceAtMost(15_000L)
                        }
                    } else {
                        backoffMs = 1_500L
                    }
                }
            }
        }
    }

    private suspend fun launchAndVerifyProcess(
        password: String,
        existingVersion: String,
    ): Result<OpenCodeServer> = runCatching {
        runCatching { pidFile.delete() }
        ensureRealRedcodeBinary()
        val guestCmd = listOf(
            "/bin/sh",
            "-c",
            "echo \$\$ > /tmp/redcode-server.pid && exec /usr/local/bin/redcode serve --hostname $LOCAL_SERVER_HOST --port $serverPort",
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
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (System.nanoTime() < deadlineNanos) {
            if (!process.isAlive) {
                delay(150)
                val exitCode = process.exitValue()
                val tail = synchronized(recentLines) { recentLines.takeLast(3).joinToString(" | ") }
                throw IllegalStateException("Server exited (code $exitCode): $tail")
            }
            when (val probe = probePort()) {
                is PortProbeResult.Healthy -> {
                    return@runCatching markServerReady(probe.server, existingVersion)
                }
                is PortProbeResult.Starting -> unauthorizedStreak = 0
                PortProbeResult.Unauthorized -> {
                    unauthorizedStreak++
                    if (unauthorizedStreak >= 4) {
                        readerJob.cancel()
                        stopServer()
                        throw IllegalStateException("Server rejected credentials")
                    }
                }
                else -> unauthorizedStreak = 0
            }
            delay(250)
        }

        readerJob.cancel()
        stopServer()
        throw IllegalStateException("Timed out waiting for local server health check")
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
        terminateOwnedProcesses()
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
            runtimeMetaDir.mkdirs()
            prootTmpDir.mkdirs()
            val minFreeBytes = if (needRootfsSpace) 650L * 1024L * 1024L else 64L * 1024L * 1024L
            validateDiskSpace(minFreeBytes)
        }

        override suspend fun extractBundledRootfs() {
            validateDiskSpace(650L * 1024L * 1024L)
            val existingUserHome = File(runtimeRootDir, "root")
            val hadExistingRootfs = runtimeRootDir.exists()

            // Clean any interrupted partial staging directory and extract atomically into staging.
            if (runtimeStagingDir.exists()) {
                runtimeStagingDir.deleteRecursively()
            }
            runtimeStagingDir.mkdirs()

            val archive = BundledRuntimeSource(context).openRootfsArchive()
            val base = stepBaseProgress(RuntimeInstallStep.VerifyAndExtractRootfs)
            val span = 0.78f - base
            archive.stream.use { input ->
                TarExtractor.extractTarGz(input, archive.totalBytes, runtimeStagingDir) { readBytes, totalBytes ->
                    val frac = (readBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
                    _state.update {
                        it.copy(
                            phase = LocalRuntimePhase.ExtractingRootfs,
                            stepTitle = RuntimeInstallStep.VerifyAndExtractRootfs.title,
                            progress = base + frac * span,
                            detail = "",
                        )
                    }
                }
            }

            val stagedCli = resolvedCliBinary(runtimeStagingDir)
            if (!File(runtimeStagingDir, "bin/bash").exists() ||
                !File(runtimeStagingDir, "etc/os-release").exists() ||
                !stagedCli.exists()
            ) {
                runtimeStagingDir.deleteRecursively()
                throw IllegalStateException("Bundled runtime archive incomplete")
            }

            ensureRealRedcodeBinary(runtimeStagingDir)
            File(runtimeStagingDir, ".rootfs-extracted.ok").writeText("ubuntu-24.04-arm64\n")
            File(runtimeStagingDir, ".ubuntu-packages.ok").writeText("packages-v1\n")

            if (!hadExistingRootfs) {
                if (!runtimeStagingDir.renameTo(runtimeRootDir)) {
                    throw IllegalStateException("Could not finalize runtime directory")
                }
            } else {
                // Preserve any existing user data under ubuntu-rootfs/root while repairing/updating system dirs.
                replaceSystemDirsFromStaging(staging = runtimeStagingDir, target = runtimeRootDir)
                if (existingUserHome.exists()) {
                    File(runtimeRootDir, "root").mkdirs()
                }
                runtimeStagingDir.deleteRecursively()
            }
        }

        override fun upgradeSystemOnly() {
            if (runtimeStagingDir.exists()) runtimeStagingDir.deleteRecursively()
            runtimeStagingDir.mkdirs()
            val archive = BundledRuntimeSource(context).openRootfsArchive()
            archive.stream.use { input ->
                TarExtractor.extractTarGz(input, archive.totalBytes, runtimeStagingDir)
            }
            val stagedCli = resolvedCliBinary(runtimeStagingDir)
            if (!File(runtimeStagingDir, "bin/bash").exists() || !stagedCli.exists()) {
                runtimeStagingDir.deleteRecursively()
                throw IllegalStateException("Staged upgrade incomplete")
            }
            ensureRealRedcodeBinary(runtimeStagingDir)
            replaceSystemDirsFromStaging(staging = runtimeStagingDir, target = runtimeRootDir)
            File(runtimeRootDir, ".rootfs-extracted.ok").writeText("ubuntu-24.04-arm64\n")
            runtimeStagingDir.deleteRecursively()
        }

        override suspend fun configureRuntime() {
            configureUbuntuEnvironment()
        }

        override suspend fun verifyPackages() {
            if (!areCorePackageBinariesPresent()) {
                throw IllegalStateException("Required bundled tools missing")
            }
        }

        override suspend fun verifyOrInstallBundledOpenCode(): String {
            ensureRealRedcodeBinary()
            if (!redcodeBinaryFile.exists()) {
                throw IllegalStateException("Redcode runtime binary missing")
            }
            markBinaryExecutable(redcodeBinaryFile)
            return BundledRuntimeSource.PINNED_REDCODE_VERSION
        }

        override suspend fun configureCredentials() {
            getOrCreateServerPassword()
        }
    }

    private fun replaceSystemDirsFromStaging(staging: File, target: File) {
        target.mkdirs()
        for (dirName in SYSTEM_DIRS_TO_REPLACE) {
            val src = File(staging, dirName)
            if (!src.exists()) continue
            val dst = File(target, dirName)
            val backup = File(target, "$dirName.old")
            if (backup.exists()) backup.deleteRecursively()
            if (dst.exists()) {
                if (!dst.renameTo(backup)) {
                    dst.deleteRecursively()
                }
            }
            if (src.renameTo(dst)) {
                if (backup.exists()) backup.deleteRecursively()
            } else {
                src.copyRecursively(dst, overwrite = true)
                if (backup.exists()) backup.deleteRecursively()
            }
        }
    }

    private fun validateDiskSpace(minRequiredBytes: Long) {
        val availableBytes = runCatching {
            StatFs(filesBaseDir.apply { mkdirs() }.absolutePath).availableBytes
        }.getOrNull() ?: return
        if (availableBytes < minRequiredBytes) {
            val availMb = availableBytes / (1024 * 1024)
            val reqMb = minRequiredBytes / (1024 * 1024)
            throw IllegalStateException("Low storage space: ${availMb} MB available, ${reqMb} MB required.")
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
            File(runtimeRootDir, "etc/apt/apt.conf.d/99redcode").exists() &&
            File(runtimeRootDir, "opt/redcode-mcp/redcode_mcp_bridge.py").exists()

    private fun areCorePackageBinariesPresent(): Boolean =
        File(runtimeRootDir, "usr/bin/curl").exists() &&
            File(runtimeRootDir, "usr/bin/git").exists() &&
            File(runtimeRootDir, "usr/bin/rg").exists() &&
            File(runtimeRootDir, "usr/bin/python3").exists()

    private fun readInstalledRuntimeVersion(): String {
        val fileVal = runCatching { runtimeVersionFile.takeIf { it.exists() }?.readText()?.trim() }.getOrNull()
        if (!fileVal.isNullOrBlank()) return fileVal
        return runCatching { sharedStore.reference(LocalRuntimeKeys.runtimeVersion).value }.getOrDefault("")
    }

    private fun writeRuntimeVersionStamp(version: String) {
        runtimeMetaDir.mkdirs()
        val tmp = File(runtimeMetaDir, "runtimeVersion.tmp")
        tmp.writeText("$version\n")
        if (runtimeVersionFile.exists()) runtimeVersionFile.delete()
        if (!tmp.renameTo(runtimeVersionFile)) {
            tmp.copyTo(runtimeVersionFile, overwrite = true)
            tmp.delete()
        }
        runCatching {
            sharedStore.reference(LocalRuntimeKeys.runtimeVersion).set(version)
            sharedStore.flush()
        }
    }

    private fun syncInstallStateWithDisk(current: RuntimeInstallState): RuntimeInstallState {
        val repaired = current.completedSteps.toMutableSet()
        if (RuntimeInstallStep.VerifyAndExtractRootfs in repaired && !isRootfsIntact()) {
            repaired.remove(RuntimeInstallStep.VerifyAndExtractRootfs)
            repaired.remove(RuntimeInstallStep.ConfigureRuntime)
            repaired.remove(RuntimeInstallStep.InstallPackages)
            repaired.remove(RuntimeInstallStep.InstallOpenCode)
        }
        if (RuntimeInstallStep.InstallPackages in repaired && !areCorePackageBinariesPresent()) {
            repaired.remove(RuntimeInstallStep.InstallPackages)
        }
        if (RuntimeInstallStep.InstallOpenCode in repaired && !resolvedCliBinary().exists()) {
            repaired.remove(RuntimeInstallStep.InstallOpenCode)
        }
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
                    ((normalized.contains("/usr/local/bin/redcode") || normalized.contains("/usr/local/bin/opencode")) && normalized.contains("serve"))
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
                AndroidProcess.sendSignal(pid, 15)
                true
            }.getOrDefault(false)
            if (sentTerm) killed++
        }
        if (killed > 0) {
            runCatching { Thread.sleep(450) }
            for (pid in targetPids) {
                if (File("/proc/$pid").exists()) {
                    runCatching { AndroidProcess.killProcess(pid) }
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
        val dirs = listOf(
            "tmp",
            "root",
            "root/.config/redcode",
            "root/.config/redcode/skills",
            "root/.config/redcode/plugins",
            "root/.local/share/redcode",
            "root/.cache/redcode",
            "workspace",
            "dev/shm",
            "proc",
            "sys",
            "sdcard",
            "etc/apt/apt.conf.d",
            "usr/local/bin",
            "opt/redcode-mcp",
        )
        for (rel in dirs) {
            File(runtimeRootDir, rel).mkdirs()
        }
        migrateLegacyOpenCodeConfigToRedcode()
        val tmpDir = File(runtimeRootDir, "tmp")
        runCatching { Os.chmod(tmpDir.absolutePath, 1023) }

        File(runtimeRootDir, "etc/resolv.conf").writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\nnameserver 9.9.9.9\n")

        val hosts = File(runtimeRootDir, "etc/hosts")
        if (!hosts.exists() || !hosts.readText().contains("localhost")) {
            hosts.writeText("127.0.0.1 localhost\n::1 localhost\n")
        }

        File(runtimeRootDir, "etc/apt/apt.conf.d/99redcode").writeText(
            """
            APT::Sandbox::User "root";
            Acquire::Retries "3";
            Acquire::http::Timeout "30";
            Acquire::https::Timeout "30";
            DPkg::Options { "--force-confdef"; "--force-confold"; };
            """.trimIndent() + "\n",
        )
        runCatching { File(runtimeRootDir, "etc/apt/apt.conf.d/99opencode").delete() }
        val profileTools = File(runtimeRootDir, "etc/profile.d/redcode-tools.sh")
        profileTools.parentFile?.mkdirs()
        if (!profileTools.exists()) {
            profileTools.writeText(
                "export PATH=\"/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\"\n",
            )
        }
    }

    /** Migrates any prior `~/.config/opencode` config, skills, or plugins cleanly into `~/.config/redcode`. */
    private fun migrateLegacyOpenCodeConfigToRedcode() {
        runCatching {
            val legacyDir = File(runtimeRootDir, "root/.config/opencode")
            if (!legacyDir.isDirectory) return@runCatching
            val redcodeDir = File(runtimeRootDir, "root/.config/redcode").apply { mkdirs() }
            val hasRedcodeCfg = listOf("redcode.json", "redcode.jsonc").any { File(redcodeDir, it).exists() }
            if (!hasRedcodeCfg) {
                val legacyCfg = listOf("opencode.json", "opencode.jsonc")
                    .map { File(legacyDir, it) }
                    .firstOrNull { it.isFile }
                legacyCfg?.copyTo(File(redcodeDir, "redcode.${legacyCfg.extension}"), overwrite = false)
            }
            for (sub in listOf("skills", "plugins", "node_modules")) {
                val legacySub = File(legacyDir, sub)
                if (!legacySub.exists()) continue
                val redcodeSub = File(redcodeDir, sub).apply { mkdirs() }
                legacySub.listFiles()?.forEach { src ->
                    val dst = File(redcodeSub, src.name)
                    if (!dst.exists()) src.copyRecursively(dst, overwrite = false)
                }
            }
            for (pkgFile in listOf("package.json", "package-lock.json")) {
                val src = File(legacyDir, pkgFile)
                val dst = File(redcodeDir, pkgFile)
                if (src.isFile && !dst.exists()) src.copyTo(dst, overwrite = false)
            }
        }
    }

    private fun buildProotEnvLibDir(): String =
        nativeLibDirOverride?.absolutePath ?: context.applicationInfo.nativeLibraryDir

    internal fun buildProotCommand(guestArgs: List<String>): List<String> {
        val nativeLibDir = buildProotEnvLibDir()
        val prootBin = File(nativeLibDir, "libproot.so")
        val tmpBind = File(runtimeRootDir, "tmp").apply { mkdirs() }
        val shmBind = File(runtimeRootDir, "dev/shm").apply { mkdirs() }

        val cmd = ArrayList<String>(48 + guestArgs.size)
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
        for (unsetVar in PROOT_UNSET_ENV_VARS) {
            cmd += "-u"
            cmd += unsetVar
        }
        cmd += "HOME=/root"
        cmd += "USER=root"
        cmd += "XDG_CONFIG_HOME=/root/.config"
        cmd += "XDG_DATA_HOME=/root/.local/share"
        cmd += "XDG_CACHE_HOME=/root/.cache"
        cmd += "REDCODE_CONFIG_DIR=/root/.config/redcode"
        cmd += "BASH_ENV=/etc/profile.d/redcode-tools.sh"
        cmd += buildGuestPathEnv()
        if (File(runtimeRootDir, "usr/lib/android-sdk").isDirectory) {
            cmd += "ANDROID_HOME=/usr/lib/android-sdk"
            cmd += "ANDROID_SDK_ROOT=/usr/lib/android-sdk"
        }
        val jdk17 = File(runtimeRootDir, "usr/lib/jvm/java-17-openjdk-arm64")
        val jdk21 = File(runtimeRootDir, "usr/lib/jvm/java-21-openjdk-arm64")
        when {
            jdk21.isDirectory -> cmd += "JAVA_HOME=/usr/lib/jvm/java-21-openjdk-arm64"
            jdk17.isDirectory -> cmd += "JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64"
        }
        cmd += "TERM=xterm-256color"
        cmd += "LANG=C.UTF-8"
        cmd += "OPENCODE_FILEWATCHER_DISABLE=1"
        cmd.addAll(guestArgs)
        return cmd
    }

    private fun buildGuestPathEnv(): String {
        val parts = mutableListOf(
            "/usr/local/sbin",
            "/usr/local/bin",
            "/usr/sbin",
            "/usr/bin",
            "/sbin",
            "/bin",
        )
        if (File(runtimeRootDir, "usr/lib/android-sdk/platform-tools").isDirectory) {
            parts += "/usr/lib/android-sdk/platform-tools"
        }
        if (File(runtimeRootDir, "usr/lib/android-sdk/build-tools").isDirectory) {
            parts += "/usr/lib/android-sdk/build-tools/debian"
        }
        if (File(runtimeRootDir, "root/.cargo/bin").isDirectory) {
            parts += "/root/.cargo/bin"
        }
        if (File(runtimeRootDir, "root/go/bin").isDirectory) {
            parts += "/root/go/bin"
        }
        if (File(runtimeRootDir, "root/.local/bin").isDirectory) {
            parts += "/root/.local/bin"
        }
        return "PATH=${parts.joinToString(":")}"
    }

    internal fun applyProotHostEnvironment(env: MutableMap<String, String>, password: String?) {
        val nativeLibDir = buildProotEnvLibDir()
        env["LD_LIBRARY_PATH"] = nativeLibDir
        env["PROOT_LOADER"] = File(nativeLibDir, "libproot-loader.so").absolutePath
        env["PROOT_LOADER_32"] = File(nativeLibDir, "libproot-loader32.so").absolutePath
        env["PROOT_TMP_DIR"] = prootTmpDir.apply { mkdirs() }.absolutePath
        env["PROOT_NO_SECCOMP"] = "1"
        if (!password.isNullOrBlank()) {
            env["REDCODE_SERVER_PASSWORD"] = password
            env["REDCODE_PASSWORD"] = password
            env["OPENCODE_SERVER_PASSWORD"] = password
            env["OPENCODE_PASSWORD"] = password
        }
    }

    private fun ensureArm64Supported() {
        val abis = Build.SUPPORTED_ABIS.toList()
        if (abis.none { it.equals("arm64-v8a", ignoreCase = true) }) {
            throw IllegalStateException("Local runtime requires an arm64-v8a device")
        }
    }

    private fun ensureProotAvailable() {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val required = listOf("libproot.so", "libtalloc_2.so", "libproot-loader.so")
        val missing = required.filter { !File(nativeLibDir, it).exists() }
        if (missing.isNotEmpty()) {
            throw IllegalStateException("Bundled runtime libraries missing")
        }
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
        suspend fun extractBundledRootfs()
        fun upgradeSystemOnly() {}
        suspend fun configureRuntime()
        suspend fun verifyPackages()
        suspend fun verifyOrInstallBundledOpenCode(): String
        suspend fun configureCredentials()
    }

    internal sealed interface PortProbeResult {
        data object Free : PortProbeResult
        data class Healthy(val server: OpenCodeServer) : PortProbeResult
        data class Starting(val server: OpenCodeServer) : PortProbeResult
        data object Unauthorized : PortProbeResult
        data class Busy(val detail: String) : PortProbeResult
    }

    companion object {
        private const val MAX_TERMINAL_LINES = 350
        private const val MAX_START_ATTEMPTS = 3

        private val SYSTEM_DIRS_TO_REPLACE = listOf("bin", "etc", "lib", "lib64", "opt", "sbin", "usr", "var")

        private val CORE_INSTALL_STEPS = setOf(
            RuntimeInstallStep.PrepareRuntime,
            RuntimeInstallStep.VerifyAndExtractRootfs,
            RuntimeInstallStep.ConfigureRuntime,
            RuntimeInstallStep.InstallPackages,
            RuntimeInstallStep.InstallOpenCode,
            RuntimeInstallStep.ConfigureCredentials,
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
