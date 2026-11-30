package ai.opencode.feature.settings.connectors

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.cancellable
import ai.opencode.feature.settings.serverdetails.OpenURLClient
import ai.opencode.server.connectors.ConnectorAuthType
import ai.opencode.server.connectors.ConnectorCatalog
import ai.opencode.server.connectors.ConnectorCategory
import ai.opencode.server.connectors.ConnectorConnectInput
import ai.opencode.server.connectors.ConnectorConnectionStatus
import ai.opencode.server.connectors.ConnectorMarketplaceClient
import ai.opencode.server.connectors.ConnectorMarketplaceState
import ai.opencode.server.connectors.ConnectorMetadata
import ai.opencode.server.connectors.ConnectorRuntimeRecord
import java.net.URI

enum class ConnectorStatusFilter(val label: String) {
    All("All"),
    Connected("Connected"),
    Available("Available"),
    Disconnected("Disconnected"),
    ComingSoon("Coming Soon"),
    Unsupported("Unsupported"),
}

class ConnectorMarketplaceFeature : Reducer<ConnectorMarketplaceFeature.State, ConnectorMarketplaceFeature.Action> {

    data class State(
        val marketplace: ConnectorMarketplaceState = ConnectorMarketplaceState(),
        val searchQuery: String = "",
        val selectedCategory: ConnectorCategory? = null,
        val statusFilter: ConnectorStatusFilter = ConnectorStatusFilter.All,
        val activeConnectorId: String? = null,
        val showRegistrySheet: Boolean = false,
        val selectedAuthType: ConnectorAuthType? = null,
        val secretInput: String = "",
        val secondarySecretInput: String = "",
        val customClientIdInput: String = "",
        val customEndpointInput: String = "",
        val confirmFinancialWrites: Boolean = false,
        val testResultMessage: String? = null,
        val testResultSuccess: Boolean? = null,
    ) {
        val activeConnector: ConnectorMetadata?
            get() = activeConnectorId?.let(ConnectorCatalog::findById)

        val activeRuntime: ConnectorRuntimeRecord?
            get() = activeConnectorId?.let { marketplace.runtimeById[it] }

        fun effectiveStatus(connector: ConnectorMetadata): ConnectorConnectionStatus =
            marketplace.effectiveStatus(connector)

        fun filteredSections(): List<Pair<ConnectorCategory, List<ConnectorMetadata>>> {
            val categories = selectedCategory?.let { listOf(it) } ?: ConnectorCategory.entries
            val query = searchQuery.trim()
            return categories.mapNotNull { category ->
                val list = ConnectorCatalog.forCategory(category).filter { connector ->
                    val statusMatches = when (statusFilter) {
                        ConnectorStatusFilter.All -> true
                        ConnectorStatusFilter.Connected -> effectiveStatus(connector) == ConnectorConnectionStatus.Connected
                        ConnectorStatusFilter.Available -> effectiveStatus(connector) == ConnectorConnectionStatus.Available
                        ConnectorStatusFilter.Disconnected -> effectiveStatus(connector) == ConnectorConnectionStatus.Disconnected
                        ConnectorStatusFilter.ComingSoon -> effectiveStatus(connector) == ConnectorConnectionStatus.ComingSoon
                        ConnectorStatusFilter.Unsupported -> effectiveStatus(connector) == ConnectorConnectionStatus.Unsupported
                    }
                    if (!statusMatches) return@filter false
                    if (query.isEmpty()) return@filter true
                    val q = query.lowercase()
                    connector.displayName.lowercase().contains(q) ||
                        connector.id.lowercase().contains(q) ||
                        connector.description.lowercase().contains(q) ||
                        connector.primaryCategory.title.lowercase().contains(q) ||
                        connector.aliases.any { it.lowercase().contains(q) } ||
                        connector.supportedTools.any { it.name.lowercase().contains(q) }
                }
                if (list.isEmpty()) null else category to list
            }
        }
    }

    sealed interface Action {
        data object Task : Action
        data class MarketplaceUpdated(val marketplace: ConnectorMarketplaceState) : Action
        data class SearchQueryChanged(val query: String) : Action
        data class CategorySelected(val category: ConnectorCategory?) : Action
        data class StatusFilterSelected(val filter: ConnectorStatusFilter) : Action
        data class RefreshTapped(val queryRegistry: Boolean = true) : Action
        data class ConnectorTapped(val connectorId: String) : Action
        data class PlusTapped(val connectorId: String) : Action
        data object DismissSheet : Action
        data class AuthTypeSelected(val authType: ConnectorAuthType) : Action
        data class SecretChanged(val value: String) : Action
        data class SecondarySecretChanged(val value: String) : Action
        data class CustomClientIdChanged(val value: String) : Action
        data class CustomEndpointChanged(val value: String) : Action
        data class FinancialConfirmationToggled(val confirmed: Boolean) : Action
        data object ConnectSubmitted : Action
        data class ReconnectTapped(val connectorId: String) : Action
        data class DisconnectTapped(val connectorId: String, val revokeToken: Boolean = true) : Action
        data class TestConnectionTapped(val connectorId: String) : Action
        data object RollbackConfigTapped : Action
        data class OpenUrlTapped(val url: String) : Action
        data class RegistrySheetToggled(val show: Boolean) : Action
        data object DismissBanner : Action
        data class OperationFinished(
            val connectorId: String,
            val success: Boolean,
            val message: String,
        ) : Action
    }

    private object ObserveCancelId

    override fun reduce(state: State, action: Action): Reduced<State, Action> = when (action) {
        Action.Task -> Reduced(
            state,
            Effect.merge(
                Effect.run<Action> { send ->
                    val client = dependency(ConnectorMarketplaceClient)
                    client.state.collect { latest ->
                        send(Action.MarketplaceUpdated(latest))
                    }
                }.cancellable(ObserveCancelId, cancelInFlight = true),
                Effect.run<Action> { _ ->
                    dependency(ConnectorMarketplaceClient).refreshAll(queryRegistry = false)
                },
            ),
        )

        is Action.MarketplaceUpdated -> Reduced(state.copy(marketplace = action.marketplace))

        is Action.SearchQueryChanged -> Reduced(state.copy(searchQuery = action.query))

        is Action.CategorySelected -> Reduced(
            state.copy(selectedCategory = action.category),
            Effect.run { _ -> dependency(HapticsClient).play(Haptic.selection) },
        )

        is Action.StatusFilterSelected -> Reduced(
            state.copy(statusFilter = action.filter),
            Effect.run { _ -> dependency(HapticsClient).play(Haptic.selection) },
        )

        is Action.RefreshTapped -> Reduced(
            state,
            Effect.run { _ ->
                dependency(HapticsClient).play(Haptic.tap)
                dependency(ConnectorMarketplaceClient).refreshAll(queryRegistry = action.queryRegistry)
            },
        )

        is Action.ConnectorTapped -> openSheet(state, action.connectorId, haptic = Haptic.tap)

        is Action.PlusTapped -> openSheet(state, action.connectorId, haptic = Haptic.selection)

        Action.DismissSheet -> Reduced(
            state.copy(
                activeConnectorId = null,
                secretInput = "",
                secondarySecretInput = "",
                testResultMessage = null,
                testResultSuccess = null,
            ),
        )

        is Action.AuthTypeSelected -> Reduced(state.copy(selectedAuthType = action.authType, testResultMessage = null))

        is Action.SecretChanged -> Reduced(state.copy(secretInput = action.value))

        is Action.SecondarySecretChanged -> Reduced(state.copy(secondarySecretInput = action.value))

        is Action.CustomClientIdChanged -> Reduced(state.copy(customClientIdInput = action.value))

        is Action.CustomEndpointChanged -> Reduced(state.copy(customEndpointInput = action.value))

        is Action.FinancialConfirmationToggled -> Reduced(state.copy(confirmFinancialWrites = action.confirmed))

        Action.ConnectSubmitted -> {
            val connector = state.activeConnector ?: return Reduced(state)
            val authType = state.selectedAuthType ?: connector.authType
            val input = ConnectorConnectInput(
                connectorId = connector.id,
                authType = authType,
                secretToken = state.secretInput.trim(),
                secondarySecret = state.secondarySecretInput.trim(),
                customClientId = state.customClientIdInput.trim(),
                customEndpointUrl = state.customEndpointInput.trim(),
                confirmFinancialWrites = state.confirmFinancialWrites,
            )
            Reduced(
                state.copy(testResultMessage = null, testResultSuccess = null),
                Effect.run { send ->
                    dependency(HapticsClient).play(Haptic.confirm)
                    val result = dependency(ConnectorMarketplaceClient).connect(input)
                    result.fold(
                        onSuccess = { record ->
                            dependency(HapticsClient).play(Haptic.success)
                            send(
                                Action.OperationFinished(
                                    connectorId = connector.id,
                                    success = true,
                                    message = "Verified & registered '${connector.uniqueMcpKey}' in OpenCode MCP.",
                                ),
                            )
                        },
                        onFailure = { error ->
                            dependency(HapticsClient).play(Haptic.error)
                            send(
                                Action.OperationFinished(
                                    connectorId = connector.id,
                                    success = false,
                                    message = error.message ?: "Couldn’t connect ${connector.displayName}.",
                                ),
                            )
                        },
                    )
                },
            )
        }

        is Action.ReconnectTapped -> {
            val connectorId = action.connectorId
            Reduced(
                state.copy(testResultMessage = null, testResultSuccess = null),
                Effect.run { send ->
                    dependency(HapticsClient).play(Haptic.tap)
                    val result = dependency(ConnectorMarketplaceClient).reconnect(connectorId)
                    result.fold(
                        onSuccess = {
                            dependency(HapticsClient).play(Haptic.success)
                            send(Action.OperationFinished(connectorId, true, "Reconnected and synced with OpenCode."))
                        },
                        onFailure = { error ->
                            dependency(HapticsClient).play(Haptic.error)
                            send(Action.OperationFinished(connectorId, false, error.message ?: "Reconnect failed."))
                        },
                    )
                },
            )
        }

        is Action.DisconnectTapped -> {
            val connectorId = action.connectorId
            Reduced(
                state.copy(testResultMessage = null, testResultSuccess = null),
                Effect.run { send ->
                    dependency(HapticsClient).play(Haptic.warning)
                    val result = dependency(ConnectorMarketplaceClient).disconnect(connectorId, action.revokeToken)
                    result.fold(
                        onSuccess = {
                            dependency(HapticsClient).play(Haptic.cancel)
                            send(Action.OperationFinished(connectorId, true, "Disconnected & removed from OpenCode MCP."))
                        },
                        onFailure = { error ->
                            dependency(HapticsClient).play(Haptic.error)
                            send(Action.OperationFinished(connectorId, false, error.message ?: "Disconnect failed."))
                        },
                    )
                },
            )
        }

        is Action.TestConnectionTapped -> {
            val connectorId = action.connectorId
            Reduced(
                state.copy(testResultMessage = "Verifying live endpoint…", testResultSuccess = null),
                Effect.run { send ->
                    dependency(HapticsClient).play(Haptic.tap)
                    val result = dependency(ConnectorMarketplaceClient).checkHealth(connectorId)
                    result.fold(
                        onSuccess = { record ->
                            dependency(HapticsClient).play(Haptic.success)
                            val toolCount = record.discoveredTools.size
                            send(
                                Action.OperationFinished(
                                    connectorId,
                                    true,
                                    if (toolCount > 0) "Healthy ($toolCount MCP tools verified)" else "Live API check passed.",
                                ),
                            )
                        },
                        onFailure = { error ->
                            dependency(HapticsClient).play(Haptic.error)
                            send(Action.OperationFinished(connectorId, false, error.message ?: "Health check failed."))
                        },
                    )
                },
            )
        }

        Action.RollbackConfigTapped -> Reduced(
            state,
            Effect.run { _ ->
                dependency(HapticsClient).play(Haptic.tap)
                dependency(ConnectorMarketplaceClient).rollbackOpenCodeConfig()
            },
        )

        is Action.OpenUrlTapped -> Reduced(
            state,
            Effect.run { _ ->
                runCatching { dependency(OpenURLClient).open(URI(action.url)) }
            },
        )

        is Action.RegistrySheetToggled -> Reduced(state.copy(showRegistrySheet = action.show))

        Action.DismissBanner -> Reduced(
            state.copy(testResultMessage = null, testResultSuccess = null),
            Effect.run { _ -> dependency(ConnectorMarketplaceClient).clearBanners() },
        )

        is Action.OperationFinished -> {
            val clearSecrets = action.success && state.activeConnectorId == action.connectorId
            Reduced(
                state.copy(
                    secretInput = if (clearSecrets) "" else state.secretInput,
                    secondarySecretInput = if (clearSecrets) "" else state.secondarySecretInput,
                    testResultMessage = action.message,
                    testResultSuccess = action.success,
                ),
            )
        }
    }

    private fun openSheet(state: State, connectorId: String, haptic: Haptic): Reduced<State, Action> {
        val connector = ConnectorCatalog.findById(connectorId) ?: return Reduced(state)
        val runtime = state.marketplace.runtimeById[connectorId]
        return Reduced(
            state.copy(
                activeConnectorId = connectorId,
                selectedAuthType = runtime?.activeAuthType ?: connector.authType,
                secretInput = "",
                secondarySecretInput = "",
                customClientIdInput = "",
                customEndpointInput = connector.mcpSpec?.remoteUrl.orEmpty(),
                confirmFinancialWrites = runtime?.financialWritesConfirmed ?: false,
                testResultMessage = null,
                testResultSuccess = null,
            ),
            Effect.run { _ -> dependency(HapticsClient).play(haptic) },
        )
    }
}
