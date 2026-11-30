package ai.opencode.app.runtime

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.core.sharing.SharedStore
import ai.opencode.server.OpenCodeServer
import android.content.Context
import android.os.Build
import android.os.Process as AndroidProcess
import android.system.Os
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

class LiveLocalRuntimeClient(
    private val contextProvider: () -> Context = { dependency(AppContext) },
    private val storeProvider: () -> SharedStore = { dependency(SharedStore) },
    private val serverPort: Int = LOCAL_SERVER_PORT,
) : LocalRuntimeClient {

    override val isManagedRuntimeEnabled: Boolean = true

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operationMutex = Mutex()
    private val passwordLock = Any()

    private val _state = MutableStateFlow(LocalRuntimeState())
    override val state: StateFlow<LocalRuntimeState> = _state.asStateFlow()

    @Volatile
    private var serverProcess: Process? = null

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

    private val runtimeRootDir: File
        get() = File(context.filesDir, "ubuntu-rootfs")

    private val downloadsDir: File
        get() = File(context.cacheDir, "runtime-downloads")

    private val prootTmpDir: File
        get() = File(context.cacheDir, "proot-tmp")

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
        val flag = runCatching { sharedStore.reference(LocalRuntimeKeys.setupComplete).value }.getOrDefault(false)
        return flag && hasInstalledRuntimeOnDisk()
    }

    override fun hasInstalledRuntimeOnDisk(): Boolean =
        readyMarkerFile.exists() &&
            File(runtimeRootDir, "bin/bash").exists() &&
            opencodeBinaryFile.exists()

    override fun markPermissionsPrompted() {
        _state.update { it.copy(permissionsPrompted = true) }
    }

    override fun getOrCreateServerPassword(): String {
        synchronized(passwordLock) {
            val ref = sharedStore.reference(LocalRuntimeKeys.serverPassword)
            val existing = ref.value
            if (existing.length >= 24) return existing
            val randomBytes = ByteArray(32)
            SecureRandom().nextBytes(randomBytes)
            val generated = randomBytes.joinToString("") { "%02x".format(it) }
            ref.set(generated)
            AppLog.app.info { "generated permanent local server credential" }
            return generated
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
                // If an external local OpenCode instance runs unauthenticated, allow reusing it safely.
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
            null -> PortProbeResult.Busy(withAuth.errorDetail ?: "Port $serverPort did not respond to HTTP health check")
            else -> PortProbeResult.Busy("Port $serverPort responded with HTTP ${withAuth.status}")
        }
    }

    override suspend fun ensureSetupAndStart(): Result<OpenCodeServer> = withContext(Dispatchers.IO) {
        operationMutex.withLock {
            runCatching {
                ensureArm64Supported()
                ensureProotAvailable()
                downloadsDir.mkdirs()
                prootTmpDir.mkdirs()

                if (!isSetupComplete()) {
                    performFullSetupLocked()
                } else {
                    appendLog("Ubuntu runtime and OpenCode already installed. Preserving user data.")
                }

                startServerLocked()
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
        }
    }

    override suspend fun startServerIfReady(): Result<OpenCodeServer> = withContext(Dispatchers.IO) {
        operationMutex.withLock {
            runCatching {
                if (!hasInstalledRuntimeOnDisk()) {
                    throw IllegalStateException("Local Ubuntu runtime is not installed yet")
                }
                startServerLocked()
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

    private suspend fun performFullSetupLocked() {
        val savedVersion = runCatching { sharedStore.reference(LocalRuntimeKeys.opencodeVersion).value }.getOrDefault("")
        updateProgress(
            phase = LocalRuntimePhase.CheckingEnvironment,
            stepTitle = "Preparing your environment",
            detail = "Checking device compatibility",
            progress = 0.02f,
        )
        appendLog("Checking device ABI (${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}) and PRoot runtime...")
        delay(80)

        // 1. Download & extract Ubuntu 24.04 ARM64 only if not already extracted.
        if (!rootfsMarkerFile.exists() || !File(runtimeRootDir, "bin/bash").exists()) {
            val rootfsRelease = resolveUbuntuRootfsRelease()
            val archiveFile = File(downloadsDir, rootfsRelease.fileName)
            val needsDownload = !archiveFile.exists() ||
                !runCatching { computeSha256(archiveFile).equals(rootfsRelease.sha256, ignoreCase = true) }.getOrDefault(false)

            if (needsDownload) {
                updateProgress(
                    phase = LocalRuntimePhase.DownloadingRootfs,
                    stepTitle = "Downloading system components",
                    detail = "Fetching Ubuntu base image",
                    progress = 0.05f,
                )
                appendLog("Downloading ${rootfsRelease.fileName} from Ubuntu release mirror...")
                downloadWithRetry(
                    url = rootfsRelease.url,
                    destination = archiveFile,
                    phase = LocalRuntimePhase.DownloadingRootfs,
                    stepTitle = "Downloading system components",
                    progressStart = 0.05f,
                    progressEnd = 0.34f,
                )
            } else {
                appendLog("Verified cached rootfs archive: ${rootfsRelease.fileName}")
            }

            updateProgress(
                phase = LocalRuntimePhase.VerifyingRootfs,
                stepTitle = "Verifying system components",
                detail = "Checking package integrity",
                progress = 0.35f,
            )
            appendLog("Verifying SHA-256 checksum for ${rootfsRelease.fileName}...")
            val actualHash = computeSha256(archiveFile)
            if (!actualHash.equals(rootfsRelease.sha256, ignoreCase = true)) {
                archiveFile.delete()
                throw IllegalStateException("System archive checksum mismatch. Deleted corrupted download; tap Retry.")
            }
            appendLog("SHA-256 verified OK.")

            updateProgress(
                phase = LocalRuntimePhase.ExtractingRootfs,
                stepTitle = "Setting up system components",
                detail = "Unpacking system files",
                progress = 0.37f,
            )
            appendLog("Extracting Ubuntu ARM64 rootfs to app storage...")
            TarExtractor.extractTarGz(archiveFile, runtimeRootDir) { readBytes, totalBytes ->
                val frac = (readBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
                _state.update {
                    it.copy(
                        phase = LocalRuntimePhase.ExtractingRootfs,
                        stepTitle = "Setting up system components",
                        progress = 0.37f + frac * 0.20f,
                        detail = "Unpacking system files (${(frac * 100).toInt()}%)",
                    )
                }
            }
            archiveFile.delete()
            rootfsMarkerFile.writeText("ubuntu-24.04-arm64\n")
            appendLog("Ubuntu rootfs extracted successfully.")
        } else {
            appendLog("Existing Ubuntu rootfs detected; skipping extraction.")
            _state.update { it.copy(progress = 0.57f) }
        }

        // 2. Configure Ubuntu filesystem defaults non-destructively.
        updateProgress(
            phase = LocalRuntimePhase.ConfiguringUbuntu,
            stepTitle = "Configuring your workspace",
            detail = "Preparing runtime configuration",
            progress = 0.58f,
        )
        configureUbuntuEnvironment()

        // 3. Install OpenCode v2 compatible dependencies inside Ubuntu.
        if (!packagesMarkerFile.exists()) {
            updateProgress(
                phase = LocalRuntimePhase.InstallingPackages,
                stepTitle = "Setting up system components",
                detail = "Installing core utilities",
                progress = 0.60f,
            )
            appendLog("Updating apt repositories and installing OpenCode v2 dependencies...")
            installUbuntuPackagesWithRetry()
            packagesMarkerFile.writeText("packages-v1\n")
            appendLog("Core dependencies installed successfully.")
        } else {
            appendLog("Core dependencies already installed; preserving existing packages.")
        }

        // 4. Download & install latest OpenCode v2 binary (must be v2.*, NOT v1 releases/latest!).
        if (!opencodeBinaryFile.exists() || !readyMarkerFile.exists()) {
            updateProgress(
                phase = LocalRuntimePhase.InstallingOpenCode,
                stepTitle = "Setting up assistant runtime",
                detail = "Resolving latest v2 release",
                progress = 0.80f,
            )
            val installedVer = installLatestOpenCodeV2()
            sharedStore.reference(LocalRuntimeKeys.opencodeVersion).set(installedVer)
            _state.update { it.copy(opencodeVersion = installedVer) }
        } else {
            _state.update { it.copy(opencodeVersion = savedVersion.ifBlank { "v2" }) }
        }

        // 5. Generate & persist permanent server password.
        updateProgress(
            phase = LocalRuntimePhase.ConfiguringServer,
            stepTitle = "Configuring your workspace",
            detail = "Securing local credentials",
            progress = 0.94f,
        )
        getOrCreateServerPassword()
        appendLog("Permanent server credentials stored securely in Android Keystore.")

        readyMarkerFile.writeText("ready-v1\n")
        sharedStore.reference(LocalRuntimeKeys.setupComplete).set(true)
        AppLog.app.info { "Ubuntu runtime + OpenCode v2 setup complete" }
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
        updateProgress(
            phase = LocalRuntimePhase.StartingServer,
            stepTitle = "Starting your server",
            detail = "Checking port $serverPort availability",
            progress = 0.96f,
        )

        // 1. Check if an instance is already running or starting on port 4096.
        tryReuseOrWaitExistingServer(existingVersion)?.let { return it }

        // 2. Clean up any stale/orphan processes owned by this app before binding port 4096.
        val recovered = recoverPortForLaunch()
        if (recovered is PortProbeResult.Healthy) {
            appendLog("Recovered and verified server on port $serverPort.")
            return markServerReady(recovered.server, existingVersion)
        }
        if (recovered is PortProbeResult.Unauthorized) {
            throw IllegalStateException(
                "Port $serverPort is occupied by another OpenCode process outside Redcode with different credentials. Stop the external server on port $serverPort and tap Retry.",
            )
        }
        if (recovered is PortProbeResult.Busy) {
            throw IllegalStateException(
                "Port $serverPort is already in use by another process (${recovered.detail}). Free port $serverPort and tap Retry.",
            )
        }

        ensureArm64Supported()
        ensureProotAvailable()

        // 3. Spawn on port 4096 with health-check verification and retry recovery.
        val password = getOrCreateServerPassword()
        var lastError: Throwable? = null

        repeat(MAX_START_ATTEMPTS) { attempt ->
            if (attempt > 0) {
                appendLog("Retrying server startup on port $serverPort (attempt ${attempt + 1}/$MAX_START_ATTEMPTS)...")
                updateProgress(
                    phase = LocalRuntimePhase.StartingServer,
                    stepTitle = "Starting your server",
                    detail = "Recovering and retrying startup",
                    progress = 0.97f,
                )
                val probeAfterClean = recoverPortForLaunch()
                if (probeAfterClean is PortProbeResult.Healthy) {
                    return markServerReady(probeAfterClean.server, existingVersion)
                }
                if (probeAfterClean is PortProbeResult.Unauthorized || probeAfterClean is PortProbeResult.Busy) {
                    throw IllegalStateException("Port $serverPort remains occupied by an external process. Free port $serverPort and tap Retry.")
                }
                delay(750L)
            }

            // Guard against another caller waking an instance right before spawn.
            when (val preSpawnProbe = probePort()) {
                is PortProbeResult.Healthy -> return markServerReady(preSpawnProbe.server, existingVersion)
                is PortProbeResult.Starting -> {
                    val waited = waitForStartingServer(timeoutMs = 25_000L)
                    if (waited != null) return markServerReady(waited, existingVersion)
                }
                else -> Unit
            }

            updateProgress(
                phase = LocalRuntimePhase.StartingServer,
                stepTitle = "Starting your server",
                detail = "Waiting for server health check",
                progress = 0.98f,
            )
            appendLog("Launching OpenCode server on $LOCAL_SERVER_HOST:$serverPort...")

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

        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(40)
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
                    // Server socket is bound and OpenCode is initializing; stay attached and keep polling.
                }
                else -> Unit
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

    private suspend fun recoverPortForLaunch(): PortProbeResult {
        val current = probePort()
        if (current is PortProbeResult.Free || current is PortProbeResult.Healthy) {
            return current
        }
        // Only terminate processes owned by our own app UID cleanly; never touch external UIDs.
        terminateProcessHandle(serverProcess)
        serverProcess = null
        val terminatedCount = terminateOwnedProcesses()
        if (terminatedCount > 0) {
            appendLog("Cleaned up $terminatedCount stale local runtime process(es); waiting for port $serverPort release...")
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
                opencodeVersion = version.ifBlank { it.opencodeVersion },
                serverReady = true,
                errorMessage = null,
            )
        }
        return server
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
        val myPid = AndroidProcess.myPid()

        // 1. Check tracked guest PID file if present.
        val trackedPid = runCatching {
            pidFile.takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull()
        }.getOrNull()

        // 2. Scan /proc entries visible to our UID for stale libproot.so / opencode serve processes.
        val procDir = File("/proc")
        val targetPids = LinkedHashSet<Int>()
        if (trackedPid != null && trackedPid > 1 && trackedPid != myPid) {
            targetPids += trackedPid
        }
        runCatching {
            val entries = procDir.listFiles() ?: return@runCatching
            for (entry in entries) {
                val pid = entry.name.toIntOrNull() ?: continue
                if (pid <= 1 || pid == myPid) continue
                val cmdlineFile = File(entry, "cmdline")
                val cmdline = runCatching { cmdlineFile.readBytes().toString(Charsets.UTF_8) }.getOrNull() ?: continue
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

    private suspend fun installUbuntuPackagesWithRetry() {
        val aptScript = """
            export DEBIAN_FRONTEND=noninteractive
            apt-get update -o Acquire::Retries=3 && \
            apt-get install -y --no-install-recommends \
              ca-certificates curl tar gzip xz-utils git bash coreutils procps ripgrep python3
        """.trimIndent()

        var lastError: Throwable? = null
        repeat(2) { attempt ->
            if (attempt > 0) {
                appendLog("Retrying core dependency setup (attempt ${attempt + 1}/2)...")
                delay(1500)
            }
            try {
                val exit = runProotLoggedCommand(
                    guestArgs = listOf("/bin/bash", "-c", aptScript),
                    phase = LocalRuntimePhase.InstallingPackages,
                    stepTitle = "Setting up system components",
                    detailFallback = "Installing core utilities",
                    progressBase = 0.60f,
                    progressSpan = 0.19f,
                    timeoutSeconds = 600,
                )
                if (exit == 0) return
                lastError = IllegalStateException("Package installer exited with code $exit")
                runCatching {
                    runProotLoggedCommand(
                        guestArgs = listOf("/bin/bash", "-c", "DEBIAN_FRONTEND=noninteractive dpkg --configure -a && apt-get install -f -y"),
                        phase = LocalRuntimePhase.InstallingPackages,
                        stepTitle = "Setting up system components",
                        detailFallback = "Repairing package database",
                        progressBase = 0.72f,
                        progressSpan = 0.05f,
                        timeoutSeconds = 180,
                    )
                }
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw IllegalStateException("Failed to install core utilities: ${lastError?.message}", lastError)
    }

    private suspend fun installLatestOpenCodeV2(): String {
        val release = resolveLatestOpenCodeV2Release()
        appendLog("Resolved latest OpenCode v2 release: ${release.tagName}")

        val tarball = File(downloadsDir, release.assetName)
        downloadWithRetry(
            url = release.downloadUrl,
            destination = tarball,
            phase = LocalRuntimePhase.InstallingOpenCode,
            stepTitle = "Setting up assistant runtime",
            progressStart = 0.81f,
            progressEnd = 0.90f,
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
            stepTitle = "Setting up assistant runtime",
            detail = "Installing binary into workspace",
            progress = 0.91f,
        )
        TarExtractor.extractSingleBinaryFromTarGz(
            archiveFile = tarball,
            binaryName = "opencode",
            destinationFile = opencodeBinaryFile,
        )
        tarball.delete()

        val versionLines = ArrayList<String>()
        val exit = runProotLoggedCommand(
            guestArgs = listOf("/usr/local/bin/opencode", "--version"),
            phase = LocalRuntimePhase.InstallingOpenCode,
            stepTitle = "Setting up assistant runtime",
            detailFallback = "Verifying runtime binary",
            progressBase = 0.92f,
            progressSpan = 0.02f,
            timeoutSeconds = 30,
            capturedOutput = versionLines,
        )
        if (exit != 0) {
            throw IllegalStateException("Runtime binary verification failed with code $exit")
        }
        val detectedVersion = versionLines.lastOrNull { it.isNotBlank() }?.trim() ?: release.tagName
        appendLog("Verified OpenCode runtime: $detectedVersion")
        return detectedVersion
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
                        if (line.isNotBlank()) {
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

    private fun buildProotCommand(guestArgs: List<String>): List<String> {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val prootBin = File(nativeLibDir, "libproot.so")
        val tmpBind = File(runtimeRootDir, "tmp").apply { mkdirs() }
        val shmBind = File(runtimeRootDir, "dev/shm").apply { mkdirs() }

        val cmd = ArrayList<String>(24 + guestArgs.size)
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
        cmd += "-i"
        cmd += "HOME=/root"
        cmd += "USER=root"
        cmd += "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        cmd += "TERM=xterm-256color"
        cmd += "LANG=C.UTF-8"
        cmd += "OPENCODE_FILEWATCHER_DISABLE=1"
        cmd.addAll(guestArgs)
        return cmd
    }

    private fun applyProotHostEnvironment(env: MutableMap<String, String>, password: String?) {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        env["LD_LIBRARY_PATH"] = nativeLibDir
        env["PROOT_LOADER"] = File(nativeLibDir, "libproot-loader.so").absolutePath
        env["PROOT_LOADER_32"] = File(nativeLibDir, "libproot-loader32.so").absolutePath
        env["PROOT_TMP_DIR"] = prootTmpDir.apply { mkdirs() }.absolutePath
        env["PROOT_NO_SECCOMP"] = "1"
        if (!password.isNullOrBlank()) {
            env["OPENCODE_SERVER_PASSWORD"] = password
            env["OPENCODE_PASSWORD"] = password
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
                    body.byteStream().use { input ->
                        FileOutputStream(partFile, append).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                downloaded += read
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

    internal sealed interface PortProbeResult {
        data object Free : PortProbeResult
        data class Healthy(val server: OpenCodeServer) : PortProbeResult
        data class Starting(val server: OpenCodeServer) : PortProbeResult
        data object Unauthorized : PortProbeResult
        data class Busy(val detail: String) : PortProbeResult
    }

    private data class RootfsRelease(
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
    }
}
