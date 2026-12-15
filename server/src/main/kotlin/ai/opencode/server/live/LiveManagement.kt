package ai.opencode.server.live

import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.internal.WireJson
import ai.opencode.server.model.OpenCodeAgentConfig
import ai.opencode.server.model.OpenCodeAgentMode
import ai.opencode.server.model.OpenCodeConfigDocument
import ai.opencode.server.model.OpenCodeCredentialInfo
import ai.opencode.server.model.OpenCodeIntegrationConnection
import ai.opencode.server.model.OpenCodeIntegrationInfo
import ai.opencode.server.model.OpenCodeMCPServer
import ai.opencode.server.model.OpenCodeMcpConfig
import ai.opencode.server.model.OpenCodeMcpResource
import ai.opencode.server.model.OpenCodeMcpTransport
import ai.opencode.server.model.OpenCodeModel
import ai.opencode.server.model.OpenCodePermissionEffect
import ai.opencode.server.model.OpenCodePermissionRule
import ai.opencode.server.model.OpenCodeProviderInfo
import ai.opencode.server.retry.RequestIdempotency
import ai.opencode.server.retry.RetryPolicy
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class ConfigDocumentWire(
    val type: String,
    val path: String,
    val info: JsonObject? = null,
)

@Serializable
private data class McpResourceCatalogWire(
    val resources: List<McpResourceWire> = emptyList(),
    val templates: List<McpResourceWire> = emptyList(),
)

@Serializable
private data class McpResourceWire(
    val server: String,
    val name: String,
    val uri: String? = null,
    val uriTemplate: String? = null,
    val description: String? = null,
    val mimeType: String? = null,
)

@Serializable
private data class AgentDetailWire(
    val id: String,
    val name: String? = null,
    val description: String? = null,
    val mode: String? = null,
    val model: JsonObject? = null,
    val system: String? = null,
    val hidden: Boolean = false,
    val disabled: Boolean = false,
    val request: AgentRequestWire? = null,
    val permissions: List<AgentPermissionWire> = emptyList(),
)

@Serializable
private data class AgentRequestWire(
    val body: JsonObject? = null,
)

@Serializable
private data class AgentPermissionWire(
    val action: String,
    val resource: String = "*",
    val effect: String = "allow",
)

@Serializable
private data class IntegrationWire(
    val id: String,
    val name: String,
    val methods: List<MethodWire> = emptyList(),
    val connections: List<ConnectionWire> = emptyList(),
) {
    @Serializable
    data class MethodWire(
        val type: String,
        val id: String? = null,
        val names: List<String> = emptyList(),
    )

    @Serializable
    data class ConnectionWire(
        val type: String,
        val id: String? = null,
        val label: String? = null,
        val method: String? = null,
        val name: String? = null,
    )
}

@Serializable
private data class ProviderWire(
    val id: String,
    val integrationID: String? = null,
    val name: String,
    val activation: String? = null,
    @kotlinx.serialization.SerialName("package")
    val packageName: String? = null,
    val settings: JsonObject? = null,
)

@Serializable
private data class CredentialWire(
    val id: String,
    val integrationID: String,
    val label: String? = null,
    val active: Boolean = true,
)

@Serializable
private data class ConnectKeyBody(
    val key: String,
    val label: String? = null,
)

internal suspend fun requestConfigDocuments(server: OpenCodeServer, directory: String?): List<OpenCodeConfigDocument> {
    val wires = request<List<ConfigDocumentWire>>(
        "/api/config",
        query = locationQuery(directory),
        timeout = 15.seconds,
        server = server,
    )
    return wires.map { OpenCodeConfigDocument(type = it.type, path = it.path, info = it.info) }
}

internal suspend fun requestReloadLocation(server: OpenCodeServer): Boolean {
    return try {
        perform(
            "/api/location/reload",
            method = "POST",
            timeout = 25.seconds,
            idempotency = RequestIdempotency.Idempotent,
            retry = RetryPolicy.once,
            server = server,
        )
        true
    } catch (error: OpenCodeClientError) {
        if (error.statusCode == 404 || error.statusCode == 405 || error.statusCode == 501) {
            false
        } else {
            throw error
        }
    }
}

internal suspend fun requestMcpServers(server: OpenCodeServer, directory: String?): List<OpenCodeMCPServer> =
    request<LocatedPayload<List<MCPServerPayload>>>(
        "/api/mcp",
        query = locationQuery(directory),
        timeout = 20.seconds,
        server = server,
    ).data.map { it.server() }

internal suspend fun requestMcpResources(server: OpenCodeServer, directory: String?): List<OpenCodeMcpResource> {
    return try {
        val payload = request<LocatedPayload<McpResourceCatalogWire>>(
            "/api/mcp/resource",
            query = locationQuery(directory),
            timeout = 20.seconds,
            server = server,
        ).data
        (payload.resources + payload.templates).mapNotNull { item ->
            val targetUri = item.uri ?: item.uriTemplate ?: return@mapNotNull null
            OpenCodeMcpResource(
                server = item.server,
                name = item.name,
                uri = targetUri,
                description = item.description,
                mimeType = item.mimeType,
            )
        }
    } catch (_: OpenCodeClientError) {
        emptyList()
    }
}

internal suspend fun requestUpsertMcpServer(
    server: OpenCodeServer,
    config: OpenCodeMcpConfig,
    directory: String?,
) {
    val configJson = buildMcpWireConfig(config)
    val body = buildJsonObject { put("config", configJson) }.toString().toByteArray(Charsets.UTF_8)
    perform(
        "/api/experimental/mcp/${pathComponent(config.name)}",
        query = locationQuery(directory),
        method = "PUT",
        body = body,
        timeout = 30.seconds,
        idempotency = RequestIdempotency.Idempotent,
        server = server,
    )
}

internal suspend fun requestRemoveMcpServer(server: OpenCodeServer, name: String, directory: String?) {
    try {
        perform(
            "/api/experimental/mcp/${pathComponent(name)}",
            query = locationQuery(directory),
            method = "DELETE",
            timeout = 20.seconds,
            idempotency = RequestIdempotency.Idempotent,
            server = server,
        )
    } catch (error: OpenCodeClientError) {
        if (error.statusCode != 404) throw error
    }
}

internal fun buildMcpWireConfig(config: OpenCodeMcpConfig): JsonObject = buildJsonObject {
    put("type", config.transport.rawValue)
    when (config.transport) {
        OpenCodeMcpTransport.Local -> {
            put("command", buildJsonArray { config.command.forEach { add(JsonPrimitive(it)) } })
            if (!config.cwd.isNullOrBlank()) put("cwd", config.cwd)
            if (config.environment.isNotEmpty()) {
                put("environment", buildJsonObject { config.environment.forEach { (k, v) -> put(k, v) } })
            }
        }
        OpenCodeMcpTransport.Remote -> {
            put("url", config.url.orEmpty())
            if (config.headers.isNotEmpty()) {
                put("headers", buildJsonObject { config.headers.forEach { (k, v) -> put(k, v) } })
            }
        }
    }
    put("disabled", !config.enabled)
    config.timeoutMs?.let { put("timeout", it) }
}

internal suspend fun requestAllAgents(server: OpenCodeServer, directory: String?): List<OpenCodeAgentConfig> {
    val raw = request<DataPayload<List<AgentDetailWire>>>(
        "/api/agent",
        query = locationQuery(directory),
        timeout = 20.seconds,
        server = server,
    ).data
    return raw.map { item ->
        val modelRef = item.model?.let { obj ->
            val p = obj["providerID"]?.jsonPrimitive?.content
            val m = obj["model"]?.jsonPrimitive?.content ?: obj["id"]?.jsonPrimitive?.content
            val v = obj["variant"]?.jsonPrimitive?.content
            when {
                !p.isNullOrBlank() && !m.isNullOrBlank() && !v.isNullOrBlank() -> "$p/$m#$v"
                !p.isNullOrBlank() && !m.isNullOrBlank() -> "$p/$m"
                else -> null
            }
        }
        val temperature = item.request?.body?.get("temperature")?.jsonPrimitive?.doubleOrNull
        OpenCodeAgentConfig(
            id = item.id,
            name = item.name?.ifBlank { item.id } ?: item.id,
            description = item.description.orEmpty(),
            mode = OpenCodeAgentMode.of(item.mode),
            model = modelRef,
            system = item.system,
            temperature = temperature,
            enabled = !item.disabled,
            hidden = item.hidden,
            permissions = item.permissions.map { p ->
                OpenCodePermissionRule(
                    action = p.action,
                    resource = p.resource,
                    effect = OpenCodePermissionEffect.of(p.effect),
                )
            },
        )
    }
}

internal suspend fun requestManagedIntegrations(server: OpenCodeServer, directory: String?): List<OpenCodeIntegrationInfo> {
    val wires = request<LocatedPayload<List<IntegrationWire>>>(
        "/api/integration",
        query = locationQuery(directory),
        timeout = 20.seconds,
        server = server,
    ).data
    return wires.map { w ->
        OpenCodeIntegrationInfo(
            id = w.id,
            name = w.name,
            supportsKey = w.methods.any { it.type == "key" },
            supportsOAuth = w.methods.any { it.type == "oauth" },
            envVarNames = w.methods.filter { it.type == "env" }.flatMap { it.names }.distinct(),
            connections = w.connections.map { c ->
                OpenCodeIntegrationConnection(
                    type = c.type,
                    id = c.id,
                    label = c.label,
                    method = c.method,
                    name = c.name,
                )
            },
        )
    }
}

internal suspend fun requestProviders(server: OpenCodeServer, directory: String?): List<OpenCodeProviderInfo> {
    val wires = request<LocatedPayload<List<ProviderWire>>>(
        "/api/provider",
        query = locationQuery(directory),
        timeout = 20.seconds,
        server = server,
    ).data
    return wires.map { w ->
        val baseUrl = w.settings?.get("baseURL")?.jsonPrimitive?.content
            ?: w.settings?.get("baseUrl")?.jsonPrimitive?.content
        OpenCodeProviderInfo(
            id = w.id,
            integrationID = w.integrationID,
            name = w.name,
            activation = w.activation,
            packageName = w.packageName,
            baseURL = baseUrl,
        )
    }
}

internal suspend fun requestCredentials(server: OpenCodeServer): List<OpenCodeCredentialInfo> =
    request<DataPayload<List<CredentialWire>>>(
        "/api/credential",
        timeout = 15.seconds,
        server = server,
    ).data.map { c ->
        OpenCodeCredentialInfo(
            id = c.id,
            integrationID = c.integrationID,
            label = c.label.orEmpty(),
            active = c.active,
        )
    }

internal suspend fun requestConnectManagedIntegrationKey(
    server: OpenCodeServer,
    integrationID: String,
    key: String,
    label: String?,
    directory: String?,
) {
    perform(
        "/api/integration/${pathComponent(integrationID)}/connect/key",
        query = locationQuery(directory),
        method = "POST",
        body = encodedBody(ConnectKeyBody(key = key, label = label?.takeIf { it.isNotBlank() }), "connectKey"),
        timeout = 25.seconds,
        idempotency = RequestIdempotency.Unsafe,
        retry = RetryPolicy.once,
        server = server,
    )
}

internal suspend fun requestDeleteCredential(server: OpenCodeServer, credentialID: String) {
    perform(
        "/api/credential/${pathComponent(credentialID)}",
        method = "DELETE",
        timeout = 15.seconds,
        idempotency = RequestIdempotency.Idempotent,
        server = server,
    )
}

internal suspend fun requestAllModels(server: OpenCodeServer, directory: String?): List<OpenCodeModel> {
    val payload = request<DataPayload<List<ModelInfoPayload>>>(
        "/api/model",
        query = locationQuery(directory),
        timeout = LOCATION_BOOT_TIMEOUT,
        server = server,
    )
    return payload.data.filter { it.enabled && it.status == "active" }.map { it.model(null) }
}

internal suspend fun requestDefaultModel(server: OpenCodeServer, directory: String?): OpenCodeModel? {
    return try {
        request<DataPayload<ModelInfoPayload?>>(
            "/api/model/default",
            query = locationQuery(directory),
            timeout = LOCATION_BOOT_TIMEOUT,
            server = server,
        ).data?.model(null)
    } catch (_: OpenCodeClientError) {
        null
    }
}
