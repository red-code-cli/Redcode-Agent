package ai.opencode.server.connectors

internal fun googleOAuth(
    scopes: List<String>,
): ConnectorOAuthSpec = ConnectorOAuthSpec(
    authorizationEndpoint = "https://accounts.google.com/o/oauth2/v2/auth",
    tokenEndpoint = "https://oauth2.googleapis.com/token",
    revocationEndpoint = "https://oauth2.googleapis.com/revoke",
    scopes = scopes,
    pkceRequired = true,
    oauthVersion = "2.0",
    supportsDcr = false,
    requiresCustomClientId = true,
    developerConsoleUrl = "https://console.cloud.google.com/apis/credentials",
    extraAuthorizeParams = mapOf(
        "access_type" to "offline",
        "prompt" to "consent",
    ),
)

internal fun microsoftOAuth(
    scopes: List<String>,
): ConnectorOAuthSpec = ConnectorOAuthSpec(
    authorizationEndpoint = "https://login.microsoftonline.com/common/oauth2/v2.0/authorize",
    tokenEndpoint = "https://login.microsoftonline.com/common/oauth2/v2.0/token",
    scopes = scopes,
    pkceRequired = true,
    oauthVersion = "2.0",
    supportsDcr = false,
    requiresCustomClientId = true,
    developerConsoleUrl = "https://portal.azure.com/#view/Microsoft_AAD_RegisteredApps/ApplicationsListBlade",
)

internal fun dcrRemoteOAuth(
    baseHost: String,
    scopes: List<String> = emptyList(),
    docsUrl: String,
): ConnectorOAuthSpec = ConnectorOAuthSpec(
    wellKnownMetadataUrl = "$baseHost/.well-known/oauth-authorization-server",
    scopes = scopes,
    pkceRequired = true,
    oauthVersion = "2.1",
    supportsDcr = true,
    requiresCustomClientId = false,
    developerConsoleUrl = docsUrl,
)

internal fun apiBridgeMcp(
    id: String,
    verificationUrl: String,
    authHeaderName: String = "Authorization",
    tokenPrefix: String = "Bearer",
    verificationMethod: String = "GET",
    verificationHeaders: Map<String, String> = emptyMap(),
    officialPriority: String = "Official API MCP Bridge",
): ConnectorMcpSpec = ConnectorMcpSpec(
    mcpServerName = id,
    transport = ConnectorMcpTransport.LocalBridge,
    packageOrRepo = "redcode-mcp-bridge:$id",
    authHeaderName = authHeaderName,
    tokenPrefix = tokenPrefix,
    envVarPrefix = "REDCODE_MCP_${id.uppercase().replace(Regex("[^A-Z0-9]"), "_")}",
    verificationUrl = verificationUrl,
    verificationMethod = verificationMethod,
    verificationHeaders = verificationHeaders,
    officialPriority = officialPriority,
)

internal fun remoteMcp(
    id: String,
    remoteUrl: String,
    verificationUrl: String = remoteUrl,
    authHeaderName: String = "Authorization",
    tokenPrefix: String = "Bearer",
    packageOrRepo: String = remoteUrl,
    officialPriority: String = "Official Remote MCP",
): ConnectorMcpSpec = ConnectorMcpSpec(
    mcpServerName = id,
    transport = ConnectorMcpTransport.RemoteHttp,
    remoteUrl = remoteUrl,
    packageOrRepo = packageOrRepo,
    authHeaderName = authHeaderName,
    tokenPrefix = tokenPrefix,
    envVarPrefix = "REDCODE_MCP_${id.uppercase().replace(Regex("[^A-Z0-9]"), "_")}",
    verificationUrl = verificationUrl,
    officialPriority = officialPriority,
)

internal fun readTool(name: String, desc: String) =
    ConnectorToolSpec(name = name, description = desc, isWriteOperation = false)

internal fun writeTool(name: String, desc: String, financial: Boolean = false) =
    ConnectorToolSpec(name = name, description = desc, isWriteOperation = true, isFinancialWrite = financial)

object ConnectorCatalog {
    val rawEntries: List<ConnectorMetadata> by lazy {
        googleEcosystemConnectors() +
            microsoftEcosystemConnectors() +
            developerPlatformConnectors() +
            projectManagementConnectors() +
            communicationConnectors() +
            socialMediaConnectors() +
            cloudInfrastructureConnectors() +
            crmSalesMarketingConnectors() +
            aiMlConnectors() +
            designCreativeConnectors() +
            automationIntegrationConnectors() +
            financeProductivityConnectors()
    }

    /**
     * Deduplicates entries by canonical ID and normalized display name/aliases, merging
     * categories cleanly so platforms like YouTube or Google Meet never appear twice in the registry.
     */
    fun deduplicate(entries: List<ConnectorMetadata>): List<ConnectorMetadata> {
        val byKey = LinkedHashMap<String, ConnectorMetadata>()
        val nameIndex = HashMap<String, String>()
        for (entry in entries) {
            val normName = normalizeKey(entry.displayName)
            val existingKey = when {
                entry.id in byKey -> entry.id
                normName in nameIndex -> nameIndex.getValue(normName)
                else -> entry.aliases.firstNotNullOfOrNull { nameIndex[normalizeKey(it)] }
            }
            if (existingKey == null) {
                byKey[entry.id] = entry
                nameIndex[normName] = entry.id
                entry.aliases.forEach { nameIndex[normalizeKey(it)] = entry.id }
            } else {
                val existing = byKey.getValue(existingKey)
                val mergedCategories = (existing.allCategories + entry.allCategories) - existing.primaryCategory
                byKey[existingKey] = existing.copy(
                    secondaryCategories = mergedCategories,
                    aliases = existing.aliases + entry.aliases,
                )
            }
        }
        return byKey.values.toList()
    }

    val all: List<ConnectorMetadata> by lazy { deduplicate(rawEntries) }

    fun findById(id: String): ConnectorMetadata? =
        all.firstOrNull { it.id == id || it.uniqueMcpKey == id }

    fun forCategory(category: ConnectorCategory): List<ConnectorMetadata> =
        all.filter { category in it.allCategories }

    fun search(
        query: String,
        category: ConnectorCategory? = null,
    ): List<ConnectorMetadata> {
        val base = if (category != null) forCategory(category) else all
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return base
        return base.filter { item ->
            item.displayName.contains(trimmed, ignoreCase = true) ||
                item.description.contains(trimmed, ignoreCase = true) ||
                item.primaryCategory.title.contains(trimmed, ignoreCase = true) ||
                item.supportedTools.any { it.name.contains(trimmed, ignoreCase = true) }
        }
    }

    private fun normalizeKey(raw: String): String =
        raw.lowercase().replace(Regex("[^a-z0-9]"), "")
}
