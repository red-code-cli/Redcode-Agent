package ai.opencode.app.connectors

import ai.opencode.core.log.AppLog
import ai.opencode.server.connectors.BundledProviderEntry
import ai.opencode.server.connectors.BundledProvidersConfig
import ai.opencode.server.connectors.ConnectorAuthType
import ai.opencode.server.connectors.ConnectorCatalog
import ai.opencode.server.connectors.ConnectorCategory
import ai.opencode.server.connectors.ConnectorMcpSpec
import ai.opencode.server.connectors.ConnectorMcpTransport
import ai.opencode.server.connectors.ConnectorMetadata
import ai.opencode.server.connectors.ConnectorOAuthSpec
import ai.opencode.server.connectors.ConnectorSupportStatus
import android.content.Context
import kotlinx.serialization.json.Json

/**
 * Loads `assets/providers.json` and merges provider clientIds, OAuth endpoints, scopes,
 * redirect URIs, and plain-language capability descriptions into the catalog without requiring
 * code changes to add new providers.
 */
class BundledProvidersRegistry(
    private val contextProvider: () -> Context,
) {
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var cachedConfig: BundledProvidersConfig? = null

    fun loadConfig(): BundledProvidersConfig {
        cachedConfig?.let { return it }
        val parsed = runCatching {
            contextProvider().assets.open(PROVIDERS_ASSET).bufferedReader().use { reader ->
                json.decodeFromString(BundledProvidersConfig.serializer(), reader.readText())
            }
        }.onFailure { err ->
            AppLog.app.info { "providers.json read skipped: ${err.javaClass.simpleName}" }
        }.getOrDefault(BundledProvidersConfig())
        cachedConfig = parsed
        return parsed
    }

    fun buildCatalog(): List<ConnectorMetadata> {
        val config = loadConfig()
        val entriesById = config.providers.associateBy { it.id }
        val merged = ConnectorCatalog.all.map { existing ->
            val entry = entriesById[existing.id] ?: return@map existing
            mergeEntry(existing, entry)
        }.toMutableList()

        val knownIds = merged.mapTo(HashSet()) { it.id }
        for (entry in config.providers) {
            if (entry.id !in knownIds) {
                merged += buildDynamicMetadata(entry)
            }
        }
        return merged
    }

    fun cloudFunctionBaseUrl(): String = loadConfig().cloudFunctionBaseUrl.trim().trimEnd('/')

    private fun mergeEntry(base: ConnectorMetadata, entry: BundledProviderEntry): ConnectorMetadata {
        val mappedAuth = mapAuthType(entry.authType, base.authType)
        val redirect = resolveRedirectUri(entry)
        val updatedOAuth = (base.oauthSpec ?: ConnectorOAuthSpec()).copy(
            authorizationEndpoint = entry.authUrl.ifBlank { base.oauthSpec?.authorizationEndpoint.orEmpty() },
            tokenEndpoint = entry.tokenUrl.ifBlank { base.oauthSpec?.tokenEndpoint.orEmpty() },
            revocationEndpoint = entry.revokeUrl.ifBlank { base.oauthSpec?.revocationEndpoint.orEmpty() },
            scopes = entry.scopes.ifEmpty { base.oauthSpec?.scopes.orEmpty() },
            bundledClientId = entry.clientId.trim(),
            redirectUri = redirect,
            requiresSecretExchange = entry.requiresSecretExchange,
            supportsLoginHint = entry.supportsLoginHint,
            requiresCustomClientId = entry.clientId.isBlank() && (base.oauthSpec?.supportsDcr != true),
        )
        return base.copy(
            displayName = entry.name.ifBlank { base.displayName },
            description = entry.description.ifBlank { base.description },
            authType = mappedAuth,
            oauthSpec = if (mappedAuth == ConnectorAuthType.OAuth2Pkce || mappedAuth == ConnectorAuthType.OAuth21PkceDcr) {
                updatedOAuth
            } else {
                base.oauthSpec
            },
            plainCapabilities = entry.plainCapabilities.ifBlank { base.plainCapabilities },
            supportStatus = ConnectorSupportStatus.Available,
        )
    }

    private fun buildDynamicMetadata(entry: BundledProviderEntry): ConnectorMetadata {
        val auth = mapAuthType(entry.authType, ConnectorAuthType.OAuth2Pkce)
        val redirect = resolveRedirectUri(entry)
        val isOAuth = auth == ConnectorAuthType.OAuth2Pkce || auth == ConnectorAuthType.OAuth21PkceDcr
        return ConnectorMetadata(
            id = entry.id,
            displayName = entry.name.ifBlank { entry.id },
            primaryCategory = ConnectorCategory.AutomationIntegration,
            officialWebsite = "",
            documentationUrl = entry.tokenSetupUrl,
            description = entry.description.ifBlank { entry.plainCapabilities.ifBlank { "Connect ${entry.name}" } },
            brandColorHex = 0x3B82F6,
            authType = auth,
            supportStatus = ConnectorSupportStatus.Available,
            oauthSpec = if (isOAuth) {
                ConnectorOAuthSpec(
                    authorizationEndpoint = entry.authUrl,
                    tokenEndpoint = entry.tokenUrl,
                    revocationEndpoint = entry.revokeUrl,
                    scopes = entry.scopes,
                    pkceRequired = true,
                    oauthVersion = "2.0",
                    supportsDcr = false,
                    requiresCustomClientId = entry.clientId.isBlank(),
                    bundledClientId = entry.clientId.trim(),
                    redirectUri = redirect,
                    requiresSecretExchange = entry.requiresSecretExchange,
                    supportsLoginHint = entry.supportsLoginHint,
                )
            } else null,
            mcpSpec = ConnectorMcpSpec(
                mcpServerName = entry.id,
                transport = ConnectorMcpTransport.LocalBridge,
                packageOrRepo = "redcode-mcp-bridge:${entry.id}",
                envVarPrefix = "REDCODE_MCP_${entry.id.uppercase().replace(Regex("[^A-Z0-9]"), "_")}",
                verificationUrl = entry.verificationUrl,
            ),
            tokenSetupUrl = entry.tokenSetupUrl,
            plainCapabilities = entry.plainCapabilities,
        )
    }

    private fun resolveRedirectUri(entry: BundledProviderEntry): String {
        val explicit = entry.redirectUri.trim()
        if (explicit.isNotEmpty()) return explicit
        val clientId = entry.clientId.trim()
        if (clientId.endsWith(".apps.googleusercontent.com")) {
            val prefix = clientId.removeSuffix(".apps.googleusercontent.com")
            return "com.googleusercontent.apps.$prefix:/oauth2redirect"
        }
        return DEFAULT_REDIRECT_URI
    }

    private fun mapAuthType(raw: String, fallback: ConnectorAuthType): ConnectorAuthType = when (raw.trim().lowercase()) {
        "oauth2", "oauth" -> ConnectorAuthType.OAuth2Pkce
        "oauth21", "oauth2.1" -> ConnectorAuthType.OAuth21PkceDcr
        "api_key", "apikey" -> ConnectorAuthType.ApiKey
        "pat", "personal_access_token" -> ConnectorAuthType.PersonalAccessToken
        "bot", "bot_token" -> ConnectorAuthType.BotToken
        "none" -> ConnectorAuthType.NoneRequired
        else -> fallback
    }

    companion object {
        private const val PROVIDERS_ASSET = "providers.json"
        const val DEFAULT_REDIRECT_URI = "ai.redcode.mobile://oauth/callback"
    }
}
