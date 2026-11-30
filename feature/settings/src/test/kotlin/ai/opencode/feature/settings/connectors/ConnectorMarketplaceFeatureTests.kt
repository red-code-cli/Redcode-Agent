package ai.opencode.feature.settings.connectors

import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.settings.SettingsFeature
import ai.opencode.feature.settings.SettingsPage
import ai.opencode.server.connectors.ConnectorCatalog
import ai.opencode.server.connectors.ConnectorCategory
import ai.opencode.server.connectors.ConnectorConnectInput
import ai.opencode.server.connectors.ConnectorConnectionStatus
import ai.opencode.server.connectors.ConnectorMarketplaceClient
import ai.opencode.server.connectors.ConnectorMarketplaceState
import ai.opencode.server.connectors.ConnectorRuntimeRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ConnectorMarketplaceFeatureTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun filteringSearchAndStatusWorkAcrossCategories() {
        val youtubeRuntime = ConnectorRuntimeRecord(
            connectorId = "youtube",
            connectionStatus = ConnectorConnectionStatus.Connected,
            installedInOpenCode = true,
        )
        val state = ConnectorMarketplaceFeature.State(
            marketplace = ConnectorMarketplaceState(
                runtimeById = mapOf("youtube" to youtubeRuntime),
            ),
            searchQuery = "YouTube",
        )
        val sections = state.filteredSections()
        val categories = sections.map { it.first }
        assertTrue(ConnectorCategory.GoogleEcosystem in categories)
        assertTrue(ConnectorCategory.SocialMedia in categories)

        val connectedOnly = state.copy(
            searchQuery = "",
            selectedCategory = null,
            statusFilter = ConnectorStatusFilter.Connected,
        ).filteredSections().flatMap { it.second }.distinctBy { it.id }
        assertEquals(listOf("youtube"), connectedOnly.map { it.id })
    }

    @Test
    fun settingsFeaturePushesAndClearsConnectorsPage() = runTest {
        val store = TestStore(
            SettingsFeature.State(),
            SettingsFeature(),
            this,
        )
        store.send(SettingsFeature.Action.PagePushed(SettingsPage.Connectors)) {
            it.copy(
                path = listOf(SettingsPage.Connectors),
                connectors = ConnectorMarketplaceFeature.State(),
            )
        }
        assertNotNull(store.state.connectors)

        store.send(SettingsFeature.Action.BackTapped) {
            it.copy(path = emptyList(), connectors = null)
        }
        assertNull(store.state.connectors)
    }

    @Test
    fun plusTapOpensSheetAndConnectSubmitsThroughClient() = runTest {
        val marketplaceFlow = MutableStateFlow(ConnectorMarketplaceState())
        var capturedInput: ConnectorConnectInput? = null
        val client = object : ConnectorMarketplaceClient {
            override val state: StateFlow<ConnectorMarketplaceState> = marketplaceFlow
            override suspend fun refreshAll(queryRegistry: Boolean) {}
            override suspend fun connect(input: ConnectorConnectInput): Result<ConnectorRuntimeRecord> {
                capturedInput = input
                val record = ConnectorRuntimeRecord(
                    connectorId = input.connectorId,
                    connectionStatus = ConnectorConnectionStatus.Connected,
                    activeAuthType = input.authType,
                    installedInOpenCode = true,
                )
                marketplaceFlow.value = marketplaceFlow.value.copy(
                    runtimeById = marketplaceFlow.value.runtimeById + (input.connectorId to record),
                )
                return Result.success(record)
            }
            override suspend fun reconnect(connectorId: String) = Result.success(ConnectorRuntimeRecord(connectorId))
            override suspend fun disconnect(connectorId: String, revokeToken: Boolean) = Result.success(Unit)
            override suspend fun checkHealth(connectorId: String) = Result.success(ConnectorRuntimeRecord(connectorId))
            override suspend fun rollbackOpenCodeConfig() = Result.success(Unit)
            override suspend fun handleOAuthRedirectUri(uriString: String) = false
            override fun clearBanners() {}
        }

        val store = TestStore(
            ConnectorMarketplaceFeature.State(),
            ConnectorMarketplaceFeature(),
            this,
        ) {
            this[HapticsClient] = HapticsClient(play = {})
            this[ConnectorMarketplaceClient] = client
        }

        val github = ConnectorCatalog.findById("github")!!
        store.send(ConnectorMarketplaceFeature.Action.PlusTapped("github")) {
            it.copy(
                activeConnectorId = "github",
                selectedAuthType = github.authType,
                customEndpointInput = github.mcpSpec?.remoteUrl.orEmpty(),
            )
        }
        store.send(ConnectorMarketplaceFeature.Action.SecretChanged("ghp_verified_test")) {
            it.copy(secretInput = "ghp_verified_test")
        }
        store.send(ConnectorMarketplaceFeature.Action.ConnectSubmitted)
        store.receive(
            ConnectorMarketplaceFeature.Action.OperationFinished(
                connectorId = "github",
                success = true,
                message = "Verified & registered '${github.uniqueMcpKey}' in OpenCode MCP.",
            ),
        ) {
            it.copy(
                secretInput = "",
                testResultMessage = "Verified & registered '${github.uniqueMcpKey}' in OpenCode MCP.",
                testResultSuccess = true,
            )
        }
        assertEquals("github", capturedInput?.connectorId)
        assertEquals("ghp_verified_test", capturedInput?.secretToken)
    }
}
