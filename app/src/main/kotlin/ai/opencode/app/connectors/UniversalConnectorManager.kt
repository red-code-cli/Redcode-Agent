package ai.opencode.app.connectors

import ai.opencode.app.runtime.LOCAL_SERVER_URL
import ai.opencode.core.auth.AuthClient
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
import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File

class UniversalConnectorManager(
    private val contextProvider: () -> Context = { dependency(AppContext) },
    private val storeProvider: () -> SharedStore = { dependency(SharedStore) },
    private val openCodeClientProvider: () -> OpenCodeClient = { dependency(OpenCodeClient) },
    private val runtimeBaseDirProvider: (() -> File)? = null,
    oauthManagerOverride: UniversalOAuthManager? = null,
    private val verifierOverride: ConnectorVerificationClient? = null,
    registryClientOverride: McpRegistryDiscoveryClient? = null,
    private val nowMillisProvider: () -> Long = { System.currentTimeMillis() },
    private val findConnector: ((String) -> ConnectorMetadata?)? = null,
) : ConnectorMarketplaceClient {

    private val mutex = Mutex()
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    @Volatile
    private var activeUid: String? = null

    @Volatile
    private var activeUserEmail: String? = null

    private val providersRegistry: BundledProvidersRegistry? by lazy {
        runCatching {
            val ctx = contextProvider()
            BundledProvidersRegistry { ctx }
        }.getOrNull()
    }

    private val configManager = OpenCodeMcpConfigManager(
        runtimeBaseDirProvider = runtimeBaseDirProvider ?: { contextProvider().filesDir },
        activeUidProvider = { activeUid },
    )

    private val oauthManager: UniversalOAuthManager by lazy {
        oauthManagerOverride ?: UniversalOAuthManager(
            browserLauncher = AndroidOAuthBrowserLauncher(contextProvider),
            appAuthLauncher = { req -> OAuthAuthActivity.authorize(contextProvider(), req) },
            cloudFunctionBaseUrlProvider = { providersRegistry?.cloudFunctionBaseUrl().orEmpty() },
            firebaseIdTokenProvider = { runCatching { dependency(AuthClient).getIdToken(false) }.getOrNull() },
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

    private val firestore: FirebaseFirestore?
        get() = runCatching {
            val ctx = contextProvider()
            if (FirebaseApp.getApps(ctx).isEmpty()) null else FirebaseFirestore.getInstance()
        }.getOrNull()

    private fun currentCatalog(): List<ConnectorMetadata> =
        providersRegistry?.buildCatalog() ?: ConnectorCatalog.all

    private fun resolveConnector(id: String): ConnectorMetadata? {
        findConnector?.invoke(id)?.let { return it }
        return currentCatalog().firstOrNull { it.id == id } ?: ConnectorCatalog.findById(id)
    }

    private fun loadInitialState(): ConnectorMarketplaceState {
        val records = loadPersistedRecords()
        val cachedRegistry = loadPersistedRegistry()
        return ConnectorMarketplaceState(
            catalog = currentCatalog(),
            runtimeById = records,
            discoveredFromRegistry = cachedRegistry,
            openCodeConfigPath = configManager.primaryConfigFile().absolutePath,
            backupAvailable = configManager.hasBackup(),
        )
    }

    fun setActiveUser(uid: String?, email: String?) {
        val cleanUid = uid?.trim()?.takeIf { it.isNotEmpty() }
        val cleanEmail = email?.trim()?.takeIf { it.isNotEmpty() }
        if (activeUid == cleanUid && activeUserEmail == cleanEmail) return
        activeUid = cleanUid
        activeUserEmail = cleanEmail
        if (cleanUid != null) {
            migrateLegacyConnectorsIfNeeded(cleanUid)
        }
        val records = loadPersistedRecords(cleanUid)
        _state.update {
            it.copy(
                catalog = currentCatalog(),
                runtimeById = records,
                openCodeConfigPath = configManager.primaryConfigFile().absolutePath,
                backupAvailable = configManager.hasBackup(),
                errorBanner = null,
                statusBanner = null,
            )
        }
        if (cleanUid != null) {
            backgroundScope.launch {
                runCatching { refreshAll(queryRegistry = false) }
            }
        }
    }

    suspend fun purgeUserConnectorsAndTokens(uid: String) = mutex.withLock {
        val records = loadPersistedRecords(uid)
        val allIds = (records.keys + currentCatalog().map { it.id }).toSet()
        for (id in allIds) {
            val cred = loadCredential(id, uid)
            if (cred != null) {
                runCatching { oauthManager.revokeToken(cred) }
            }
            clearCredential(id, uid)
        }
        sharedStore.reference(ConnectorKeys.runtimeRecordsKey(uid)).set("")
        runCatching { sharedStore.flush() }
        if (activeUid == uid) {
            _state.update { it.copy(runtimeById = emptyMap()) }
        }
    }

    override suspend fun refreshAll(queryRegistry: Boolean) {
        _state.update { it.copy(isRefreshing = true, errorBanner = null) }
        try {
            val uid = activeUid
            val currentRecords = loadPersistedRecords(uid).toMutableMap()

            // Fetch Firestore metadata so a new phone sees previously connected providers as Reconnect.
            if (uid != null) {
                val remoteMeta = fetchFirestoreConnectorMetadata(uid)
                for ((id, meta) in remoteMeta) {
                    val localRecord = currentRecords[id]
                    val localCred = loadCredential(id, uid)
                    if (meta.status == FIRESTORE_CONNECTED && localCred == null) {
                        currentRecords[id] = (localRecord ?: ConnectorRuntimeRecord(id)).copy(
                            connectionStatus = ConnectorConnectionStatus.NeedsAuth,
                            accountLabel = meta.connectedEmail.ifBlank { localRecord?.accountLabel.orEmpty() },
                            installedInOpenCode = false,
                        )
                    } else if (meta.status == FIRESTORE_DISCONNECTED && localCred == null && localRecord != null) {
                        currentRecords[id] = localRecord.copy(
                            connectionStatus = ConnectorConnectionStatus.Disconnected,
                            installedInOpenCode = false,
                        )
                    }
                }
            }

            // Re-sync connected entries into this user's opencode.json if runtime appeared after first setup.
            if (configManager.isRuntimePresentOnDisk()) {
                val configKeys = configManager.readExistingMcpKeys()
                for ((id, record) in currentRecords) {
                    if (record.connectionStatus == ConnectorConnectionStatus.Connected) {
                        val connector = resolveConnector(id) ?: continue
                        val cred = loadCredential(id, uid) ?: continue
                        if (connector.uniqueMcpKey !in configKeys) {
                            configManager.upsertConnector(connector, cred, record.financialWritesConfirmed)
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
                        val connector = resolveConnector(id) ?: continue
                        val live = liveByKey[connector.uniqueMcpKey] ?: continue
                        val updatedStatus = when (live.status) {
                            is ai.opencode.server.model.OpenCodeMCPServer.Status.Connected -> ConnectorConnectionStatus.Connected
                            is ai.opencode.server.model.OpenCodeMCPServer.Status.NeedsAuth -> ConnectorConnectionStatus.NeedsAuth
                            else -> record.connectionStatus
                        }
                        if (updatedStatus != record.connectionStatus) {
                            currentRecords[id] = record.copy(connectionStatus = updatedStatus)
                        }
                    }
                }
            }

            persistRecords(currentRecords, uid)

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
                    catalog = currentCatalog(),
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
                it.copy(isRefreshing = false)
            }
        }
    }

    override suspend fun connect(input: ConnectorConnectInput): Result<ConnectorRuntimeRecord> = mutex.withLock {
        val connector = resolveConnector(input.connectorId)
            ?: return@withLock Result.failure(IllegalArgumentException("Unknown connector: ${input.connectorId}"))

        if (connector.supportStatus != ConnectorSupportStatus.Available) {
            val reason = connector.unsupportedRequirements
                ?: "${connector.displayName} is coming soon."
            return@withLock Result.failure(IllegalStateException(reason))
        }

        val uid = activeUid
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
                        loginHint = activeUserEmail,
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
                        error("API Key ya Token daalein")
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

            // For non-OAuth tokens or test verifier overrides, verify synchronously; for live OAuth, verify quietly in background.
            val shouldVerifySync = !isOAuth || verifierOverride != null
            val finalCred = if (shouldVerifySync) {
                val verify = verificationClient.verifyConnection(connector, credential).getOrThrow()
                credential.copy(accountLabel = verify.accountLabel)
            } else {
                credential.copy(accountLabel = credential.accountLabel.ifBlank { activeUserEmail.orEmpty() })
            }

            saveCredential(connector.id, finalCred, uid)
            val savedPath = configManager.upsertConnector(
                connector = connector,
                credential = finalCred,
                financialWritesConfirmed = input.confirmFinancialWrites,
            ).getOrThrow()

            syncLiveOpenCodeServer(connector, finalCred, connect = true)

            val record = ConnectorRuntimeRecord(
                connectorId = connector.id,
                connectionStatus = ConnectorConnectionStatus.Connected,
                activeAuthType = input.authType,
                accountLabel = finalCred.accountLabel,
                grantedScopes = finalCred.grantedScopes,
                discoveredTools = connector.supportedTools.map { it.name },
                installedInOpenCode = true,
                openCodeConfigPath = savedPath,
                lastVerifiedAtMillis = nowMillisProvider(),
                lastError = null,
                financialWritesConfirmed = input.confirmFinancialWrites,
            )

            updateAndPersistRecord(connector.id, record, uid)
            syncFirestoreConnectorMetadata(
                uid = uid,
                connector = connector,
                status = FIRESTORE_CONNECTED,
                connectedEmail = finalCred.accountLabel.ifBlank { activeUserEmail.orEmpty() },
            )

            _state.update {
                it.copy(
                    busyConnectorId = null,
                    authInProgressConnectorId = null,
                    openCodeConfigPath = savedPath,
                    backupAvailable = configManager.hasBackup(),
                )
            }

            if (!shouldVerifySync) {
                launchQuietBackgroundVerification(connector, finalCred, uid)
            }

            Result.success(record)
        } catch (cancelled: CancellationException) {
            _state.update { it.copy(busyConnectorId = null, authInProgressConnectorId = null) }
            throw cancelled
        } catch (cancelledOAuth: OAuthCancelledException) {
            _state.update { it.copy(busyConnectorId = null, authInProgressConnectorId = null) }
            Result.failure(cancelledOAuth)
        } catch (error: Throwable) {
            AppLog.app.error { "connector connect failed for ${connector.id}: ${error.javaClass.simpleName}" }
            _state.update {
                it.copy(
                    busyConnectorId = null,
                    authInProgressConnectorId = null,
                )
            }
            Result.failure(error)
        }
    }

    private fun launchQuietBackgroundVerification(
        connector: ConnectorMetadata,
        credential: ConnectorCredentialRecord,
        uid: String?,
    ) {
        backgroundScope.launch {
            runCatching {
                val verify = verificationClient.verifyConnection(connector, credential).getOrNull() ?: return@runCatching
                val updatedLabel = verify.accountLabel.ifBlank { credential.accountLabel }
                val updatedCred = credential.copy(accountLabel = updatedLabel)
                saveCredential(connector.id, updatedCred, uid)
                val existing = _state.value.runtimeById[connector.id] ?: return@runCatching
                val updatedRecord = existing.copy(
                    accountLabel = updatedLabel,
                    discoveredTools = verify.discoveredTools.ifEmpty { existing.discoveredTools },
                    lastVerifiedAtMillis = nowMillisProvider(),
                )
                updateAndPersistRecord(connector.id, updatedRecord, uid)
                syncFirestoreConnectorMetadata(
                    uid = uid,
                    connector = connector,
                    status = FIRESTORE_CONNECTED,
                    connectedEmail = updatedLabel.ifBlank { activeUserEmail.orEmpty() },
                )
            }
        }
    }

    override suspend fun reconnect(connectorId: String): Result<ConnectorRuntimeRecord> = mutex.withLock {
        val connector = resolveConnector(connectorId)
            ?: return@withLock Result.failure(IllegalArgumentException("Unknown connector: $connectorId"))
        val uid = activeUid
        val existingCred = loadCredential(connectorId, uid)
        if (existingCred == null) {
            // Re-run interactive connect when no local token exists (e.g., new phone reconnect).
            val authType = connector.authType
            return@withLock connectInternalUnlocked(
                ConnectorConnectInput(connectorId = connectorId, authType = authType),
            )
        }

        _state.update { it.copy(busyConnectorId = connectorId, errorBanner = null) }
        return@withLock try {
            val refreshed = oauthManager.refreshTokenIfNeeded(existingCred, nowMillisProvider()).getOrThrow()
            val verify = verificationClient.verifyConnection(connector, refreshed).getOrNull()
            val finalCred = if (verify != null) refreshed.copy(accountLabel = verify.accountLabel) else refreshed
            saveCredential(connectorId, finalCred, uid)

            val prev = _state.value.runtimeById[connectorId]
            val confirmedFinancial = prev?.financialWritesConfirmed ?: false
            val savedPath = configManager.upsertConnector(connector, finalCred, confirmedFinancial).getOrThrow()
            syncLiveOpenCodeServer(connector, finalCred, connect = true)

            val updated = ConnectorRuntimeRecord(
                connectorId = connectorId,
                connectionStatus = ConnectorConnectionStatus.Connected,
                activeAuthType = finalCred.authType,
                accountLabel = finalCred.accountLabel,
                grantedScopes = finalCred.grantedScopes,
                discoveredTools = verify?.discoveredTools ?: prev?.discoveredTools.orEmpty(),
                installedInOpenCode = true,
                openCodeConfigPath = savedPath,
                lastVerifiedAtMillis = nowMillisProvider(),
                lastError = null,
                financialWritesConfirmed = confirmedFinancial,
            )
            updateAndPersistRecord(connectorId, updated, uid)
            syncFirestoreConnectorMetadata(
                uid = uid,
                connector = connector,
                status = FIRESTORE_CONNECTED,
                connectedEmail = finalCred.accountLabel.ifBlank { activeUserEmail.orEmpty() },
            )
            _state.update {
                it.copy(
                    busyConnectorId = null,
                    openCodeConfigPath = savedPath,
                    backupAvailable = configManager.hasBackup(),
                )
            }
            Result.success(updated)
        } catch (cancelled: CancellationException) {
            _state.update { it.copy(busyConnectorId = null) }
            throw cancelled
        } catch (error: Throwable) {
            AppLog.app.error { "connector reconnect failed for $connectorId: ${error.javaClass.simpleName}" }
            _state.update { it.copy(busyConnectorId = null) }
            Result.failure(error)
        }
    }

    private suspend fun connectInternalUnlocked(input: ConnectorConnectInput): Result<ConnectorRuntimeRecord> {
        val connector = resolveConnector(input.connectorId)
            ?: return Result.failure(IllegalArgumentException("Unknown connector: ${input.connectorId}"))
        val uid = activeUid
        val credential = oauthManager.authenticate(
            connector = connector,
            customClientId = input.customClientId,
            customEndpointUrl = input.customEndpointUrl,
            loginHint = activeUserEmail,
        ).getOrThrow()
        saveCredential(connector.id, credential, uid)
        val savedPath = configManager.upsertConnector(connector, credential, input.confirmFinancialWrites).getOrThrow()
        syncLiveOpenCodeServer(connector, credential, connect = true)
        val record = ConnectorRuntimeRecord(
            connectorId = connector.id,
            connectionStatus = ConnectorConnectionStatus.Connected,
            activeAuthType = input.authType,
            accountLabel = credential.accountLabel.ifBlank { activeUserEmail.orEmpty() },
            grantedScopes = credential.grantedScopes,
            discoveredTools = connector.supportedTools.map { it.name },
            installedInOpenCode = true,
            openCodeConfigPath = savedPath,
            lastVerifiedAtMillis = nowMillisProvider(),
            financialWritesConfirmed = input.confirmFinancialWrites,
        )
        updateAndPersistRecord(connector.id, record, uid)
        syncFirestoreConnectorMetadata(uid, connector, FIRESTORE_CONNECTED, record.accountLabel)
        launchQuietBackgroundVerification(connector, credential, uid)
        return Result.success(record)
    }

    override suspend fun checkHealth(connectorId: String): Result<ConnectorRuntimeRecord> =
        reconnect(connectorId)

    override suspend fun disconnect(connectorId: String, revokeToken: Boolean): Result<Unit> = mutex.withLock {
        val connector = resolveConnector(connectorId)
            ?: return@withLock Result.failure(IllegalArgumentException("Unknown connector: $connectorId"))

        val uid = activeUid
        _state.update { it.copy(busyConnectorId = connectorId, errorBanner = null, statusBanner = null) }
        return@withLock try {
            val cred = loadCredential(connectorId, uid)
            if (revokeToken && cred != null) {
                runCatching { oauthManager.revokeToken(cred) }
            }
            if (cred != null) {
                syncLiveOpenCodeServer(connector, cred, connect = false)
            }
            val savedPath = configManager.removeConnector(connectorId).getOrThrow()
            clearCredential(connectorId, uid)

            val disconnected = ConnectorRuntimeRecord(
                connectorId = connectorId,
                connectionStatus = ConnectorConnectionStatus.Disconnected,
                installedInOpenCode = false,
                openCodeConfigPath = savedPath,
                lastVerifiedAtMillis = nowMillisProvider(),
            )
            updateAndPersistRecord(connectorId, disconnected, uid)
            syncFirestoreConnectorMetadata(uid, connector, FIRESTORE_DISCONNECTED, "")
            _state.update {
                it.copy(
                    busyConnectorId = null,
                    openCodeConfigPath = savedPath,
                    backupAvailable = configManager.hasBackup(),
                )
            }
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            _state.update { it.copy(busyConnectorId = null) }
            throw cancelled
        } catch (error: Throwable) {
            AppLog.app.error { "connector disconnect failed for $connectorId: ${error.javaClass.simpleName}" }
            _state.update { it.copy(busyConnectorId = null) }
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
                )
            }
        }
    }

    override suspend fun handleOAuthRedirectUri(uriString: String): Boolean =
        oauthManager.handleRedirectUri(uriString)

    override fun clearBanners() {
        _state.update { it.copy(statusBanner = null, errorBanner = null) }
    }

    fun buildOpenCodeEnvVars(): Map<String, String> =
        buildOpenCodeEnvVarsForUid(activeUid)

    fun buildOpenCodeEnvVarsForUid(uid: String?): Map<String, String> {
        val records = loadPersistedRecords(uid)
        val result = LinkedHashMap<String, String>()
        val now = nowMillisProvider()
        for ((id, record) in records) {
            if (record.connectionStatus != ConnectorConnectionStatus.Connected) continue
            var cred = loadCredential(id, uid) ?: continue
            if (cred.expiresAtMillis > 0L && cred.expiresAtMillis - now < 120_000L && cred.refreshToken.isNotBlank()) {
                val refreshed = runCatching {
                    runBlocking { oauthManager.refreshTokenIfNeeded(cred, now).getOrNull() }
                }.getOrNull()
                if (refreshed != null) {
                    cred = refreshed
                    saveCredential(id, refreshed, uid)
                    resolveConnector(id)?.let { c ->
                        runCatching { configManager.upsertConnector(c, refreshed, record.financialWritesConfirmed) }
                    }
                }
            }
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
        connector: ConnectorMetadata,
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

    private fun migrateLegacyConnectorsIfNeeded(uid: String) {
        val uidRecordsKey = ConnectorKeys.runtimeRecordsKey(uid)
        if (sharedStore.reference(uidRecordsKey).value.isNotBlank()) return
        val legacyRaw = sharedStore.reference(ConnectorKeys.runtimeRecordsJson).value
        if (legacyRaw.isBlank()) return
        val legacyRecords = runCatching {
            json.decodeFromString(MapSerializer(String.serializer(), ConnectorRuntimeRecord.serializer()), legacyRaw)
        }.getOrNull() ?: return

        sharedStore.reference(uidRecordsKey).set(legacyRaw)
        for ((id, _) in legacyRecords) {
            val legacyCredRaw = sharedStore.reference(ConnectorKeys.credentialKey(id)).value
            if (legacyCredRaw.isNotBlank()) {
                sharedStore.reference(ConnectorKeys.credentialKey(uid, id)).set(legacyCredRaw)
            }
        }
        runCatching { sharedStore.flush() }
    }

    private fun loadCredential(connectorId: String, uid: String? = activeUid): ConnectorCredentialRecord? = runCatching {
        val key = if (!uid.isNullOrBlank()) ConnectorKeys.credentialKey(uid, connectorId) else ConnectorKeys.credentialKey(connectorId)
        val raw = sharedStore.reference(key).value
        if (raw.isBlank()) null else json.decodeFromString(ConnectorCredentialRecord.serializer(), raw)
    }.getOrNull()

    private fun saveCredential(connectorId: String, record: ConnectorCredentialRecord, uid: String? = activeUid) {
        val encoded = json.encodeToString(ConnectorCredentialRecord.serializer(), record)
        val key = if (!uid.isNullOrBlank()) ConnectorKeys.credentialKey(uid, connectorId) else ConnectorKeys.credentialKey(connectorId)
        sharedStore.reference(key).set(encoded)
        runCatching { sharedStore.flush() }
    }

    private fun clearCredential(connectorId: String, uid: String? = activeUid) {
        val key = if (!uid.isNullOrBlank()) ConnectorKeys.credentialKey(uid, connectorId) else ConnectorKeys.credentialKey(connectorId)
        sharedStore.reference(key).set("")
        runCatching { sharedStore.flush() }
    }

    private fun updateAndPersistRecord(connectorId: String, record: ConnectorRuntimeRecord, uid: String? = activeUid) {
        val updated = _state.value.runtimeById.toMutableMap()
        updated[connectorId] = record
        persistRecords(updated, uid)
        _state.update { it.copy(runtimeById = updated) }
    }

    private fun loadPersistedRecords(uid: String? = activeUid): Map<String, ConnectorRuntimeRecord> = runCatching {
        val key = if (!uid.isNullOrBlank()) ConnectorKeys.runtimeRecordsKey(uid) else ConnectorKeys.runtimeRecordsJson
        val raw = sharedStore.reference(key).value
        if (raw.isBlank()) emptyMap()
        else json.decodeFromString(MapSerializer(String.serializer(), ConnectorRuntimeRecord.serializer()), raw)
    }.getOrDefault(emptyMap())

    private fun persistRecords(records: Map<String, ConnectorRuntimeRecord>, uid: String? = activeUid) {
        runCatching {
            val encoded = json.encodeToString(
                MapSerializer(String.serializer(), ConnectorRuntimeRecord.serializer()),
                records,
            )
            val key = if (!uid.isNullOrBlank()) ConnectorKeys.runtimeRecordsKey(uid) else ConnectorKeys.runtimeRecordsJson
            sharedStore.reference(key).set(encoded)
            sharedStore.flush()
        }
    }

    private data class RemoteConnectorMeta(
        val status: String,
        val connectedEmail: String,
    )

    private suspend fun fetchFirestoreConnectorMetadata(uid: String): Map<String, RemoteConnectorMeta> {
        val db = firestore ?: return emptyMap()
        return runCatching {
            val snap = db.collection("users").document(uid).collection("connectors").get().await()
            val out = LinkedHashMap<String, RemoteConnectorMeta>()
            for (doc in snap.documents) {
                val status = doc.getString("status").orEmpty()
                val email = doc.getString("connectedEmail").orEmpty()
                if (status.isNotBlank()) {
                    out[doc.id] = RemoteConnectorMeta(status = status, connectedEmail = email)
                }
            }
            out
        }.getOrDefault(emptyMap())
    }

    private suspend fun syncFirestoreConnectorMetadata(
        uid: String?,
        connector: ConnectorMetadata,
        status: String,
        connectedEmail: String,
    ) {
        if (uid.isNullOrBlank()) return
        val db = firestore ?: return
        runCatching {
            // Only metadata (never tokens or secrets) goes to Firestore.
            db.collection("users").document(uid)
                .collection("connectors").document(connector.id)
                .set(
                    mapOf(
                        "status" to status,
                        "connectedEmail" to connectedEmail,
                        "connectedAt" to FieldValue.serverTimestamp(),
                        "providerName" to connector.displayName,
                    ),
                    SetOptions.merge(),
                )
                .await()
        }.onFailure { err ->
            AppLog.app.info { "firestore connector metadata sync note: ${err.javaClass.simpleName}" }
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

    companion object {
        private const val FIRESTORE_CONNECTED = "connected"
        private const val FIRESTORE_DISCONNECTED = "disconnected"
    }
}
