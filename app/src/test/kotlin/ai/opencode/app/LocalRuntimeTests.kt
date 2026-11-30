package ai.opencode.app

import ai.opencode.app.runtime.LOCAL_SERVER_DISPLAY_NAME
import ai.opencode.app.runtime.LOCAL_SERVER_URL
import ai.opencode.app.runtime.LOCAL_SERVER_USERNAME
import ai.opencode.app.runtime.LiveLocalRuntimeClient
import ai.opencode.app.runtime.LocalRuntimeClient
import ai.opencode.app.runtime.LocalRuntimeState
import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.sharing.shared
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.drawer.HomeConnectionFeature
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.ServerSharedKeys
import ai.opencode.server.model.OpenCodeHomeSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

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
        store.exhaustivity = ai.opencode.core.store.Exhaustivity.OFF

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
            DependencyValues.withValues(values) {
                shared(ServerSharedKeys.savedServer).set(localServer)
            }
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
        store.exhaustivity = ai.opencode.core.store.Exhaustivity.OFF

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
