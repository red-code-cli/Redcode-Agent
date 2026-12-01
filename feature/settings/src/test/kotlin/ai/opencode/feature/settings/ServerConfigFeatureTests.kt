package ai.opencode.feature.settings

import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.ui.BrandLogos
import ai.opencode.feature.settings.serverconfig.ServerConfigFeature
import ai.opencode.feature.settings.serverconfig.displayModelName
import ai.opencode.feature.settings.serverconfig.sanitizeUserError
import ai.opencode.feature.settings.serverdetails.ServerBrand
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.config.OpenCodeConfigClient
import ai.opencode.server.model.OpenCodeAgentConfig
import ai.opencode.server.model.OpenCodeAgentMode
import ai.opencode.server.model.OpenCodeIntegrationInfo
import ai.opencode.server.model.OpenCodeManagedState
import ai.opencode.server.model.OpenCodeMcpConfig
import ai.opencode.server.model.OpenCodeMcpTool
import ai.opencode.server.model.OpenCodeMcpTransport
import ai.opencode.server.model.OpenCodeModel
import ai.opencode.server.model.ProviderAuthCheckResult
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ServerConfigFeatureTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = OpenCodeServer(url = "http://127.0.0.1:4440", username = "", password = "")

    private fun stubConfigClient(
        load: OpenCodeManagedState = OpenCodeManagedState(serverID = server.persistenceID),
        onSaveMcp: suspend (OpenCodeMcpConfig, Boolean) -> Result<OpenCodeManagedState> = { _, _ -> Result.success(load) },
        onDeleteMcp: suspend (String) -> Result<OpenCodeManagedState> = { Result.success(load) },
        onDiscoverTools: suspend (OpenCodeMcpConfig) -> Result<List<OpenCodeMcpTool>> = { Result.success(emptyList()) },
        onSaveAgent: suspend (OpenCodeAgentConfig, String?, Boolean) -> Result<OpenCodeManagedState> = { _, _, _ -> Result.success(load) },
        onSetDefaultAgent: suspend (String) -> Result<OpenCodeManagedState> = { Result.success(load) },
        onDeleteAgent: suspend (String) -> Result<OpenCodeManagedState> = { Result.success(load) },
        onAuthProvider: suspend (String, String) -> ProviderAuthCheckResult = { _, _ ->
            ProviderAuthCheckResult.Verified(emptyList(), validatedLive = false)
        },
        onSetDefaultModel: suspend (String, String) -> Result<OpenCodeManagedState> = { _, _ -> Result.success(load) },
    ): OpenCodeConfigClient = object : OpenCodeConfigClient {
        override suspend fun loadState(server: OpenCodeServer) = Result.success(load)
        override suspend fun saveMcpServer(server: OpenCodeServer, config: OpenCodeMcpConfig, isEdit: Boolean) =
            onSaveMcp(config, isEdit)
        override suspend fun setMcpEnabled(server: OpenCodeServer, name: String, enabled: Boolean) = Result.success(load)
        override suspend fun deleteMcpServer(server: OpenCodeServer, name: String) = onDeleteMcp(name)
        override suspend fun discoverMcpTools(server: OpenCodeServer, entry: OpenCodeMcpConfig) = onDiscoverTools(entry)
        override suspend fun saveAgent(
            server: OpenCodeServer,
            agent: OpenCodeAgentConfig,
            originalId: String?,
            setAsDefault: Boolean,
        ) = onSaveAgent(agent, originalId, setAsDefault)
        override suspend fun setAgentEnabled(server: OpenCodeServer, agentId: String, enabled: Boolean) = Result.success(load)
        override suspend fun setDefaultAgent(server: OpenCodeServer, agentId: String) = onSetDefaultAgent(agentId)
        override suspend fun deleteAgent(server: OpenCodeServer, agentId: String) = onDeleteAgent(agentId)
        override suspend fun authenticateProviderAndFetchModels(server: OpenCodeServer, providerId: String, apiKey: String) =
            onAuthProvider(providerId, apiKey)
        override suspend fun fetchProviderModels(server: OpenCodeServer, providerId: String) =
            Result.success(emptyList<OpenCodeModel>())
        override suspend fun setDefaultModel(server: OpenCodeServer, providerId: String, modelId: String) =
            onSetDefaultModel(providerId, modelId)
        override suspend fun disconnectProvider(server: OpenCodeServer, integrationId: String) = Result.success(load)
        override suspend fun restartServer(server: OpenCodeServer) = Result.success(Unit)
    }

    @Test
    fun mcpAddSaveDiscoverToolsAndDeleteFlow() = runTest {
        val haptics = HapticsRecorder()
        val remoteEntry = OpenCodeMcpConfig(
            name = "docs",
            transport = OpenCodeMcpTransport.Remote,
            url = "https://mcp.example.com",
            enabled = true,
        )
        val initialManaged = OpenCodeManagedState(serverID = server.persistenceID)
        val withMcp = initialManaged.copy(mcpServers = listOf(remoteEntry))
        val discoveredTools = listOf(OpenCodeMcpTool(name = "query_docs", description = "Query docs"))

        val fakeConfig = stubConfigClient(
            load = initialManaged,
            onSaveMcp = { _, _ -> Result.success(withMcp) },
            onDeleteMcp = { Result.success(initialManaged) },
            onDiscoverTools = { Result.success(discoveredTools) },
        )

        val store = TestStore(ServerConfigFeature.State(server = server), ServerConfigFeature(), this) {
            this[OpenCodeConfigClient] = fakeConfig
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(events = { emptyFlow() })
            this[HapticsClient] = haptics.client
        }

        store.send(ServerConfigFeature.Action.Task) { it.copy(isLoading = true) }
        store.receive(ServerConfigFeature.Action.Loaded(Result.success(initialManaged))) {
            it.copy(isLoading = false, managed = initialManaged)
        }

        store.send(ServerConfigFeature.Action.McpAddTapped) {
            it.copy(mcpEditor = ServerConfigFeature.McpEditorState.create())
        }
        val filled = store.state.mcpEditor!!.copy(name = "docs", url = "https://mcp.example.com")
        store.send(ServerConfigFeature.Action.McpEditorChanged(filled)) {
            it.copy(mcpEditor = filled)
        }
        store.send(ServerConfigFeature.Action.McpSaveSubmitted) {
            it.copy(mcpEditor = filled.copy(isSaving = true))
        }
        store.receive(ServerConfigFeature.Action.McpSaveFinished("docs", Result.success(withMcp))) {
            it.copy(
                managed = withMcp,
                mcpEditor = null,
                statusNotice = "Saved MCP server \"docs\".",
                expandedMcpNames = setOf("docs"),
            )
        }
        store.receive(ServerConfigFeature.Action.McpDiscoverToolsTapped(remoteEntry)) {
            it.copy(discoveringMcpTools = setOf("docs"), mcpProbeErrors = emptyMap())
        }
        store.receive(ServerConfigFeature.Action.McpToolsDiscovered("docs", Result.success(discoveredTools))) {
            it.copy(
                discoveringMcpTools = emptySet(),
                discoveredToolsByMcp = mapOf("docs" to discoveredTools),
            )
        }

        store.send(ServerConfigFeature.Action.McpDeleteTapped("docs")) {
            it.copy(deleteTarget = ServerConfigFeature.DeleteTarget.Mcp("docs"))
        }
        store.send(ServerConfigFeature.Action.DeleteConfirmed) {
            it.copy(deleteTarget = null, isMutating = true)
        }
        store.receive(ServerConfigFeature.Action.MutationFinished(Result.success(initialManaged), "Removed \"docs\".")) {
            it.copy(
                isMutating = false,
                managed = initialManaged,
                statusNotice = "Removed \"docs\".",
            )
        }

        assertEquals(listOf(Haptic.confirm.name), haptics.value)
        store.send(ServerConfigFeature.Action.Disappeared)
        store.finish()
    }

    @Test
    fun agentCreateSetDefaultAndDeleteFlow() = runTest {
        val haptics = HapticsRecorder()
        val initialManaged = OpenCodeManagedState(serverID = server.persistenceID)
        val savedAgent = OpenCodeAgentConfig(
            id = "planner-pro",
            name = "Planner Pro",
            description = "Architectural planning",
            mode = OpenCodeAgentMode.Primary,
            isDefault = false,
        )
        val afterCreate = initialManaged.copy(agents = listOf(savedAgent))
        val afterDefault = initialManaged.copy(
            defaultAgentID = "planner-pro",
            agents = listOf(savedAgent.copy(isDefault = true)),
        )

        val fakeConfig = stubConfigClient(
            load = initialManaged,
            onSaveAgent = { _, _, _ -> Result.success(afterCreate) },
            onSetDefaultAgent = { Result.success(afterDefault) },
            onDeleteAgent = { Result.success(initialManaged) },
        )

        val store = TestStore(
            ServerConfigFeature.State(server = server, managed = initialManaged),
            ServerConfigFeature(),
            this,
        ) {
            this[OpenCodeConfigClient] = fakeConfig
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(events = { emptyFlow() })
            this[HapticsClient] = haptics.client
        }

        store.send(ServerConfigFeature.Action.AgentCreateTapped) {
            it.copy(agentEditor = ServerConfigFeature.AgentEditorState.create(null))
        }
        val edited = store.state.agentEditor!!.copy(
            name = "Planner Pro",
            description = "Architectural planning",
            mode = OpenCodeAgentMode.Primary,
        )
        store.send(ServerConfigFeature.Action.AgentEditorChanged(edited)) {
            it.copy(agentEditor = edited)
        }
        store.send(ServerConfigFeature.Action.AgentSaveSubmitted) {
            it.copy(agentEditor = edited.copy(isSaving = true))
        }
        store.receive(ServerConfigFeature.Action.AgentSaveFinished(Result.success(afterCreate))) {
            it.copy(
                managed = afterCreate,
                agentEditor = null,
                statusNotice = "Saved agent configuration.",
            )
        }

        store.send(ServerConfigFeature.Action.AgentSetDefaultTapped("planner-pro")) {
            it.copy(isMutating = true)
        }
        store.receive(ServerConfigFeature.Action.MutationFinished(Result.success(afterDefault), "Default primary agent updated.")) {
            it.copy(
                isMutating = false,
                managed = afterDefault,
                statusNotice = "Default primary agent updated.",
            )
        }

        store.send(ServerConfigFeature.Action.AgentDeleteTapped("planner-pro", "Planner Pro")) {
            it.copy(deleteTarget = ServerConfigFeature.DeleteTarget.Agent("planner-pro", "Planner Pro"))
        }
        store.send(ServerConfigFeature.Action.DeleteConfirmed) {
            it.copy(deleteTarget = null, isMutating = true)
        }
        store.receive(ServerConfigFeature.Action.MutationFinished(Result.success(initialManaged), "Removed \"Planner Pro\".")) {
            it.copy(
                isMutating = false,
                managed = initialManaged,
                statusNotice = "Removed \"Planner Pro\".",
            )
        }

        assertEquals(listOf(Haptic.confirm.name), haptics.value)
        store.finish()
    }

    @Test
    fun providerAuthHandlesInvalidKeyNetworkRetryAndValidModelSelection() = runTest {
        val haptics = HapticsRecorder()
        val openai = OpenCodeIntegrationInfo(id = "openai", name = "OpenAI", supportsKey = true)
        val discoveredModel = OpenCodeModel(modelID = "gpt-5.2", providerID = "openai", name = "GPT 5.2", contextLimit = 200_000)
        val initialManaged = OpenCodeManagedState(serverID = server.persistenceID, integrations = listOf(openai))
        val connectedManaged = initialManaged.copy(models = listOf(discoveredModel), defaultModelRef = "openai/gpt-5.2")

        var attempt = 0
        val fakeConfig = stubConfigClient(
            load = connectedManaged,
            onAuthProvider = { _, _ ->
                attempt += 1
                when (attempt) {
                    1 -> ProviderAuthCheckResult.InvalidKey("Invalid API key.")
                    2 -> ProviderAuthCheckResult.NetworkFailure("Network error.")
                    else -> ProviderAuthCheckResult.Verified(listOf(discoveredModel), validatedLive = true)
                }
            },
            onSetDefaultModel = { _, _ -> Result.success(connectedManaged) },
        )

        val store = TestStore(
            ServerConfigFeature.State(server = server, managed = initialManaged),
            ServerConfigFeature(),
            this,
        ) {
            this[OpenCodeConfigClient] = fakeConfig
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(events = { emptyFlow() })
            this[HapticsClient] = haptics.client
        }

        store.send(ServerConfigFeature.Action.ProviderConnectTapped(openai)) {
            it.copy(providerConnect = ServerConfigFeature.ProviderConnectState(integration = openai))
        }
        store.send(ServerConfigFeature.Action.ProviderApiKeyChanged("sk-bad")) {
            it.copy(providerConnect = it.providerConnect!!.copy(apiKey = "sk-bad"))
        }
        store.send(ServerConfigFeature.Action.ProviderConnectSubmitted) {
            it.copy(providerConnect = it.providerConnect!!.copy(isSubmitting = true))
        }
        store.receive(ServerConfigFeature.Action.ProviderConnectFinished("openai", ProviderAuthCheckResult.InvalidKey("Invalid API key."))) {
            it.copy(
                providerConnect = it.providerConnect!!.copy(
                    isSubmitting = false,
                    isNetworkError = false,
                    error = "Invalid API key.",
                ),
            )
        }
        assertFalse(store.state.providerConnect!!.completed)

        store.send(ServerConfigFeature.Action.ProviderConnectSubmitted) {
            it.copy(providerConnect = it.providerConnect!!.copy(isSubmitting = true, isNetworkError = false, error = null))
        }
        store.receive(ServerConfigFeature.Action.ProviderConnectFinished("openai", ProviderAuthCheckResult.NetworkFailure("Network error."))) {
            it.copy(
                providerConnect = it.providerConnect!!.copy(
                    isSubmitting = false,
                    isNetworkError = true,
                    error = "Network error.",
                ),
            )
        }
        assertTrue(store.state.providerConnect!!.isNetworkError)

        store.send(ServerConfigFeature.Action.ProviderConnectSubmitted) {
            it.copy(providerConnect = it.providerConnect!!.copy(isSubmitting = true, isNetworkError = false, error = null))
        }
        store.receive(
            ServerConfigFeature.Action.ProviderConnectFinished(
                "openai",
                ProviderAuthCheckResult.Verified(listOf(discoveredModel), validatedLive = true),
            ),
        ) {
            it.copy(
                providerConnect = it.providerConnect!!.copy(
                    isSubmitting = false,
                    isNetworkError = false,
                    error = null,
                    connectedModels = listOf(discoveredModel),
                    validatedLive = true,
                    completed = true,
                ),
                fetchedModelsByProvider = mapOf("openai" to listOf(discoveredModel)),
                expandedProviderIds = setOf("openai"),
                statusNotice = "Provider connected (1 models available).",
            )
        }
        store.receive(ServerConfigFeature.Action.Loaded(Result.success(connectedManaged), silent = true)) {
            it.copy(managed = connectedManaged, isLoading = false, loadError = null)
        }

        store.send(ServerConfigFeature.Action.DefaultModelSelected("openai", "gpt-5.2")) {
            it.copy(isMutating = true)
        }
        store.receive(ServerConfigFeature.Action.MutationFinished(Result.success(connectedManaged), "Default model updated.")) {
            it.copy(
                isMutating = false,
                managed = connectedManaged,
                statusNotice = "Default model updated.",
            )
        }
        assertNotNull(store.state.providerConnect)
        store.send(ServerConfigFeature.Action.ProviderConnectDismissed) {
            it.copy(providerConnect = null)
        }
        assertNull(store.state.providerConnect)
        assertEquals(listOf(Haptic.confirm.name), haptics.value)
        store.finish()
    }

    @Test
    fun brandLogosAndUiSanitizersHideInternalPathsAndPreserveLogos() {
        val anthropic = BrandLogos.resolve("anthropic")
        assertNotNull(anthropic)
        assertTrue(anthropic!!.isColor)
        assertEquals("file:///android_asset/provider-logos/anthropic.svg", anthropic.uri)

        val google = BrandLogos.resolve("google")
        assertNotNull(google)
        assertTrue(google!!.isColor)

        val openai = BrandLogos.resolve("openai")
        assertNotNull(openai)
        assertFalse(openai!!.isColor)

        assertEquals("anthropic", BrandLogos.resolve("claude")?.key)
        assertEquals("opencode", BrandLogos.resolve("redcode")?.key)
        assertEquals("Redcode", ServerBrand.displayProviderName("opencode", "OpenCode"))
        assertNull(BrandLogos.resolve("nonexistent-provider-xyz"))

        assertEquals(
            "Connection Failed",
            sanitizeUserError("/data/user/0/ai.redcode.mobilecode/files/ubuntu-rootfs/root/.config/opencode/opencode.json missing", "Connection Failed"),
        )
        assertEquals("Invalid API key.", sanitizeUserError("Invalid API key.", "Connection Failed"))

        val catalog = listOf(OpenCodeModel(modelID = "gpt-5.2", providerID = "openai", name = "GPT 5.2"))
        assertEquals("GPT 5.2", displayModelName("openai/gpt-5.2", catalog))
        assertEquals("Claude Sonnet 4", displayModelName("anthropic/claude-sonnet-4", emptyList()))
    }
}
