package ai.opencode.server.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
enum class OpenCodeMcpTransport(val rawValue: String) {
    Local("local"),
    Remote("remote"),
    ;

    companion object {
        fun of(raw: String): OpenCodeMcpTransport =
            if (raw.equals("remote", ignoreCase = true)) Remote else Local
    }
}

@Serializable
data class OpenCodeMcpTool(
    val name: String,
    val description: String = "",
)

@Serializable
data class OpenCodeMcpResource(
    val server: String,
    val name: String,
    val uri: String,
    val description: String? = null,
    val mimeType: String? = null,
)

data class OpenCodeMcpConfig(
    val name: String,
    val transport: OpenCodeMcpTransport,
    val command: List<String> = emptyList(),
    val cwd: String? = null,
    val environment: Map<String, String> = emptyMap(),
    val url: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val enabled: Boolean = true,
    val timeoutMs: Int? = null,
    val liveStatus: OpenCodeMCPServer.Status? = null,
    val integrationID: String? = null,
    val resources: List<OpenCodeMcpResource> = emptyList(),
    val discoveredTools: List<OpenCodeMcpTool> = emptyList(),
    val hasStoredSecrets: Boolean = false,
    val isFromConfig: Boolean = true,
)

@Serializable
enum class OpenCodeAgentMode(val rawValue: String) {
    Primary("primary"),
    Subagent("subagent"),
    ;

    companion object {
        fun of(raw: String?): OpenCodeAgentMode =
            if (raw.equals("primary", ignoreCase = true)) Primary else Subagent
    }
}

@Serializable
enum class OpenCodePermissionEffect(val rawValue: String) {
    Allow("allow"),
    Ask("ask"),
    Deny("deny"),
    ;

    companion object {
        fun of(raw: String?): OpenCodePermissionEffect = when (raw?.lowercase()) {
            "deny" -> Deny
            "ask" -> Ask
            else -> Allow
        }
    }
}

@Serializable
data class OpenCodePermissionRule(
    val action: String,
    val resource: String = "*",
    val effect: OpenCodePermissionEffect = OpenCodePermissionEffect.Allow,
)

data class OpenCodeAgentConfig(
    val id: String,
    val name: String,
    val description: String = "",
    val mode: OpenCodeAgentMode = OpenCodeAgentMode.Subagent,
    val model: String? = null,
    val system: String? = null,
    val temperature: Double? = null,
    val enabled: Boolean = true,
    val hidden: Boolean = false,
    val permissions: List<OpenCodePermissionRule> = emptyList(),
    val isBuiltIn: Boolean = false,
    val isDefault: Boolean = false,
)

data class OpenCodeIntegrationConnection(
    val type: String,
    val id: String? = null,
    val label: String? = null,
    val method: String? = null,
    val name: String? = null,
)

data class OpenCodeIntegrationInfo(
    val id: String,
    val name: String,
    val supportsKey: Boolean = false,
    val supportsOAuth: Boolean = false,
    val envVarNames: List<String> = emptyList(),
    val connections: List<OpenCodeIntegrationConnection> = emptyList(),
) {
    val isConnected: Boolean get() = connections.isNotEmpty()
    val hasStoredCredential: Boolean get() = connections.any { it.type == "credential" }
}

data class OpenCodeProviderInfo(
    val id: String,
    val integrationID: String? = null,
    val name: String,
    val activation: String? = null,
    val packageName: String? = null,
    val baseURL: String? = null,
)

data class OpenCodeCredentialInfo(
    val id: String,
    val integrationID: String,
    val label: String = "",
    val active: Boolean = true,
)

data class OpenCodeConfigDocument(
    val type: String,
    val path: String,
    val info: JsonObject? = null,
)

data class OpenCodeManagedState(
    val serverID: String = "",
    val configFilePath: String? = null,
    val configDirPath: String? = null,
    val canWriteLocalConfig: Boolean = false,
    val configExistsOnDisk: Boolean = false,
    val defaultModelRef: String? = null,
    val defaultAgentID: String? = null,
    val mcpServers: List<OpenCodeMcpConfig> = emptyList(),
    val agents: List<OpenCodeAgentConfig> = emptyList(),
    val integrations: List<OpenCodeIntegrationInfo> = emptyList(),
    val activeProviders: List<OpenCodeProviderInfo> = emptyList(),
    val credentials: List<OpenCodeCredentialInfo> = emptyList(),
    val models: List<OpenCodeModel> = emptyList(),
    val requiresRestart: Boolean = false,
    val recoveredFromBackup: Boolean = false,
) {
    val primaryAgents: List<OpenCodeAgentConfig>
        get() = agents.filter { !it.hidden && it.mode == OpenCodeAgentMode.Primary }

    val subagents: List<OpenCodeAgentConfig>
        get() = agents.filter { !it.hidden && it.mode == OpenCodeAgentMode.Subagent }
}

sealed interface ProviderAuthCheckResult {
    data class Verified(
        val models: List<OpenCodeModel>,
        val validatedLive: Boolean,
    ) : ProviderAuthCheckResult

    data class InvalidKey(val message: String) : ProviderAuthCheckResult
    data class NetworkFailure(val message: String) : ProviderAuthCheckResult
}
