package ai.opencode.app

import ai.opencode.app.runtime.LOCAL_SERVER_DISPLAY_NAME
import ai.opencode.app.runtime.LOCAL_SERVER_HOST
import ai.opencode.app.runtime.LOCAL_SERVER_URL
import ai.opencode.app.runtime.LOCAL_SERVER_USERNAME
import ai.opencode.app.runtime.LiveLocalRuntimeClient
import ai.opencode.app.runtime.LocalRuntimeClient
import ai.opencode.app.runtime.LocalRuntimePhase
import ai.opencode.app.runtime.LocalRuntimeState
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class LocalRuntimeTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun permanentPasswordGeneratedOnceAndNeverRegenerated() {
        val shared = AppTestShared()
        val client = LiveLocalRuntimeClient(
            contextProvider = { error("context not required for credential lookup") },
            storeProvider = { shared.store },
        )

        val first = client.getOrCreateServerPassword()
        val second = client.getOrCreateServerPassword()

        assertTrue(first.length >= 64)
        assertEquals(first, second)
        assertEquals(LOCAL_SERVER_URL, client.buildLocalServer().url)
        assertEquals(first, client.buildLocalServer().password)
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
    fun portProbeDetectsUnauthorizedBusyPort() = runBlocking {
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
            password = "permanent-secret-password-value",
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
        scope.skipInFlightEffects()
    }

    @Test
    fun subsequentLaunchSkipsSetupAndStartsLocalServerSilently() = runTest {
        val shared = AppTestShared()
        val scope = detachedScope(coroutineContext)
        val localServer = OpenCodeServer(
            url = LOCAL_SERVER_URL,
            username = LOCAL_SERVER_USERNAME,
            password = "permanent-secret-password-value",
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

    private class FakeLocalRuntimeClient(
        private val setupComplete: Boolean,
        private val server: OpenCodeServer,
        private val onSetup: suspend () -> Result<OpenCodeServer> = { Result.success(server) },
        private val onStart: suspend () -> Result<OpenCodeServer> = { Result.success(server) },
    ) : LocalRuntimeClient {
        override val isManagedRuntimeEnabled: Boolean = true
        override val state: StateFlow<LocalRuntimeState> = MutableStateFlow(LocalRuntimeState())
        override fun isSetupComplete(): Boolean = setupComplete
        override fun hasInstalledRuntimeOnDisk(): Boolean = setupComplete
        override fun getOrCreateServerPassword(): String = server.password
        override fun buildLocalServer(): OpenCodeServer = server
        override suspend fun isServerHealthy(): Boolean = true
        override suspend fun ensureSetupAndStart(): Result<OpenCodeServer> = onSetup()
        override suspend fun startServerIfReady(): Result<OpenCodeServer> = onStart()
        override fun stopServer() {}
        override fun markPermissionsPrompted() {}
    }
}
