package ai.opencode.server.connectors

import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.sharing.SharedKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

@Serializable
enum class ConnectorCategory(val code: String, val title: String) {
    GoogleEcosystem("A", "Google Ecosystem"),
    MicrosoftEcosystem("B", "Microsoft Ecosystem"),
    DeveloperPlatforms("C", "Developer Platforms"),
    ProjectManagement("D", "Project Management"),
    Communication("E", "Communication"),
    SocialMedia("F", "Social Media"),
    CloudInfrastructure("G", "Cloud, Storage & Infrastructure"),
    CrmSalesMarketing("H", "CRM, Sales & Marketing"),
    AiMachineLearning("I", "AI & Machine Learning"),
    DesignCreative("J", "Design & Creative"),
    AutomationIntegration("K", "Automation & Integration"),
    FinanceProductivity("L", "Finance & Productivity"),
}

@Serializable
enum class ConnectorAuthType(val label: String) {
    OAuth21PkceDcr("OAuth 2.1 + PKCE + DCR"),
    OAuth2Pkce("OAuth 2.0 + PKCE"),
    PersonalAccessToken("Personal Access Token"),
    ApiKey("API Key"),
    BotToken("Bot / Webhook Token"),
    NoneRequired("Public / No Auth"),
}

@Serializable
enum class ConnectorSupportStatus(val label: String) {
    Available("Available"),
    ComingSoon("Coming Soon"),
    Unsupported("Unsupported"),
}

@Serializable
enum class ConnectorConnectionStatus(val label: String) {
    Connected("Connected"),
    Connecting("Connecting"),
    Disconnected("Disconnected"),
    NeedsAuth("Needs Auth"),
    Error("Error"),
    Available("Available"),
    ComingSoon("Coming Soon"),
    Unsupported("Unsupported"),
}

@Serializable
enum class ConnectorMcpTransport {
    RemoteHttp,
    LocalBridge,
}

@Serializable
data class ConnectorToolSpec(
    val name: String,
    val description: String,
    val isWriteOperation: Boolean = false,
    val isFinancialWrite: Boolean = false,
)

@Serializable
data class ConnectorOAuthSpec(
    val authorizationEndpoint: String = "",
    val tokenEndpoint: String = "",
    val revocationEndpoint: String = "",
    val registrationEndpoint: String = "",
    val wellKnownMetadataUrl: String = "",
    val scopes: List<String> = emptyList(),
    val pkceRequired: Boolean = true,
    val oauthVersion: String = "2.1",
    val supportsDcr: Boolean = false,
    val requiresCustomClientId: Boolean = false,
    val developerConsoleUrl: String = "",
    val extraAuthorizeParams: Map<String, String> = emptyMap(),
    val bundledClientId: String = "",
    val redirectUri: String = "",
    val requiresSecretExchange: Boolean = false,
    val supportsLoginHint: Boolean = false,
)

@Serializable
data class BundledProviderEntry(
    val id: String,
    val name: String,
    val authType: String = "oauth2",
    val authUrl: String = "",
    val tokenUrl: String = "",
    val revokeUrl: String = "",
    val scopes: List<String> = emptyList(),
    val redirectUri: String = "",
    val clientId: String = "",
    val requiresSecretExchange: Boolean = false,
    val supportsLoginHint: Boolean = false,
    val plainCapabilities: String = "",
    val description: String = "",
    val tokenSetupUrl: String = "",
    val verificationUrl: String = "",
)

@Serializable
data class BundledProvidersConfig(
    val cloudFunctionBaseUrl: String = "",
    val providers: List<BundledProviderEntry> = emptyList(),
)

@Serializable
data class ConnectorMcpSpec(
    val mcpServerName: String,
    val transport: ConnectorMcpTransport,
    val remoteUrl: String = "",
    val packageOrRepo: String = "",
    val authHeaderName: String = "Authorization",
    val tokenPrefix: String = "Bearer",
    val envVarPrefix: String = "",
    val verificationUrl: String = "",
    val verificationMethod: String = "GET",
    val verificationHeaders: Map<String, String> = emptyMap(),
    val officialPriority: String = "Official MCP",
)

@Serializable
data class ConnectorMetadata(
    val id: String,
    val displayName: String,
    val primaryCategory: ConnectorCategory,
    val secondaryCategories: Set<ConnectorCategory> = emptySet(),
    val officialWebsite: String,
    val documentationUrl: String,
    val description: String,
    val brandColorHex: Long,
    val authType: ConnectorAuthType,
    val supportedAuthTypes: List<ConnectorAuthType> = listOf(authType),
    val supportStatus: ConnectorSupportStatus = ConnectorSupportStatus.Available,
    val unsupportedRequirements: String? = null,
    val oauthSpec: ConnectorOAuthSpec? = null,
    val mcpSpec: ConnectorMcpSpec? = null,
    val supportedTools: List<ConnectorToolSpec> = emptyList(),
    val permissions: List<String> = emptyList(),
    val tokenSetupUrl: String = documentationUrl,
    val tokenHint: String = "",
    val secondaryFieldLabel: String? = null,
    val requiresFinancialConfirmation: Boolean = false,
    val aliases: Set<String> = emptySet(),
    val plainCapabilities: String = "",
) {
    val logoAsset: String get() = "connector-$id"

    val allCategories: Set<ConnectorCategory>
        get() = setOf(primaryCategory) + secondaryCategories

    val uniqueMcpKey: String
        get() = mcpSpec?.mcpServerName?.takeIf { it.isNotBlank() } ?: id
}

@Serializable
data class ConnectorCredentialRecord(
    val connectorId: String,
    val authType: ConnectorAuthType,
    val accessToken: String = "",
    val refreshToken: String = "",
    val secondarySecret: String = "",
    val customClientId: String = "",
    val customEndpointUrl: String = "",
    val tokenType: String = "Bearer",
    val expiresAtMillis: Long = 0L,
    val grantedScopes: List<String> = emptyList(),
    val revocationEndpoint: String = "",
    val tokenEndpoint: String = "",
    val accountLabel: String = "",
    val requiresSecretExchange: Boolean = false,
    val cloudFunctionBaseUrl: String = "",
)

@Serializable
data class ConnectorRuntimeRecord(
    val connectorId: String,
    val connectionStatus: ConnectorConnectionStatus = ConnectorConnectionStatus.Disconnected,
    val activeAuthType: ConnectorAuthType? = null,
    val accountLabel: String = "",
    val grantedScopes: List<String> = emptyList(),
    val discoveredTools: List<String> = emptyList(),
    val installedInOpenCode: Boolean = false,
    val openCodeConfigPath: String = "",
    val lastVerifiedAtMillis: Long = 0L,
    val lastError: String? = null,
    val financialWritesConfirmed: Boolean = false,
)

@Serializable
data class DiscoveredMcpServer(
    val registryName: String,
    val title: String,
    val description: String = "",
    val version: String = "",
    val websiteUrl: String = "",
    val remoteUrl: String = "",
    val repositoryUrl: String = "",
)

data class ConnectorConnectInput(
    val connectorId: String,
    val authType: ConnectorAuthType,
    val secretToken: String = "",
    val secondarySecret: String = "",
    val customClientId: String = "",
    val customEndpointUrl: String = "",
    val confirmFinancialWrites: Boolean = false,
)

data class ConnectorMarketplaceState(
    val catalog: List<ConnectorMetadata> = ConnectorCatalog.all,
    val runtimeById: Map<String, ConnectorRuntimeRecord> = emptyMap(),
    val discoveredFromRegistry: List<DiscoveredMcpServer> = emptyList(),
    val openCodeConfigPath: String = "",
    val backupAvailable: Boolean = false,
    val isRefreshing: Boolean = false,
    val busyConnectorId: String? = null,
    val authInProgressConnectorId: String? = null,
    val statusBanner: String? = null,
    val errorBanner: String? = null,
) {
    fun effectiveStatus(connector: ConnectorMetadata): ConnectorConnectionStatus {
        if (busyConnectorId == connector.id || authInProgressConnectorId == connector.id) {
            return ConnectorConnectionStatus.Connecting
        }
        val runtime = runtimeById[connector.id]
        if (runtime != null) {
            // Surface failed OAuth attempts cleanly as Available/Reconnect rather than scary red Error.
            return when (runtime.connectionStatus) {
                ConnectorConnectionStatus.Error -> ConnectorConnectionStatus.Available
                else -> runtime.connectionStatus
            }
        }
        val oauth = connector.oauthSpec
        if (oauth != null &&
            (connector.authType == ConnectorAuthType.OAuth2Pkce || connector.authType == ConnectorAuthType.OAuth21PkceDcr) &&
            !oauth.supportsDcr &&
            oauth.bundledClientId.isBlank()
        ) {
            return ConnectorConnectionStatus.ComingSoon
        }
        return when (connector.supportStatus) {
            ConnectorSupportStatus.Available -> ConnectorConnectionStatus.Available
            ConnectorSupportStatus.ComingSoon -> ConnectorConnectionStatus.ComingSoon
            ConnectorSupportStatus.Unsupported -> ConnectorConnectionStatus.Unsupported
        }
    }

    val connectedCount: Int
        get() = runtimeById.values.count { it.connectionStatus == ConnectorConnectionStatus.Connected }
}

object ConnectorKeys {
    val runtimeRecordsJson: SharedKey<String> = SharedKey.appStorage("redcode_connectors_runtime_json", "")
    val registryCacheJson: SharedKey<String> = SharedKey.appStorage("redcode_connectors_registry_cache", "")
    val oauthPendingStateJson: SharedKey<String> = SharedKey.inMemory("redcode_connectors_oauth_pending", "")

    fun sanitizeUid(uid: String): String =
        uid.trim().ifEmpty { "anonymous" }.replace(Regex("[^A-Za-z0-9._-]"), "_")

    fun runtimeRecordsKey(uid: String): SharedKey<String> =
        SharedKey.appStorage("redcode_connectors_runtime_${sanitizeUid(uid)}_json", "")

    fun credentialKey(connectorId: String): SharedKey<String> =
        SharedKey.keychain("redcode_connector_cred_$connectorId", "")

    fun credentialKey(uid: String, connectorId: String): SharedKey<String> =
        SharedKey.keychain("redcode_cred_${sanitizeUid(uid)}_$connectorId", "")
}

interface ConnectorMarketplaceClient {
    val state: StateFlow<ConnectorMarketplaceState>

    suspend fun refreshAll(queryRegistry: Boolean = false)
    suspend fun connect(input: ConnectorConnectInput): Result<ConnectorRuntimeRecord>
    suspend fun reconnect(connectorId: String): Result<ConnectorRuntimeRecord>
    suspend fun disconnect(connectorId: String, revokeToken: Boolean = true): Result<Unit>
    suspend fun checkHealth(connectorId: String): Result<ConnectorRuntimeRecord>
    suspend fun rollbackOpenCodeConfig(): Result<Unit>
    suspend fun handleOAuthRedirectUri(uriString: String): Boolean
    fun clearBanners()

    companion object Key : DependencyKey<ConnectorMarketplaceClient> {
        private val inertState = MutableStateFlow(ConnectorMarketplaceState())

        override val liveValue: ConnectorMarketplaceClient
            get() = error("ConnectorMarketplaceClient liveValue must be installed in AppDependencies")

        override val testValue: ConnectorMarketplaceClient = object : ConnectorMarketplaceClient {
            override val state: StateFlow<ConnectorMarketplaceState> = inertState
            override suspend fun refreshAll(queryRegistry: Boolean) {}
            override suspend fun connect(input: ConnectorConnectInput): Result<ConnectorRuntimeRecord> =
                Result.success(ConnectorRuntimeRecord(input.connectorId, ConnectorConnectionStatus.Connected))
            override suspend fun reconnect(connectorId: String): Result<ConnectorRuntimeRecord> =
                Result.success(ConnectorRuntimeRecord(connectorId, ConnectorConnectionStatus.Connected))
            override suspend fun disconnect(connectorId: String, revokeToken: Boolean): Result<Unit> = Result.success(Unit)
            override suspend fun checkHealth(connectorId: String): Result<ConnectorRuntimeRecord> =
                Result.success(ConnectorRuntimeRecord(connectorId, ConnectorConnectionStatus.Connected))
            override suspend fun rollbackOpenCodeConfig(): Result<Unit> = Result.success(Unit)
            override suspend fun handleOAuthRedirectUri(uriString: String): Boolean = false
            override fun clearBanners() {}
        }
    }
}
