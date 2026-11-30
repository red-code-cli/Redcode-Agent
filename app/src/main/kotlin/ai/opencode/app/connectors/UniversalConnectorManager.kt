package ai.opencode.app.connectors

import ai.opencode.app.runtime.LOCAL_SERVER_URL
import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.core.sharing.SharedStore
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.ServerSharedKeys
import ai.opencode.server.connectors.ConnectorAuthType
import ai.opencode.server.connectors.ConnectorCatalog
import ai.opencode.server.connectors.ConnectorConnectInput
import ai.opencode.server.connectors.ConnectorConnectionStatus
import ai.opencode.server.connectors.ConnectorCredentialRecord
import ai.opencode.server.connectors.ConnectorKeys
import ai.opencode.server.connectors.ConnectorMarketplaceClient
import ai.opencode.server.connectors.ConnectorMarketplaceState
import ai.opencode.server.connectors.ConnectorMetadata
import ai.opencode.server.connectors.ConnectorRuntimeRecord
import ai.opencode.server.connectors.ConnectorSupportStatus
import ai.opencode.server.connectors.DiscoveredMcpServer
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File

class UniversalConnectorManager(
    private val contextProvider: () -> Context = { dependency(AppContext) },
    private val storeProvider: () -> SharedStore = { dependency(SharedStore) },
    private val openCodeClientProvider: () -> OpenCodeClient = { dependency(OpenCodeClient) },
    runtimeBaseDirProvider: (() -> File)? = null,
    oauthManagerOverride: UniversalOAuthManager? = null,
    verifierOverride: ConnectorVerificationClient? = null,
    registryClientOverride: McpRegistryDiscoveryClient? = null,
    private val nowMillisProvider: () -> Long = { System.currentTimeMillis() },
    private val findConnector: (String) -> ConnectorMetadata? = ConnectorCatalog::findById,
) : ConnectorMarketplaceClient {

    private val mutex = Mutex()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val configManager = OpenCodeMcpConfigManager(
        runtimeBaseDirProvider = runtimeBaseDirProvider ?: { contextProvider().filesDir },
    )

    private val oauthManager: UniversalOAuthManager by lazy {
        oauthManagerOverride ?: UniversalOAuthManager(
            browserLauncher = AndroidOAuthBrowserLauncher(contextProvider),
        )
    }

    private val verificationClient: ConnectorVerificationClient by lazy {
        verifierOverride ?: ConnectorVerificationClient()
    }

    private val registryClient: McpRegistryDiscoveryClient by lazy {
        registryClientOverride ?: McpRegistryDiscoveryClient()
    }

    private val _state = MutableStateFlow(loadInitialState())
    override val state: StateFlow<ConnectorMarketplaceState> = _state.asStateFlow()

    private val sharedStore: SharedStore
        get() = storeProvider()

    private fun loadInitialState(): ConnectorMarketplaceState {
        val records = loadPersistedRecords()
        val cachedRegistry = loadPersistedRegistry()
        return ConnectorMarketplaceState(
            catalog = ConnectorCatalog.all,
            runtimeById = records,
            discoveredFromRegistry = cachedRegistry,
            openCodeConfigPath = configManager.primaryConfigFile().absolutePath,
            backupAvailable = configManager.hasBackup(),
        )
    }

    override suspend fun refreshAll(queryRegistry: Boolean) {
        _state.update { it.copy(isRefreshing = true, errorBanner = null) }
        try {
            // Reconcile persisted connected entries with OpenCode config & live MCP status without overwriting custom servers.
            val currentRecords = loadPersistedRecords().toMutableMap()
            val configKeys = configManager.readExistingMcpKeys()

            // Re-sync connected entries into opencode.json if runtime appeared after first setup.
            if (configManager.isRuntimePresentOnDisk()) {
                for ((id, record) in currentRecords) {
                    if (record.connectionStatus == ConnectorConnectionStatus.Connected) {
                        val connector = findConnector(id) ?: continue
                        if (connector.uniqueMcpKey !in configKeys) {
                            val cred = loadCredential(id)
                            if (cred != null) {
                                configManager.upsertConnector(connector, cred, record.financialWritesConfirmed)
                            }
                        }
                    }
                }
            }

            // Query live OpenCode server /api/mcp status if connected.
            val server = activeOpenCodeServer()
            if (server != null) {
                runCatching {
                    val caps = openCodeClientProvider().serverCapabilities(server)
                    val liveByKey = caps.mcpServers.associateBy { it.name }
                    for ((id, record) in currentRecords.toMap()) {
                        val connector = findConnector(id) ?: continue
                        val live = liveByKey[connector.uniqueMcpKey] ?: continue
                        val updatedStatus = when (live.status) {
                            is ai.opencode.server.model.OpenCodeMCPServer.Status.Connected -> ConnectorConnectionStatus.Connected
                            is ai.opencode.server.model.OpenCodeMCPServer.Status.NeedsAuth -> ConnectorConnectionStatus.NeedsAuth
                            is ai.opencode.server.model.OpenCodeMCPServer.Status.Failed -> ConnectorConnectionStatus.Error
                            else -> record.connectionStatus
                        }
                        if (updatedStatus != record.connectionStatus) {
                            currentRecords[id] = record.copy(connectionStatus = updatedStatus)
                        }
                    }
                }
            }

            persistRecords(currentRecords)

            var registryList = _state.value.discoveredFromRegistry
            if (queryRegistry) {
                registryClient.discoverServers(limit = 40).onSuccess { discovered ->
                    if (discovered.isNotEmpty()) {
                        registryList = discovered
                        persistRegistry(discovered)
                    }
                }
            }

            _state.update {
                it.copy(
                    runtimeById = currentRecords,
                    discoveredFromRegistry = registryList,
                    openCodeConfigPath = configManager.primaryConfigFile().absolutePath,
                    backupAvailable = configManager.hasBackup(),
                    isRefreshing = false,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            AppLog.app.error { "connector refresh failed: ${error.javaClass.simpleName}" }
            _state.update {
                it.copy(
                    isRefreshing = false,
                    errorBanner = error.message ?: "Could not refresh connector state.",
                )
            }
        }
    }

    override suspend fun connect(input: ConnectorConnectInput): Result<ConnectorRuntimeRecord> = mutex.withLock {
        val connector = findConnector(input.connectorId)
            ?: return@withLock Result.failure(IllegalArgumentException("Unknown connector: ${input.connectorId}"))

        if (connector.supportStatus != ConnectorSupportStatus.Available) {
            val reason = connector.unsupportedRequirements
                ?: "${connector.displayName} is marked ${connector.supportStatus.label}."
            return@withLock Result.failure(IllegalStateException(reason))
        }

        val isOAuth = input.authType == ConnectorAuthType.OAuth21PkceDcr || input.authType == ConnectorAuthType.OAuth2Pkce
        _state.update {
            it.copy(
                busyConnectorId = connector.id,
                authInProgressConnectorId = if (isOAuth) connector.id else null,
                errorBanner = null,
                statusBanner = null,
            )
        }

        return@withLock try {
            val credential = when (input.authType) {
                ConnectorAuthType.OAuth21PkceDcr, ConnectorAuthType.OAuth2Pkce -> {
                    oauthManager.authenticate(
                        connector = connector,
                        customClientId = input.customClientId,
                        customEndpointUrl = input.customEndpointUrl,
                    ).getOrThrow()
                }
                ConnectorAuthType.NoneRequired -> {
                    ConnectorCredentialRecord(
                        connectorId = connector.id,
                        authType = ConnectorAuthType.NoneRequired,
                        customEndpointUrl = input.customEndpointUrl.trim(),
                    )
                }
                ConnectorAuthType.PersonalAccessToken,
                ConnectorAuthType.ApiKey,
                ConnectorAuthType.BotToken,
                -> {
                    val secret = input.secretToken.trim()
                    if (secret.isEmpty()) {
                        error("Enter your ${input.authType.label} to connect ${connector.displayName}")
                    }
                    ConnectorCredentialRecord(
                        connectorId = connector.id,
                        authType = input.authType,
                        accessToken = secret,
                        secondarySecret = input.secondarySecret.trim(),
                        customEndpointUrl = input.customEndpointUrl.trim(),
                    )
                }
            }

            // Live API verification against the external service before persisting Connected status.
            val verify = verificationClient.verifyConnection(connector, credential).getOrThrow()
            val finalCred = credential.copy(accountLabel = verify.accountLabel)

            saveCredential(connector.id, finalCred)
            val savedPath = configManager.upsertConnector(
                connector = connector,
                credential = finalCred,
                financialWritesConfirmed = input.confirmFinancialWrites,
            ).getOrThrow()

            // Register live with running OpenCode server cleanly; isolate failures from config save.
            syncLiveOpenCodeServer(connector, finalCred, connect = true)

            val record = ConnectorRuntimeRecord(
                connectorId = connector.id,
                connectionStatus = ConnectorConnectionStatus.Connected,
                activeAuthType = input.authType,
                accountLabel = verify.accountLabel,
                grantedScopes = finalCred.grantedScopes,
                discoveredTools = verify.discoveredTools,
                installedInOpenCode = true,
                openCodeConfigPath = savedPath,
                lastVerifiedAtMillis = nowMillisProvider(),
                lastError = null,
                financialWritesConfirmed = input.confirmFinancialWrites,
            )

            updateAndPersistRecord(connector.id, record)
            _state.update {
                it.copy(
                    busyConnectorId = null,
                    authInProgressConnectorId = null,
                    openCodeConfigPath = savedPath,
                    backupAvailable = configManager.hasBackup(),
                    statusBanner = "${connector.displayName} connected and registered in OpenCode",
                )
            }
            Result.success(record)
        } catch (cancelled: CancellationException) {
            _state.update { it.copy(busyConnectorId = null, authInProgressConnectorId = null) }
            throw cancelled
        } catch (error: Throwable) {
            val safeMessage = error.message ?: "Failed to connect ${connector.displayName}"
            val failedRecord = (_state.value.runtimeById[connector.id] ?: ConnectorRuntimeRecord(connector.id)).copy(
                connectionStatus = ConnectorConnectionStatus.Error,
                lastError = safeMessage,
            )
            updateAndPersistRecord(connector.id, failedRecord)
            _state.update {
                it.copy(
                    busyConnectorId = null,
                    authInProgressConnectorId = null,
                    errorBanner = safeMessage,
                )
            }
            Result.failure(error)
        }
    }

    override suspend fun reconnect(connectorId: String): Result<ConnectorRuntimeRecord> = mutex.withLock {
        val connector = findConnector(connectorId)
            ?: return@withLock Result.failure(IllegalArgumentException("Unknown connector: $connectorId"))
        val existingCred = loadCredential(connectorId)
            ?: return@withLock Result.failure(IllegalStateException("No saved credentials found for ${connector.displayName}; please connect again."))

        _state.update { it.copy(busyConnectorId = connectorId, errorBanner = null) }
        return@withLock try {
            val refreshed = oauthManager.refreshTokenIfNeeded(existingCred, nowMillisProvider()).getOrThrow()
            val verify = verificationClient.verifyConnection(connector, refreshed).getOrThrow()
            val finalCred = refreshed.copy(accountLabel = verify.accountLabel)
            saveCredential(connectorId, finalCred)

            val prev = _state.value.runtimeById[connectorId]
            val confirmedFinancial = prev?.financialWritesConfirmed ?: false
            val savedPath = configManager.upsertConnector(connector, finalCred, confirmedFinancial).getOrThrow()
            syncLiveOpenCodeServer(connector, finalCred, connect = true)

            val updated = ConnectorRuntimeRecord(
                connectorId = connectorId,
                connectionStatus = ConnectorConnectionStatus.Connected,
                activeAuthType = finalCred.authType,
                accountLabel = verify.accountLabel,
                grantedScopes = finalCred.grantedScopes,
                discoveredTools = verify.discoveredTools,
                installedInOpenCode = true,
                openCodeConfigPath = savedPath,
                lastVerifiedAtMillis = nowMillisProvider(),
                lastError = null,
                financialWritesConfirmed = confirmedFinancial,
            )
            updateAndPersistRecord(connectorId, updated)
            _state.update {
                it.copy(
                    busyConnectorId = null,
                    openCodeConfigPath = savedPath,
                    backupAvailable = configManager.hasBackup(),
                    statusBanner = "${connector.displayName} reconnected",
                )
            }
            Result.success(updated)
        } catch (cancelled: CancellationException) {
            _state.update { it.copy(busyConnectorId = null) }
            throw cancelled
        } catch (error: Throwable) {
            val msg = error.message ?: "Reconnect failed for ${connector.displayName}"
            val failed = (_state.value.runtimeById[connectorId] ?: ConnectorRuntimeRecord(connectorId)).copy(
                connectionStatus = ConnectorConnectionStatus.NeedsAuth,
                lastError = msg,
            )
            updateAndPersistRecord(connectorId, failed)
            _state.update { it.copy(busyConnectorId = null, errorBanner = msg) }
            Result.failure(error)
        }
    }

    override suspend fun checkHealth(connectorId: String): Result<ConnectorRuntimeRecord> =
        reconnect(connectorId)

    override suspend fun disconnect(connectorId: String, revokeToken: Boolean): Result<Unit> = mutex.withLock {
        val connector = findConnector(connectorId)
            ?: return@withLock Result.failure(IllegalArgumentException("Unknown connector: $connectorId"))

        _state.update { it.copy(busyConnectorId = connectorId, errorBanner = null, statusBanner = null) }
        return@withLock try {
            val cred = loadCredential(connectorId)
            if (revokeToken && cred != null) {
                runCatching { oauthManager.revokeToken(cred) }
            }
            if (cred != null) {
                syncLiveOpenCodeServer(connector, cred, connect = false)
            }
            val savedPath = configManager.removeConnector(connectorId).getOrThrow()
            clearCredential(connectorId)

            val disconnected = ConnectorRuntimeRecord(
                connectorId = connectorId,
                connectionStatus = ConnectorConnectionStatus.Disconnected,
                installedInOpenCode = false,
                openCodeConfigPath = savedPath,
                lastVerifiedAtMillis = nowMillisProvider(),
            )
            updateAndPersistRecord(connectorId, disconnected)
            _state.update {
                it.copy(
                    busyConnectorId = null,
                    openCodeConfigPath = savedPath,
                    backupAvailable = configManager.hasBackup(),
                    statusBanner = "${connector.displayName} disconnected cleanly",
                )
            }
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            _state.update { it.copy(busyConnectorId = null) }
            throw cancelled
        } catch (error: Throwable) {
            _state.update {
                it.copy(
                    busyConnectorId = null,
                    errorBanner = error.message ?: "Could not disconnect ${connector.displayName}",
                )
            }
            Result.failure(error)
        }
    }

    override suspend fun rollbackOpenCodeConfig(): Result<Unit> = mutex.withLock {
        val res = configManager.rollbackLastBackup()
        return@withLock res.map { path ->
            _state.update {
                it.copy(
                    openCodeConfigPath = path,
                    backupAvailable = configManager.hasBackup(),
                    statusBanner = "Restored OpenCode configuration from backup",
                )
            }
        }
    }

    override suspend fun handleOAuthRedirectUri(uriString: String): Boolean =
        oauthManager.handleRedirectUri(uriString)

    override fun clearBanners() {
        _state.update { it.copy(statusBanner = null, errorBanner = null) }
    }

    /**
     * Provides in-memory `{env:REDCODE_MCP_<ID>_TOKEN}` values to the local OpenCode process
     * from Keychain so plain-text tokens never live inside `opencode.json`.
     */
    fun buildOpenCodeEnvVars(): Map<String, String> {
        val records = _state.value.runtimeById
        val result = LinkedHashMap<String, String>()
        for ((id, record) in records) {
            if (record.connectionStatus != ConnectorConnectionStatus.Connected) continue
            val cred = loadCredential(id) ?: continue
            if (cred.accessToken.isBlank()) continue
            val prefix = "REDCODE_MCP_${id.uppercase().replace(Regex("[^A-Z0-9]"), "_")}"
            result["${prefix}_TOKEN"] = cred.accessToken
            if (cred.secondarySecret.isNotBlank()) {
                result["${prefix}_SECONDARY"] = cred.secondarySecret
            }
        }
        return result
    }

    private suspend fun syncLiveOpenCodeServer(
        connector: ai.opencode.server.connectors.ConnectorMetadata,
        credential: ConnectorCredentialRecord,
        connect: Boolean,
    ) {
        val server = activeOpenCodeServer() ?: return
        val client = runCatching { openCodeClientProvider() }.getOrNull() ?: return
        if (connect) {
            runCatching {
                val cfgJson = configManager.buildLiveMcpConfigJson(connector, credential)
                client.addMcpServer(server, connector.uniqueMcpKey, cfgJson)
            }
        }
        runCatching {
            client.setMCPConnected(server, connector.uniqueMcpKey, connect)
        }
    }

    private fun activeOpenCodeServer(): OpenCodeServer? = runCatching {
        val saved = sharedStore.reference(ServerSharedKeys.savedServer).value
        if (saved != null) return@runCatching saved
        val list = sharedStore.reference(ServerSharedKeys.savedServers).value
        list.firstOrNull { it.url == LOCAL_SERVER_URL } ?: list.firstOrNull()
    }.getOrNull()

    private fun loadCredential(connectorId: String): ConnectorCredentialRecord? = runCatching {
        val raw = sharedStore.reference(ConnectorKeys.credentialKey(connectorId)).value
        if (raw.isBlank()) null else json.decodeFromString(ConnectorCredentialRecord.serializer(), raw)
    }.getOrNull()

    private fun saveCredential(connectorId: String, record: ConnectorCredentialRecord) {
        val encoded = json.encodeToString(ConnectorCredentialRecord.serializer(), record)
        sharedStore.reference(ConnectorKeys.credentialKey(connectorId)).set(encoded)
        runCatching { sharedStore.flush() }
    }

    private fun clearCredential(connectorId: String) {
        sharedStore.reference(ConnectorKeys.credentialKey(connectorId)).set("")
        runCatching { sharedStore.flush() }
    }

    private fun updateAndPersistRecord(connectorId: String, record: ConnectorRuntimeRecord) {
        val updated = _state.value.runtimeById.toMutableMap()
        updated[connectorId] = record
        persistRecords(updated)
        _state.update { it.copy(runtimeById = updated) }
    }

    private fun loadPersistedRecords(): Map<String, ConnectorRuntimeRecord> = runCatching {
        val raw = sharedStore.reference(ConnectorKeys.runtimeRecordsJson).value
        if (raw.isBlank()) emptyMap()
        else json.decodeFromString(MapSerializer(String.serializer(), ConnectorRuntimeRecord.serializer()), raw)
    }.getOrDefault(emptyMap())

    private fun persistRecords(records: Map<String, ConnectorRuntimeRecord>) {
        runCatching {
            val encoded = json.encodeToString(
                MapSerializer(String.serializer(), ConnectorRuntimeRecord.serializer()),
                records,
            )
            sharedStore.reference(ConnectorKeys.runtimeRecordsJson).set(encoded)
            sharedStore.flush()
        }
    }

    private fun loadPersistedRegistry(): List<DiscoveredMcpServer> = runCatching {
        val raw = sharedStore.reference(ConnectorKeys.registryCacheJson).value
        if (raw.isBlank()) emptyList()
        else json.decodeFromString(ListSerializer(DiscoveredMcpServer.serializer()), raw)
    }.getOrDefault(emptyList())

    private fun persistRegistry(servers: List<DiscoveredMcpServer>) {
        runCatching {
            val encoded = json.encodeToString(ListSerializer(DiscoveredMcpServer.serializer()), servers)
            sharedStore.reference(ConnectorKeys.registryCacheJson).set(encoded)
        }
    }
}
