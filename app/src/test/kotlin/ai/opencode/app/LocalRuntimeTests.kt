package ai.opencode.app

import ai.opencode.app.runtime.BundledRuntimeSource
import ai.opencode.app.runtime.LOCAL_SERVER_DEFAULT_PASSWORD
import ai.opencode.app.runtime.LOCAL_SERVER_DISPLAY_NAME
import ai.opencode.app.runtime.LOCAL_SERVER_HOST
import ai.opencode.app.runtime.LOCAL_SERVER_PORT
import ai.opencode.app.runtime.LOCAL_SERVER_URL
import ai.opencode.app.runtime.LOCAL_SERVER_USERNAME
import ai.opencode.app.runtime.LiveLocalRuntimeClient
import ai.opencode.app.runtime.LocalRuntimeClient
import ai.opencode.app.runtime.LocalRuntimeKeys
import ai.opencode.app.runtime.LocalRuntimePhase
import ai.opencode.app.runtime.LocalRuntimeState
import ai.opencode.app.runtime.RuntimeInstallStep
import ai.opencode.core.sharing.shared
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.drawer.HomeConnectionFeature
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.ServerSharedKeys
import ai.opencode.server.model.OpenCodeHomeSnapshot
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

class LocalRuntimeTests {
    @get:Rule val isolation = TestIsolationRule()
    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun defaultPortIs4440AndDefaultPasswordRedcodePersistsAcrossRestarts() {
        assertEquals(4440, LOCAL_SERVER_PORT)
        assertEquals("http://127.0.0.1:4440", LOCAL_SERVER_URL)
        assertEquals("Redcode", LOCAL_SERVER_DEFAULT_PASSWORD)

        val baseDir = tempFolder.newFolder("runtime-creds")
        val shared = AppTestShared()
        val firstClient = LiveLocalRuntimeClient(
            contextProvider = { error("context not required") },
            storeProvider = { shared.store },
            runtimeBaseDirOverride = baseDir,
        )

        val first = firstClient.getOrCreateServerPassword()
        val second = firstClient.getOrCreateServerPassword()

        assertEquals("Redcode", first)
        assertEquals(first, second)
        assertEquals("http://127.0.0.1:4440", firstClient.buildLocalServer().url)
        assertEquals("Redcode", firstClient.buildLocalServer().password)

        // Simulate app restart with a fresh LiveLocalRuntimeClient reading the persisted SharedStore.
        val restartedClient = LiveLocalRuntimeClient(
            contextProvider = { error("context not required") },
            storeProvider = { shared.store },
            runtimeBaseDirOverride = baseDir,
        )
        assertEquals("Redcode", restartedClient.getOrCreateServerPassword())
    }

    @Test
    fun prootCommandPreservesOpenCodeServerPasswordInEnvironmentWithoutExposingInArgs() {
        val baseDir = tempFolder.newFolder("proot-env-base")
        val libsDir = tempFolder.newFolder("proot-libs")
        val shared = AppTestShared()
        val client = LiveLocalRuntimeClient(
            contextProvider = { error("context not required") },
            storeProvider = { shared.store },
            runtimeBaseDirOverride = baseDir,
            nativeLibDirOverride = libsDir,
        )

        val cmd = client.buildProotCommand(listOf("/usr/local/bin/redcode", "serve", "--hostname", "127.0.0.1", "--port", "4440"))
        val env = HashMap<String, String>()
        client.applyProotHostEnvironment(env, password = "Redcode")

        assertFalse("`env -i` must not strip REDCODE_SERVER_PASSWORD", "-i" in cmd)
        assertTrue(cmd.contains("LD_LIBRARY_PATH"))
        assertTrue(cmd.contains("REDCODE_CONFIG_DIR=/root/.config/redcode"))
        assertTrue(cmd.none { it.contains("Redcode") })
        assertEquals("Redcode", env["REDCODE_SERVER_PASSWORD"])
        assertEquals("Redcode", env["REDCODE_PASSWORD"])
        assertEquals("Redcode", env["OPENCODE_SERVER_PASSWORD"])
        assertEquals("Redcode", env["OPENCODE_PASSWORD"])
    }

    @Test
    fun interruptedInstallResumesFromFailedStepWithoutRepeatingCompletedSteps() = runBlocking {
        val baseDir = tempFolder.newFolder("runtime-resume")
        val shared = AppTestShared()
        val executed = ArrayList<RuntimeInstallStep>()
        var failPackageAttempt = true

        val client1 = LiveLocalRuntimeClient(
            contextProvider = { error("context not required") },
            storeProvider = { shared.store },
            runtimeBaseDirOverride = baseDir,
        )

        val executor1 = recordingExecutor(baseDir, executed) { step ->
            if (step == RuntimeInstallStep.InstallPackages && failPackageAttempt) {
                failPackageAttempt = false
                throw IOException("Simulated network drop during package install")
            }
        }

        val failure = runCatching { client1.performResumableSetupLocked(executor1) }
        assertTrue(failure.isFailure)
        assertEquals(
            listOf(
                RuntimeInstallStep.PrepareRuntime,
                RuntimeInstallStep.VerifyAndExtractRootfs,
                RuntimeInstallStep.ConfigureRuntime,
                RuntimeInstallStep.InstallPackages,
            ),
            executed,
        )

        // Simulate app closed and reopened with a brand-new LiveLocalRuntimeClient instance.
        executed.clear()
        val client2 = LiveLocalRuntimeClient(
            contextProvider = { error("context not required") },
            storeProvider = { shared.store },
            runtimeBaseDirOverride = baseDir,
        )
        val executor2 = recordingExecutor(baseDir, executed)
        client2.performResumableSetupLocked(executor2)

        // Steps 1-4 MUST NOT execute again; resume starts strictly from InstallPackages -> InstallOpenCode -> ConfigureCredentials.
        assertEquals(
            listOf(
                RuntimeInstallStep.InstallPackages,
                RuntimeInstallStep.InstallOpenCode,
                RuntimeInstallStep.ConfigureCredentials,
            ),
            executed,
        )
        assertTrue(client2.isSetupComplete())
        assertEquals("Redcode", client2.getOrCreateServerPassword())

        // Simulate another restart: completed installation does not repeat any step.
        executed.clear()
        val client3 = LiveLocalRuntimeClient(
            contextProvider = { error("context not required") },
            storeProvider = { shared.store },
            runtimeBaseDirOverride = baseDir,
        )
        client3.performResumableSetupLocked(recordingExecutor(baseDir, executed))
        assertTrue(executed.isEmpty())
        assertTrue(client3.isSetupComplete())
    }

    @Test
    fun bundledVersionUpgradeUpdatesSystemFilesWithoutTouchingUserDataOrSetupScreen() = runBlocking {
        val baseDir = tempFolder.newFolder("runtime-upgrade")
        val shared = AppTestShared()
        val executed = ArrayList<RuntimeInstallStep>()
        val client = LiveLocalRuntimeClient(
            contextProvider = { error("context not required") },
            storeProvider = { shared.store },
            runtimeBaseDirOverride = baseDir,
            nativeLibDirOverride = tempFolder.newFolder("native-libs"),
        )

        client.performResumableSetupLocked(recordingExecutor(baseDir, executed))
        assertTrue(client.isSetupComplete())
        assertFalse(client.needsBundledUpgrade())

        // Create user data in /root home, then simulate an older runtimeVersion stamp.
        val userConfig = File(baseDir, "ubuntu-rootfs/root/.config/redcode/redcode.json").apply {
            parentFile?.mkdirs()
            writeText("{\"provider\":\"keep\"}")
        }
        val legacyFile = File(baseDir, "ubuntu-rootfs/root/legacy.txt").apply {
            parentFile?.mkdirs()
            writeText("legacy-keep")
        }
        File(baseDir, "redcode-runtime/runtimeVersion").apply {
            parentFile?.mkdirs()
            writeText("2025.01.01-old\n")
        }
        assertTrue(client.needsBundledUpgrade())

        var upgradedSystemCalled = false
        client.upgradeSystemFilesLocked(
            object : LiveLocalRuntimeClient.SetupStepExecutor {
                private val rootfs = File(baseDir, "ubuntu-rootfs")
                override suspend fun prepareRuntime(needRootfsSpace: Boolean, needPackageSpace: Boolean) {}
                override suspend fun extractBundledRootfs() {
                    error("Full extractBundledRootfs must not run during system-only upgrade")
                }
                override fun upgradeSystemOnly() {
                    upgradedSystemCalled = true
                    File(rootfs, "usr/local/bin/redcode").writeText("#!/bin/sh\necho upgraded\n")
                }
                override suspend fun configureRuntime() {}
                override suspend fun verifyPackages() {}
                override suspend fun verifyOrInstallBundledOpenCode(): String = BundledRuntimeSource.PINNED_REDCODE_VERSION
                override suspend fun configureCredentials() {}
            },
        )

        assertTrue(upgradedSystemCalled)
        assertFalse(client.needsBundledUpgrade())
        assertTrue(client.isSetupComplete())
        assertEquals("{\"provider\":\"keep\"}", userConfig.readText())
        assertEquals("legacy-keep", legacyFile.readText())
    }

    @Test
    fun corruptedRootfsRepairsOnlyAffectedExtractionWhilePreservingUserFiles() = runBlocking {
        val baseDir = tempFolder.newFolder("runtime-repair")
        val shared = AppTestShared()
        val executed = ArrayList<RuntimeInstallStep>()
        val client = LiveLocalRuntimeClient(
            contextProvider = { error("context not required") },
            storeProvider = { shared.store },
            runtimeBaseDirOverride = baseDir,
            nativeLibDirOverride = tempFolder.newFolder("native-libs"),
        )

        client.performResumableSetupLocked(recordingExecutor(baseDir, executed))
        assertTrue(client.isSetupComplete())

        // Create simulated user project/session file in /root and delete bin/bash to simulate corruption.
        val userData = File(baseDir, "ubuntu-rootfs/root/my-project/notes.txt").apply {
            parentFile?.mkdirs()
            writeText("preserve me")
        }
        assertTrue(File(baseDir, "ubuntu-rootfs/bin/bash").delete())
        assertFalse(client.hasInstalledRuntimeOnDisk())

        executed.clear()
        client.performResumableSetupLocked(recordingExecutor(baseDir, executed))
        assertTrue(RuntimeInstallStep.VerifyAndExtractRootfs in executed)
        assertTrue(userData.exists())
        assertEquals("preserve me", userData.readText())
        assertTrue(client.isSetupComplete())
    }

    @Test
    fun portProbeReusesHealthyExistingInstance() = runBlocking {
        val shared = AppTestShared()
        val serverSocket = HttpServer.create(InetSocketAddress(LOCAL_SERVER_HOST, 0), 0)
        val client = LiveLocalRuntimeClient(
            contextProvider = { error("context not required for port probe") },
            storeProvider = { shared.store },
            serverPort = serverSocket.address.port,
        )
        val expectedAuth = client.buildLocalServer().basicAuthorization
        serverSocket.createContext("/api/info") { exchange ->
            val auth = exchange.requestHeaders.getFirst("Authorization")
            val code = if (auth == expectedAuth) 200 else 401
            val payload = """{"version":"2.4.3","pid":1234}""".toByteArray()
            exchange.sendResponseHeaders(code, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        serverSocket.start()
        try {
            val probe = client.probePort()
            assertTrue(probe is LiveLocalRuntimeClient.PortProbeResult.Healthy)
            val reused = client.tryReuseOrWaitExistingServer()
            assertNotNull(reused)
            assertEquals(LocalRuntimePhase.Running, client.state.value.phase)
            assertEquals("Everything is ready", client.state.value.stepTitle)
            assertTrue(client.state.value.serverReady)
        } finally {
            serverSocket.stop(0)
        }
    }

    @Test
    fun portProbeWaitsFor503StartingServerAndReuses() = runBlocking {
        val shared = AppTestShared()
        val serverSocket = HttpServer.create(InetSocketAddress(LOCAL_SERVER_HOST, 0), 0)
        val client = LiveLocalRuntimeClient(
            contextProvider = { error("context not required for port probe") },
            storeProvider = { shared.store },
            serverPort = serverSocket.address.port,
        )
        val expectedAuth = client.buildLocalServer().basicAuthorization
        val calls = AtomicInteger(0)
        serverSocket.createContext("/api/info") { exchange ->
            val auth = exchange.requestHeaders.getFirst("Authorization")
            if (auth != expectedAuth) {
                exchange.sendResponseHeaders(401, -1)
                exchange.close()
                return@createContext
            }
            val n = calls.incrementAndGet()
            if (n <= 2) {
                val payload = """{"code":"service_starting"}""".toByteArray()
                exchange.sendResponseHeaders(503, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            } else {
                val payload = """{"version":"2.4.3","pid":1234}""".toByteArray()
                exchange.sendResponseHeaders(200, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            }
        }
        serverSocket.start()
        try {
            val firstProbe = client.probePort()
            assertTrue(firstProbe is LiveLocalRuntimeClient.PortProbeResult.Starting)
            val reused = client.tryReuseOrWaitExistingServer()
            assertNotNull(reused)
            assertEquals(LocalRuntimePhase.Running, client.state.value.phase)
        } finally {
            serverSocket.stop(0)
        }
    }

    @Test
    fun portProbeDetectsExternalUnauthorizedServerWithoutDestroyingIt() = runBlocking {
        val shared = AppTestShared()
        val serverSocket = HttpServer.create(InetSocketAddress(LOCAL_SERVER_HOST, 0), 0)
        val client = LiveLocalRuntimeClient(
            contextProvider = { error("context not required for port probe") },
            storeProvider = { shared.store },
            serverPort = serverSocket.address.port,
        )
        serverSocket.createContext("/api/info") { exchange ->
            val payload = """{"_tag":"UnauthorizedError"}""".toByteArray()
            exchange.sendResponseHeaders(401, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        serverSocket.start()
        try {
            val probe = client.probePort()
            assertEquals(LiveLocalRuntimeClient.PortProbeResult.Unauthorized, probe)
            assertNull(client.tryReuseOrWaitExistingServer())
        } finally {
            serverSocket.stop(0)
        }
    }

    @Test
    fun firstLaunchRunsSetupAndLandsStraightOnHome() = runTest {
        val shared = AppTestShared()
        val scope = detachedScope(coroutineContext)
        val localServer = OpenCodeServer(
            url = LOCAL_SERVER_URL,
            username = LOCAL_SERVER_USERNAME,
            password = LOCAL_SERVER_DEFAULT_PASSWORD,
            name = LOCAL_SERVER_DISPLAY_NAME,
        )
        var setupCalls = 0
        val fakeRuntime = FakeLocalRuntimeClient(
            setupComplete = false,
            onSetup = {
                setupCalls++
                Result.success(localServer)
            },
            server = localServer,
        )

        val store = shared.appStore(shared.appState(), scope) {
            this[LocalRuntimeClient] = fakeRuntime
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                health = {},
                homeSnapshot = { OpenCodeHomeSnapshot(projects = emptyList(), sessions = emptyList(), activeSessionIDs = emptySet()) },
            )
        }
        store.exhaustive = false

        store.send(AppFeature.Action.Task) {
            it.copy(localRuntimeMode = AppFeature.State.LocalRuntimeMode.Setup)
        }
        store.receiveCase<AppFeature.Action.LocalRuntimeFinished>()
        store.receiveCase<AppFeature.Action.HealthResponse>()
        store.receiveCase<AppFeature.Action.HomeResponse>()

        assertEquals(1, setupCalls)
        assertEquals(AppFeature.State.LocalRuntimeMode.None, store.state.localRuntimeMode)
        assertNotNull(store.state.home)
        assertEquals(LOCAL_SERVER_URL, store.state.home?.server?.url)
        assertEquals("Redcode", store.state.home?.server?.password)
        scope.skipInFlightEffects()
    }

    @Test
    fun subsequentLaunchSkipsSetupAndStartsLocalServerSilently() = runTest {
        val shared = AppTestShared()
        val scope = detachedScope(coroutineContext)
        val localServer = OpenCodeServer(
            url = LOCAL_SERVER_URL,
            username = LOCAL_SERVER_USERNAME,
            password = LOCAL_SERVER_DEFAULT_PASSWORD,
            name = LOCAL_SERVER_DISPLAY_NAME,
        )
        shared.run {
            shared(ServerSharedKeys.savedServer).set(localServer)
        }
        var setupCalls = 0
        var autoStartCalls = 0
        val fakeRuntime = FakeLocalRuntimeClient(
            setupComplete = true,
            onSetup = {
                setupCalls++
                Result.success(localServer)
            },
            onStart = {
                autoStartCalls++
                Result.success(localServer)
            },
            server = localServer,
        )

        val initialState = shared.appState()
        assertNotNull(initialState.home)
        assertEquals(
            HomeConnectionFeature.State.ConnectionStatus.reconnecting,
            initialState.home?.connection?.connectionStatus,
        )

        val store = shared.appStore(initialState, scope) {
            this[LocalRuntimeClient] = fakeRuntime
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                health = {},
                homeSnapshot = { OpenCodeHomeSnapshot(projects = emptyList(), sessions = emptyList(), activeSessionIDs = emptySet()) },
            )
        }
        store.exhaustive = false

        store.send(AppFeature.Action.Task)
        store.receiveCase<AppFeature.Action.LocalRuntimeFinished>()

        assertEquals(0, setupCalls)
        assertEquals(1, autoStartCalls)
        assertNotEquals(AppFeature.State.LocalRuntimeMode.Setup, store.state.localRuntimeMode)
        assertNotNull(store.state.home)
        scope.skipInFlightEffects()
    }

    @Test
    fun connectingExternalServerPreservesInternalRedcodeCredentialsAndConfig() = runTest {
        val shared = AppTestShared()
        val scope = detachedScope(coroutineContext)
        val localServer = OpenCodeServer(
            url = LOCAL_SERVER_URL,
            username = LOCAL_SERVER_USERNAME,
            password = LOCAL_SERVER_DEFAULT_PASSWORD,
            name = LOCAL_SERVER_DISPLAY_NAME,
        )
        val externalServer = OpenCodeServer(
            url = "http://192.168.1.99:4096",
            username = "opencode",
            password = "external-secret-password",
            name = "Workstation",
        )
        shared.run {
            shared(LocalRuntimeKeys.serverPassword).set("Redcode")
            shared(ServerSharedKeys.savedServers).set(listOf(externalServer, localServer))
            shared(ServerSharedKeys.savedServer).set(externalServer)
        }
        val fakeRuntime = FakeLocalRuntimeClient(
            setupComplete = true,
            server = localServer,
            onStart = { Result.success(localServer) },
        )

        val store = shared.appStore(shared.appState(), scope) {
            this[LocalRuntimeClient] = fakeRuntime
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                health = {},
                homeSnapshot = { OpenCodeHomeSnapshot(projects = emptyList(), sessions = emptyList(), activeSessionIDs = emptySet()) },
            )
        }
        store.exhaustive = false

        store.send(AppFeature.Action.Task)
        store.receiveCase<AppFeature.Action.LocalRuntimeFinished>()

        // External server stays active; internal Redcode credentials & saved entry remain untouched.
        assertEquals(externalServer.url, store.state.savedServer.value?.url)
        assertEquals("external-secret-password", store.state.savedServer.value?.password)
        assertEquals("Redcode", shared.store.reference(LocalRuntimeKeys.serverPassword).value)
        assertTrue(store.state.savedServers.value.any { it.url == LOCAL_SERVER_URL && it.password == "Redcode" })
        scope.skipInFlightEffects()
    }

    @Test
    fun savedLocalHomeWithIncompleteRuntimeRunsSetupInsteadOfFailingConnect() = runTest {
        val shared = AppTestShared()
        val scope = detachedScope(coroutineContext)
        val localServer = OpenCodeServer(
            url = LOCAL_SERVER_URL,
            username = LOCAL_SERVER_USERNAME,
            password = LOCAL_SERVER_DEFAULT_PASSWORD,
            name = LOCAL_SERVER_DISPLAY_NAME,
        )
        shared.run {
            shared(ServerSharedKeys.savedServer).set(localServer)
        }
        var setupCalls = 0
        val fakeRuntime = FakeLocalRuntimeClient(
            setupComplete = false,
            onSetup = {
                setupCalls++
                Result.success(localServer)
            },
            server = localServer,
        )

        val initialState = shared.appState()
        assertNotNull(initialState.home)

        val store = shared.appStore(initialState, scope) {
            this[LocalRuntimeClient] = fakeRuntime
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                health = {},
                homeSnapshot = { OpenCodeHomeSnapshot(projects = emptyList(), sessions = emptyList(), activeSessionIDs = emptySet()) },
            )
        }
        store.exhaustive = false

        store.send(AppFeature.Action.Task) {
            it.copy(home = null, localRuntimeMode = AppFeature.State.LocalRuntimeMode.Setup)
        }
        store.receiveCase<AppFeature.Action.LocalRuntimeFinished>()
        store.receiveCase<AppFeature.Action.HealthResponse>()
        store.receiveCase<AppFeature.Action.HomeResponse>()

        assertEquals(1, setupCalls)
        assertEquals(AppFeature.State.LocalRuntimeMode.None, store.state.localRuntimeMode)
        assertNotNull(store.state.home)
        scope.skipInFlightEffects()
    }

    @Test
    fun manualConnectRetryStartsStoppedLocalServerBeforeProbing() = runTest {
        val shared = AppTestShared()
        val scope = detachedScope(coroutineContext)
        val localServer = OpenCodeServer(
            url = LOCAL_SERVER_URL,
            username = LOCAL_SERVER_USERNAME,
            password = LOCAL_SERVER_DEFAULT_PASSWORD,
            name = LOCAL_SERVER_DISPLAY_NAME,
        )
        var healthy = false
        var setupCalls = 0
        val fakeRuntime = FakeLocalRuntimeClient(
            setupComplete = true,
            server = localServer,
            serverHealthy = { healthy },
            onSetup = {
                setupCalls++
                healthy = true
                Result.success(localServer)
            },
        )

        val store = shared.appStore(shared.appState().load(localServer), scope) {
            this[LocalRuntimeClient] = fakeRuntime
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                health = {
                    if (!healthy) throw ai.opencode.server.OpenCodeClientError("Connection refused")
                },
                homeSnapshot = { OpenCodeHomeSnapshot(projects = emptyList(), sessions = emptyList(), activeSessionIDs = emptySet()) },
            )
        }
        store.exhaustive = false

        store.send(AppFeature.Action.ConnectButtonTapped)
        store.receiveCase<AppFeature.Action.HealthResponse>()
        store.receiveCase<AppFeature.Action.HomeResponse>()

        assertEquals(1, setupCalls)
        assertEquals(AppFeature.State.Connection.Connected, store.state.connection)
        scope.skipInFlightEffects()
    }

    private fun recordingExecutor(
        baseDir: File,
        executed: MutableList<RuntimeInstallStep>,
        beforeStep: (RuntimeInstallStep) -> Unit = {},
    ): LiveLocalRuntimeClient.SetupStepExecutor = object : LiveLocalRuntimeClient.SetupStepExecutor {
        private val rootfs = File(baseDir, "ubuntu-rootfs")
        private val downloads = File(baseDir, "redcode-runtime/downloads")

        override suspend fun prepareRuntime(needRootfsSpace: Boolean, needPackageSpace: Boolean) {
            executed += RuntimeInstallStep.PrepareRuntime
            beforeStep(RuntimeInstallStep.PrepareRuntime)
            rootfs.mkdirs()
        }

        override suspend fun extractBundledRootfs() {
            executed += RuntimeInstallStep.VerifyAndExtractRootfs
            beforeStep(RuntimeInstallStep.VerifyAndExtractRootfs)
            File(rootfs, "bin").mkdirs()
            File(rootfs, "etc").mkdirs()
            File(rootfs, "usr/bin").mkdirs()
            File(rootfs, "bin/bash").writeText("#!/bin/sh\n")
            File(rootfs, "etc/os-release").writeText("VERSION_ID=\"24.04\"\n")
            File(rootfs, "usr/bin/dpkg").writeText("dpkg\n")
            File(rootfs, ".rootfs-extracted.ok").writeText("ok\n")
        }

        override suspend fun configureRuntime() {
            executed += RuntimeInstallStep.ConfigureRuntime
            beforeStep(RuntimeInstallStep.ConfigureRuntime)
            File(rootfs, "tmp").mkdirs()
            File(rootfs, "etc/apt/apt.conf.d").mkdirs()
            File(rootfs, "etc/resolv.conf").writeText("nameserver 1.1.1.1\n")
            File(rootfs, "etc/apt/apt.conf.d/99redcode").writeText("APT::Sandbox::User \"root\";\n")
            File(rootfs, "opt/redcode-mcp").mkdirs()
            File(rootfs, "opt/redcode-mcp/redcode_mcp_bridge.py").writeText("# bridge\n")
        }

        override suspend fun verifyPackages() {
            executed += RuntimeInstallStep.InstallPackages
            beforeStep(RuntimeInstallStep.InstallPackages)
            File(rootfs, "usr/bin").mkdirs()
            for (bin in listOf("curl", "git", "rg", "python3")) {
                File(rootfs, "usr/bin/$bin").writeText("bin\n")
            }
        }

        override suspend fun verifyOrInstallBundledOpenCode(): String {
            executed += RuntimeInstallStep.InstallOpenCode
            beforeStep(RuntimeInstallStep.InstallOpenCode)
            File(rootfs, "usr/local/bin").mkdirs()
            File(rootfs, "usr/local/bin/redcode").writeText("#!/bin/sh\necho 2.4.20\n")
            return BundledRuntimeSource.PINNED_REDCODE_VERSION
        }

        override suspend fun configureCredentials() {
            executed += RuntimeInstallStep.ConfigureCredentials
            beforeStep(RuntimeInstallStep.ConfigureCredentials)
        }
    }

    private class FakeLocalRuntimeClient(
        private val setupComplete: Boolean,
        private val server: OpenCodeServer,
        private val needsUpgrade: Boolean = false,
        private val serverHealthy: () -> Boolean = { true },
        private val onSetup: suspend () -> Result<OpenCodeServer> = { Result.success(server) },
        private val onStart: suspend () -> Result<OpenCodeServer> = { Result.success(server) },
    ) : LocalRuntimeClient {
        override val isManagedRuntimeEnabled: Boolean = true
        override val state: StateFlow<LocalRuntimeState> = MutableStateFlow(LocalRuntimeState())
        override fun isSetupComplete(): Boolean = setupComplete
        override fun hasInstalledRuntimeOnDisk(): Boolean = setupComplete
        override fun needsBundledUpgrade(): Boolean = needsUpgrade
        override fun getOrCreateServerPassword(): String = server.password
        override fun buildLocalServer(): OpenCodeServer = server
        override suspend fun isServerHealthy(): Boolean = serverHealthy()
        override suspend fun ensureSetupAndStart(): Result<OpenCodeServer> = onSetup()
        override suspend fun startServerIfReady(): Result<OpenCodeServer> = onStart()
        override fun stopServer() {}
        override fun markPermissionsPrompted() {}
    }
}
