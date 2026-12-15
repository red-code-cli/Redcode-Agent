package ai.opencode.server.config

import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.core.sharing.SharedKey
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.SharedStore
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import ai.opencode.server.internal.WireJson
import ai.opencode.server.live.buildMcpWireConfig
import ai.opencode.server.model.CustomProviderProtocol
import ai.opencode.server.model.CustomProviderSaveResult
import ai.opencode.server.model.OpenCodeAgentConfig
import ai.opencode.server.model.OpenCodeAgentMode
import ai.opencode.server.model.OpenCodeConfigDocument
import ai.opencode.server.model.OpenCodeManagedState
import ai.opencode.server.model.OpenCodeMcpConfig
import ai.opencode.server.model.OpenCodeMcpResource
import ai.opencode.server.model.OpenCodeMcpTool
import ai.opencode.server.model.OpenCodeMcpTransport
import ai.opencode.server.model.OpenCodeModel
import ai.opencode.server.model.OpenCodePermissionEffect
import ai.opencode.server.model.OpenCodePermissionRule
import ai.opencode.server.model.OpenCodeSkillConfig
import ai.opencode.server.model.ProviderAuthCheckResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Bridges container/runtime paths reported by OpenCode `GET /api/config` to an accessible
 * local host filesystem directory (for Redcode's bundled Ubuntu proot runtime) and optional
 * server restart fallback when live reload is unavailable.
 */
interface OpenCodeConfigHostBridge {
    fun resolveHostFile(server: OpenCodeServer, serverPath: String): File? = null
    suspend fun restartServer(server: OpenCodeServer): Result<Unit> =
        Result.failure(IllegalStateException("Restart is only supported on the managed Redcode server"))

    companion object Key : DependencyKey<OpenCodeConfigHostBridge> {
        override val liveValue: OpenCodeConfigHostBridge = object : OpenCodeConfigHostBridge {}
        override val testValue: OpenCodeConfigHostBridge = object : OpenCodeConfigHostBridge {}
    }
}

interface OpenCodeConfigClient {
    suspend fun loadState(server: OpenCodeServer): Result<OpenCodeManagedState>
    suspend fun saveMcpServer(server: OpenCodeServer, config: OpenCodeMcpConfig, isEdit: Boolean): Result<OpenCodeManagedState>
    suspend fun setMcpEnabled(server: OpenCodeServer, name: String, enabled: Boolean): Result<OpenCodeManagedState>
    suspend fun deleteMcpServer(server: OpenCodeServer, name: String): Result<OpenCodeManagedState>
    suspend fun discoverMcpTools(server: OpenCodeServer, entry: OpenCodeMcpConfig): Result<List<OpenCodeMcpTool>>
    suspend fun saveAgent(server: OpenCodeServer, agent: OpenCodeAgentConfig, originalId: String?, setAsDefault: Boolean): Result<OpenCodeManagedState>
    suspend fun setAgentEnabled(server: OpenCodeServer, agentId: String, enabled: Boolean): Result<OpenCodeManagedState>
    suspend fun setDefaultAgent(server: OpenCodeServer, agentId: String): Result<OpenCodeManagedState>
    suspend fun deleteAgent(server: OpenCodeServer, agentId: String): Result<OpenCodeManagedState>
    suspend fun authenticateProviderAndFetchModels(server: OpenCodeServer, providerId: String, apiKey: String): ProviderAuthCheckResult
    suspend fun fetchCustomProviderModels(providerId: String, baseUrl: String, apiKey: String, protocol: CustomProviderProtocol): ProviderAuthCheckResult =
        ProviderAuthCheckResult.Verified(emptyList(), validatedLive = false)
    suspend fun saveCustomProvider(
        server: OpenCodeServer,
        providerId: String,
        displayName: String,
        baseUrl: String,
        apiKey: String,
        protocol: CustomProviderProtocol,
        models: List<OpenCodeModel>,
    ): CustomProviderSaveResult = CustomProviderSaveResult.Saved(OpenCodeManagedState(serverID = server.persistenceID), models, validatedLive = false)
    suspend fun fetchProviderModels(server: OpenCodeServer, providerId: String): Result<List<OpenCodeModel>>
    suspend fun setDefaultModel(server: OpenCodeServer, providerId: String, modelId: String): Result<OpenCodeManagedState>
    suspend fun disconnectProvider(server: OpenCodeServer, integrationId: String): Result<OpenCodeManagedState>
    suspend fun saveCustomSkill(server: OpenCodeServer, id: String?, name: String, description: String, instructions: String): Result<OpenCodeManagedState> =
        Result.success(OpenCodeManagedState(serverID = server.persistenceID))
    suspend fun importSkillArchive(server: OpenCodeServer, fileName: String, bytes: ByteArray): Result<OpenCodeManagedState> =
        Result.success(OpenCodeManagedState(serverID = server.persistenceID))
    suspend fun deleteSkill(server: OpenCodeServer, skillId: String): Result<OpenCodeManagedState> =
        Result.success(OpenCodeManagedState(serverID = server.persistenceID))
    suspend fun restartServer(server: OpenCodeServer): Result<Unit>

    companion object Key : DependencyKey<OpenCodeConfigClient> {
        override val liveValue: OpenCodeConfigClient by lazy { LiveOpenCodeConfigManager() }
        override val testValue: OpenCodeConfigClient = object : OpenCodeConfigClient {
            override suspend fun loadState(server: OpenCodeServer) = Result.success(OpenCodeManagedState())
            override suspend fun saveMcpServer(server: OpenCodeServer, config: OpenCodeMcpConfig, isEdit: Boolean) = Result.success(OpenCodeManagedState())
            override suspend fun setMcpEnabled(server: OpenCodeServer, name: String, enabled: Boolean) = Result.success(OpenCodeManagedState())
            override suspend fun deleteMcpServer(server: OpenCodeServer, name: String) = Result.success(OpenCodeManagedState())
            override suspend fun discoverMcpTools(server: OpenCodeServer, entry: OpenCodeMcpConfig) = Result.success(emptyList<OpenCodeMcpTool>())
            override suspend fun saveAgent(server: OpenCodeServer, agent: OpenCodeAgentConfig, originalId: String?, setAsDefault: Boolean) = Result.success(OpenCodeManagedState())
            override suspend fun setAgentEnabled(server: OpenCodeServer, agentId: String, enabled: Boolean) = Result.success(OpenCodeManagedState())
            override suspend fun setDefaultAgent(server: OpenCodeServer, agentId: String) = Result.success(OpenCodeManagedState())
            override suspend fun deleteAgent(server: OpenCodeServer, agentId: String) = Result.success(OpenCodeManagedState())
            override suspend fun authenticateProviderAndFetchModels(server: OpenCodeServer, providerId: String, apiKey: String) =
                ProviderAuthCheckResult.Verified(emptyList(), validatedLive = false)
            override suspend fun fetchCustomProviderModels(providerId: String, baseUrl: String, apiKey: String, protocol: CustomProviderProtocol) =
                ProviderAuthCheckResult.Verified(emptyList(), validatedLive = false)
            override suspend fun saveCustomProvider(
                server: OpenCodeServer,
                providerId: String,
                displayName: String,
                baseUrl: String,
                apiKey: String,
                protocol: CustomProviderProtocol,
                models: List<OpenCodeModel>,
            ) = CustomProviderSaveResult.Saved(OpenCodeManagedState(), models, validatedLive = false)
            override suspend fun fetchProviderModels(server: OpenCodeServer, providerId: String) = Result.success(emptyList<OpenCodeModel>())
            override suspend fun setDefaultModel(server: OpenCodeServer, providerId: String, modelId: String) = Result.success(OpenCodeManagedState())
            override suspend fun disconnectProvider(server: OpenCodeServer, integrationId: String) = Result.success(OpenCodeManagedState())
            override suspend fun saveCustomSkill(server: OpenCodeServer, id: String?, name: String, description: String, instructions: String) =
                Result.success(OpenCodeManagedState())
            override suspend fun importSkillArchive(server: OpenCodeServer, fileName: String, bytes: ByteArray) =
                Result.success(OpenCodeManagedState())
            override suspend fun deleteSkill(server: OpenCodeServer, skillId: String) = Result.success(OpenCodeManagedState())
            override suspend fun restartServer(server: OpenCodeServer) = Result.success(Unit)
        }
    }
}

class LiveOpenCodeConfigManager(
    private val openCodeClientProvider: () -> OpenCodeClient = { dependency(OpenCodeClient) },
    private val hostBridgeProvider: () -> OpenCodeConfigHostBridge = { dependency(OpenCodeConfigHostBridge) },
    private val transportProvider: () -> OpenCodeTransport = { dependency(OpenCodeTransport) },
    private val sharedStoreProvider: () -> SharedStore = { dependency(SharedStore) },
) : OpenCodeConfigClient {

    private val prettyJson = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    private data class ConfigResolution(
        val documents: List<OpenCodeConfigDocument>,
        val targetServerPath: String?,
        val dirServerPath: String?,
        val hostFile: File?,
        val parsedRoot: JsonObject,
        val recoveredFromBackup: Boolean,
    )

    override suspend fun loadState(server: OpenCodeServer): Result<OpenCodeManagedState> =
        withContext(Dispatchers.IO) {
            runCatching { loadStateInternal(server) }
        }

    private suspend fun loadStateInternal(
        server: OpenCodeServer,
        requiresRestart: Boolean = false,
    ): OpenCodeManagedState = coroutineScope {
        val client = openCodeClientProvider()
        val docsDeferred = async { runCatching { client.configDocuments(server, null) }.getOrDefault(emptyList()) }
        val mcpDeferred = async { runCatching { client.mcpServers(server, null) }.getOrDefault(emptyList()) }
        val resourcesDeferred = async { runCatching { client.mcpResources(server, null) }.getOrDefault(emptyList()) }
        val agentsDeferred = async { runCatching { client.allAgents(server, null) }.getOrDefault(emptyList()) }
        val integrationsDeferred = async { runCatching { client.managedIntegrations(server, null) }.getOrDefault(emptyList()) }
        val providersDeferred = async { runCatching { client.providers(server, null) }.getOrDefault(emptyList()) }
        val credentialsDeferred = async { runCatching { client.credentials(server) }.getOrDefault(emptyList()) }
        val modelsDeferred = async { runCatching { client.allModels(server, null) }.getOrDefault(emptyList()) }
        val defaultModelDeferred = async { runCatching { client.defaultModel(server, null) }.getOrNull() }
        val skillsDeferred = async { runCatching { client.skills(server, null) }.getOrDefault(emptyList()) }

        val documents = docsDeferred.await()
        val resolution = resolveConfigTarget(server, documents)
        val liveMcp = mcpDeferred.await().associateBy { it.name }
        val resourcesByServer = resourcesDeferred.await().groupBy { it.server }
        val mcpConfigs = mergeMcpConfigs(
            server = server,
            root = resolution.parsedRoot,
            liveStatuses = liveMcp,
            resourcesByServer = resourcesByServer,
        )

        val defaultAgentFromConfig = resolution.parsedRoot["default_agent"]?.jsonPrimitive?.content
        val defaultAgent = defaultAgentFromConfig?.ifBlank { null }
            ?: runCatching { sharedStoreProvider().reference(SharedKeys.defaultAgentID).value }.getOrNull()?.ifBlank { null }
            ?: "build"

        val agents = mergeAgents(
            root = resolution.parsedRoot,
            liveAgents = agentsDeferred.await(),
            defaultAgentId = defaultAgent,
        )

        val defaultModelRef = extractModelRefString(resolution.parsedRoot["model"])
            ?: defaultModelDeferred.await()?.id

        val mergedSkills = mergeSkills(
            server = server,
            liveSkills = skillsDeferred.await(),
        )

        OpenCodeManagedState(
            serverID = server.persistenceID,
            configFilePath = resolution.hostFile?.absolutePath ?: resolution.targetServerPath,
            configDirPath = resolution.dirServerPath,
            canWriteLocalConfig = resolution.hostFile != null,
            configExistsOnDisk = resolution.hostFile?.exists() == true,
            defaultModelRef = defaultModelRef,
            defaultAgentID = defaultAgent,
            mcpServers = mcpConfigs,
            agents = agents,
            integrations = integrationsDeferred.await().sortedBy { it.name.lowercase() },
            activeProviders = providersDeferred.await(),
            credentials = credentialsDeferred.await(),
            models = modelsDeferred.await(),
            skills = mergedSkills,
            requiresRestart = requiresRestart,
            recoveredFromBackup = resolution.recoveredFromBackup,
        )
    }

    override suspend fun saveMcpServer(
        server: OpenCodeServer,
        config: OpenCodeMcpConfig,
        isEdit: Boolean,
    ): Result<OpenCodeManagedState> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanName = config.name.trim()
            require(cleanName.isNotEmpty()) { "MCP name is required." }
            require(MCP_NAME_REGEX.matches(cleanName)) {
                "Use only letters, numbers, hyphens, or underscores for the MCP name."
            }
            val cleanEntry = config.copy(name = cleanName)
            val client = openCodeClientProvider()
            val docs = runCatching { client.configDocuments(server, null) }.getOrDefault(emptyList())
            val resolution = resolveConfigTarget(server, docs)
            val existingNames = extractMcpMap(resolution.parsedRoot).keys

            if (!isEdit && existingNames.any { it.equals(cleanName, ignoreCase = true) }) {
                throw IllegalStateException("An MCP server named \"$cleanName\" already exists.")
            }

            // Persist sensitive headers / env vars in Android Keystore-backed SharedStore.
            val sanitizedEntry = persistAndPrepareMcpSecrets(server, cleanEntry)
            val reloaded: Boolean = if (resolution.hostFile != null) {
                writeMergedConfig(server, resolution) { root ->
                    upsertMcpInRoot(root, sanitizedEntry)
                }
            } else {
                true
            }

            if (cleanEntry.enabled) {
                client.upsertMcpServer(server, cleanEntry, null)
            } else {
                client.upsertMcpServer(server, cleanEntry.copy(enabled = false), null)
                runCatching { client.setMCPConnected(server, cleanName, false) }
            }
            loadStateInternal(server, requiresRestart = !reloaded)
        }
    }

    override suspend fun setMcpEnabled(
        server: OpenCodeServer,
        name: String,
        enabled: Boolean,
    ): Result<OpenCodeManagedState> = withContext(Dispatchers.IO) {
        runCatching {
            val client = openCodeClientProvider()
            val docs = runCatching { client.configDocuments(server, null) }.getOrDefault(emptyList())
            val resolution = resolveConfigTarget(server, docs)
            val currentMap = extractMcpMap(resolution.parsedRoot)
            val existing = currentMap[name]
            var requiresRestart = false

            if (existing != null && resolution.hostFile != null) {
                val updated = existing.copy(enabled = enabled)
                val reloaded = writeMergedConfig(server, resolution) { root ->
                    upsertMcpInRoot(root, updated)
                }
                requiresRestart = !reloaded
            }
            runCatching { client.setMCPConnected(server, name, enabled) }
            loadStateInternal(server, requiresRestart = requiresRestart)
        }
    }

    override suspend fun deleteMcpServer(
        server: OpenCodeServer,
        name: String,
    ): Result<OpenCodeManagedState> = withContext(Dispatchers.IO) {
        runCatching {
            val client = openCodeClientProvider()
            val docs = runCatching { client.configDocuments(server, null) }.getOrDefault(emptyList())
            val resolution = resolveConfigTarget(server, docs)
            var requiresRestart = false
            if (resolution.hostFile != null) {
                val reloaded = writeMergedConfig(server, resolution) { root ->
                    removeMcpFromRoot(root, name)
                }
                requiresRestart = !reloaded
            }
            clearStoredMcpSecrets(server, name)
            runCatching { client.removeMcpServer(server, name, null) }
            loadStateInternal(server, requiresRestart = requiresRestart)
        }
    }

    override suspend fun discoverMcpTools(
        server: OpenCodeServer,
        entry: OpenCodeMcpConfig,
    ): Result<List<OpenCodeMcpTool>> = withContext(Dispatchers.IO) {
        runCatching {
            if (entry.transport != OpenCodeMcpTransport.Remote) {
                return@runCatching emptyList()
            }
            val url = entry.url?.trim().orEmpty()
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                return@runCatching emptyList()
            }
            probeRemoteMcpTools(url, entry.headers)
        }
    }

    override suspend fun saveAgent(
        server: OpenCodeServer,
        agent: OpenCodeAgentConfig,
        originalId: String?,
        setAsDefault: Boolean,
    ): Result<OpenCodeManagedState> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanId = normalizeAgentId(agent.id)
            require(cleanId.isNotEmpty()) { "Agent name is required." }
            val client = openCodeClientProvider()
            val docs = runCatching { client.configDocuments(server, null) }.getOrDefault(emptyList())
            val resolution = resolveConfigTarget(server, docs)

            val reloaded = writeMergedConfig(server, resolution) { root ->
                var next = root
                if (originalId != null && originalId != cleanId) {
                    next = removeAgentFromRoot(next, originalId)
                }
                next = upsertAgentInRoot(next, agent.copy(id = cleanId))
                if (setAsDefault && agent.mode == OpenCodeAgentMode.Primary) {
                    next = buildJsonObject {
                        next.forEach { (k, v) -> if (k != "default_agent") put(k, v) }
                        put("default_agent", cleanId)
                    }
                }
                next
            }
            if (setAsDefault && agent.mode == OpenCodeAgentMode.Primary) {
                syncDefaultAgentPreference(cleanId)
            }
            loadStateInternal(server, requiresRestart = !reloaded)
        }
    }

    override suspend fun setAgentEnabled(
        server: OpenCodeServer,
        agentId: String,
        enabled: Boolean,
    ): Result<OpenCodeManagedState> = withContext(Dispatchers.IO) {
        runCatching {
            val client = openCodeClientProvider()
            val docs = runCatching { client.configDocuments(server, null) }.getOrDefault(emptyList())
            val resolution = resolveConfigTarget(server, docs)
            val existing = mergeAgents(resolution.parsedRoot, client.allAgents(server, null), "")
                .firstOrNull { it.id == agentId }
                ?: OpenCodeAgentConfig(id = agentId, name = agentId)

            val reloaded = writeMergedConfig(server, resolution) { root ->
                upsertAgentInRoot(root, existing.copy(enabled = enabled), patchOnlyDisable = true)
            }
            loadStateInternal(server, requiresRestart = !reloaded)
        }
    }

    override suspend fun setDefaultAgent(
        server: OpenCodeServer,
        agentId: String,
    ): Result<OpenCodeManagedState> = withContext(Dispatchers.IO) {
        runCatching {
            val client = openCodeClientProvider()
            val docs = runCatching { client.configDocuments(server, null) }.getOrDefault(emptyList())
            val resolution = resolveConfigTarget(server, docs)
            val reloaded = writeMergedConfig(server, resolution) { root ->
                buildJsonObject {
                    root.forEach { (k, v) -> if (k != "default_agent") put(k, v) }
                    put("default_agent", agentId)
                }
            }
            syncDefaultAgentPreference(agentId)
            loadStateInternal(server, requiresRestart = !reloaded)
        }
    }

    override suspend fun deleteAgent(
        server: OpenCodeServer,
        agentId: String,
    ): Result<OpenCodeManagedState> = withContext(Dispatchers.IO) {
        runCatching {
            val client = openCodeClientProvider()
            val docs = runCatching { client.configDocuments(server, null) }.getOrDefault(emptyList())
            val resolution = resolveConfigTarget(server, docs)
            val wasDefault = resolution.parsedRoot["default_agent"]?.jsonPrimitive?.content == agentId
            val reloaded = writeMergedConfig(server, resolution) { root ->
                val pruned = removeAgentFromRoot(root, agentId)
                if (wasDefault) {
                    buildJsonObject {
                        pruned.forEach { (k, v) -> if (k != "default_agent") put(k, v) }
                    }
                } else {
                    pruned
                }
            }
            if (wasDefault) {
                syncDefaultAgentPreference("")
            }
            loadStateInternal(server, requiresRestart = !reloaded)
        }
    }

    override suspend fun authenticateProviderAndFetchModels(
        server: OpenCodeServer,
        providerId: String,
        apiKey: String,
    ): ProviderAuthCheckResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext ProviderAuthCheckResult.InvalidKey("Enter an API key to connect.")
        }
        val client = openCodeClientProvider()
        val providers = runCatching { client.providers(server, null) }.getOrDefault(emptyList())
        val existingProvider = providers.firstOrNull {
            it.id.equals(providerId, ignoreCase = true) || it.integrationID.equals(providerId, ignoreCase = true)
        }

        // Verify live with the provider's official models endpoint when supported.
        val probe = probeProviderModelsLive(
            providerId = providerId,
            providerInfo = existingProvider,
            apiKey = cleanKey,
        )
        when (probe) {
            is ProviderAuthCheckResult.InvalidKey -> return@withContext probe
            is ProviderAuthCheckResult.NetworkFailure -> return@withContext probe
            is ProviderAuthCheckResult.Verified -> {
                val saveOutcome = runCatching {
                    val existingCreds = runCatching { client.credentials(server) }.getOrDefault(emptyList())
                        .filter { it.integrationID.equals(providerId, ignoreCase = true) }
                    client.connectManagedIntegrationKey(server, providerId, cleanKey, null, null)
                    // Remove superseded old credentials for the same provider so only the updated key stays.
                    val afterCreds = runCatching { client.credentials(server) }.getOrDefault(emptyList())
                        .filter { it.integrationID.equals(providerId, ignoreCase = true) }
                    val newIds = afterCreds.map { it.id }.toSet()
                    if (afterCreds.size > 1) {
                        for (old in existingCreds) {
                            if (old.id in newIds && old != afterCreds.last()) {
                                runCatching { client.deleteCredential(server, old.id) }
                            }
                        }
                    }
                    runCatching { client.reloadLocation(server) }
                    val serverModels = runCatching { client.allModels(server, null) }.getOrDefault(emptyList())
                        .filter { it.providerID.equals(providerId, ignoreCase = true) }
                    mergeDiscoveredModels(serverModels, probe.models)
                }
                return@withContext saveOutcome.fold(
                    onSuccess = { merged ->
                        ProviderAuthCheckResult.Verified(merged, validatedLive = probe.validatedLive)
                    },
                    onFailure = { error ->
                        AppLog.network.error { "provider connect failed for $providerId: ${error.javaClass.simpleName}" }
                        ProviderAuthCheckResult.NetworkFailure(
                            error.message ?: "Could not save credentials to Redcode.",
                        )
                    },
                )
            }
        }
    }

    override suspend fun fetchProviderModels(
        server: OpenCodeServer,
        providerId: String,
    ): Result<List<OpenCodeModel>> = withContext(Dispatchers.IO) {
        runCatching {
            openCodeClientProvider().allModels(server, null)
                .filter { it.providerID.equals(providerId, ignoreCase = true) }
        }
    }

    override suspend fun setDefaultModel(
        server: OpenCodeServer,
        providerId: String,
        modelId: String,
    ): Result<OpenCodeManagedState> = withContext(Dispatchers.IO) {
        runCatching {
            val client = openCodeClientProvider()
            val docs = runCatching { client.configDocuments(server, null) }.getOrDefault(emptyList())
            val resolution = resolveConfigTarget(server, docs)
            val modelRef = "$providerId/$modelId"
            val reloaded = writeMergedConfig(server, resolution) { root ->
                buildJsonObject {
                    if ("\$schema" !in root) put("\$schema", "https://opencode.ai/config.json")
                    root.forEach { (k, v) -> if (k != "model") put(k, v) }
                    put("model", modelRef)
                }
            }
            loadStateInternal(server, requiresRestart = !reloaded)
        }
    }

    override suspend fun disconnectProvider(
        server: OpenCodeServer,
        integrationId: String,
    ): Result<OpenCodeManagedState> = withContext(Dispatchers.IO) {
        runCatching {
            val client = openCodeClientProvider()
            val matching = runCatching { client.credentials(server) }.getOrDefault(emptyList())
                .filter { it.integrationID.equals(integrationId, ignoreCase = true) }
            for (cred in matching) {
                client.deleteCredential(server, cred.id)
            }
            val reloaded = runCatching { client.reloadLocation(server) }.getOrDefault(true)
            loadStateInternal(server, requiresRestart = !reloaded)
        }
    }

    override suspend fun fetchCustomProviderModels(
        providerId: String,
        baseUrl: String,
        apiKey: String,
        protocol: CustomProviderProtocol,
    ): ProviderAuthCheckResult = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (!cleanBase.startsWith("http://") && !cleanBase.startsWith("https://")) {
            return@withContext ProviderAuthCheckResult.NetworkFailure("Enter a valid http:// or https:// Base URL.")
        }
        val cleanId = normalizeAgentId(providerId).ifEmpty { "custom-provider" }
        val endpoint = ProbeSpec(
            url = "$cleanBase/models",
            isAnthropic = protocol.isAnthropic,
        )
        probeEndpointModels(providerId = cleanId, endpoint = endpoint, apiKey = apiKey.trim())
    }

    override suspend fun saveCustomProvider(
        server: OpenCodeServer,
        providerId: String,
        displayName: String,
        baseUrl: String,
        apiKey: String,
        protocol: CustomProviderProtocol,
        models: List<OpenCodeModel>,
    ): CustomProviderSaveResult = withContext(Dispatchers.IO) {
        val cleanId = normalizeAgentId(providerId.ifBlank { displayName })
        if (cleanId.isEmpty()) {
            return@withContext CustomProviderSaveResult.Failed("Enter a provider name or ID.")
        }
        val cleanName = displayName.trim().ifBlank { cleanId }
        val cleanBase = baseUrl.trim().trimEnd('/')
        if (!cleanBase.startsWith("http://") && !cleanBase.startsWith("https://")) {
            return@withContext CustomProviderSaveResult.Failed("Enter a valid http:// or https:// Base URL.")
        }

        val cleanKey = apiKey.trim()
        var resolvedModels = models
        var validatedLive = models.isNotEmpty()
        if (resolvedModels.isEmpty()) {
            when (val probe = fetchCustomProviderModels(cleanId, cleanBase, cleanKey, protocol)) {
                is ProviderAuthCheckResult.InvalidKey ->
                    return@withContext CustomProviderSaveResult.Failed(probe.message)
                is ProviderAuthCheckResult.Verified -> {
                    resolvedModels = probe.models
                    validatedLive = probe.validatedLive
                }
                is ProviderAuthCheckResult.NetworkFailure -> Unit
            }
        }

        val outcome = runCatching {
            val client = openCodeClientProvider()
            val docs = runCatching { client.configDocuments(server, null) }.getOrDefault(emptyList())
            val resolution = resolveConfigTarget(server, docs)
            val modelsToWrite = resolvedModels.take(80)
            val reloaded = writeMergedConfig(server, resolution) { root ->
                upsertCustomProviderInRoot(
                    root = root,
                    providerId = cleanId,
                    displayName = cleanName,
                    baseUrl = cleanBase,
                    packageName = protocol.packageName,
                    models = modelsToWrite,
                )
            }
            if (cleanKey.isNotEmpty()) {
                runCatching { client.connectManagedIntegrationKey(server, cleanId, cleanKey, null, null) }
                runCatching { client.reloadLocation(server) }
            }
            loadStateInternal(server, requiresRestart = !reloaded)
        }

        outcome.fold(
            onSuccess = { st -> CustomProviderSaveResult.Saved(st, resolvedModels, validatedLive) },
            onFailure = { err -> CustomProviderSaveResult.Failed(err.message ?: "Could not save custom provider.") },
        )
    }

    override suspend fun saveCustomSkill(
        server: OpenCodeServer,
        id: String?,
        name: String,
        description: String,
        instructions: String,
    ): Result<OpenCodeManagedState> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanName = name.trim()
            val cleanBody = instructions.trim()
            require(cleanName.isNotEmpty()) { "Skill name is required." }
            require(cleanBody.isNotEmpty()) { "Skill instructions cannot be empty." }
            val slug = normalizeAgentId(id?.takeIf { it.isNotBlank() } ?: cleanName)
            require(slug.isNotEmpty()) { "Use letters or numbers in skill name." }

            val skillsDir = resolveSkillsRootDir(server)
                ?: throw OpenCodeClientError("Local Redcode skills directory is unavailable on this server.")
            val skillFolder = File(skillsDir, slug).apply { mkdirs() }
            val skillFile = File(skillFolder, "SKILL.md")
            val frontmatter = buildString {
                appendLine("---")
                appendLine("name: ${escapeYamlScalar(cleanName)}")
                if (description.isNotBlank()) {
                    appendLine("description: ${escapeYamlScalar(description.trim())}")
                }
                appendLine("---")
                appendLine()
                appendLine(cleanBody)
            }
            atomicWriteString(skillFile, frontmatter)
            val client = openCodeClientProvider()
            val reloaded = runCatching { client.reloadLocation(server) }.getOrDefault(false)
            loadStateInternal(server, requiresRestart = !reloaded)
        }
    }

    override suspend fun importSkillArchive(
        server: OpenCodeServer,
        fileName: String,
        bytes: ByteArray,
    ): Result<OpenCodeManagedState> = withContext(Dispatchers.IO) {
        runCatching {
            require(bytes.isNotEmpty()) { "Selected skill file is empty." }
            val skillsDir = resolveSkillsRootDir(server)
                ?: throw OpenCodeClientError("Local Redcode skills directory is unavailable on this server.")
            val baseSlug = normalizeAgentId(fileName.substringBeforeLast('.')).ifEmpty { "custom-skill" }

            if (fileName.lowercase().endsWith(".md")) {
                val text = bytes.toString(Charsets.UTF_8)
                val parsed = parseFrontmatterAndBody(text)
                val slug = normalizeAgentId(parsed.name.ifBlank { baseSlug }).ifEmpty { baseSlug }
                val destFolder = File(skillsDir, slug).apply { mkdirs() }
                val normalizedText = if (parsed.hasFrontmatter) text else buildString {
                    appendLine("---")
                    appendLine("name: ${escapeYamlScalar(baseSlug)}")
                    appendLine("description: Imported Redcode skill")
                    appendLine("---")
                    appendLine()
                    appendLine(text)
                }
                atomicWriteString(File(destFolder, "SKILL.md"), normalizedText)
            } else {
                val collected = LinkedHashMap<String, ByteArray>()
                ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val rawName = entry.name.replace('\\', '/').trimStart('/')
                        if (!entry.isDirectory && rawName.isNotEmpty()) {
                            val parts = rawName.split('/')
                            require(parts.none { it == ".." || it == "." || it.isEmpty() }) {
                                "Archive contains an unsafe file path: $rawName"
                            }
                            if (!parts.first().startsWith("__MACOSX") && !parts.last().startsWith("._")) {
                                collected[rawName] = zis.readBytes()
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
                require(collected.isNotEmpty()) { "Archive contains no readable files." }

                val skillMdKey = collected.keys.firstOrNull { key ->
                    key.equals("SKILL.md", ignoreCase = true) || key.endsWith("/SKILL.md", ignoreCase = true)
                } ?: collected.keys.firstOrNull { key ->
                    key.lowercase().endsWith(".md")
                } ?: throw IllegalArgumentException("ZIP must contain SKILL.md or a Markdown skill file.")

                val topPrefixes = collected.keys.mapNotNull { it.substringBefore('/', "") }.toSet()
                val singlePrefix = if (collected.keys.all { '/' in it } && topPrefixes.size == 1) topPrefixes.first() else null
                val skillMdBytes = collected[skillMdKey] ?: ByteArray(0)
                val parsed = parseFrontmatterAndBody(skillMdBytes.toString(Charsets.UTF_8))
                val slug = normalizeAgentId(parsed.name.ifBlank { singlePrefix ?: baseSlug }).ifEmpty { baseSlug }
                val destFolder = File(skillsDir, slug)
                val destCanonical = destFolder.canonicalFile
                destCanonical.mkdirs()

                for ((entryPath, contentBytes) in collected) {
                    val rel = if (singlePrefix != null && entryPath.startsWith("$singlePrefix/")) {
                        entryPath.removePrefix("$singlePrefix/")
                    } else {
                        entryPath
                    }
                    if (rel.isEmpty()) continue
                    val finalRel = if (entryPath == skillMdKey && !rel.equals("SKILL.md", ignoreCase = true) && '/' !in rel) {
                        "SKILL.md"
                    } else {
                        rel
                    }
                    val target = File(destCanonical, finalRel).canonicalFile
                    require(target.path.startsWith("${destCanonical.path}${File.separator}")) {
                        "Refusing to extract outside skill folder."
                    }
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { fos -> fos.write(contentBytes) }
                }
            }

            val client = openCodeClientProvider()
            val reloaded = runCatching { client.reloadLocation(server) }.getOrDefault(false)
            loadStateInternal(server, requiresRestart = !reloaded)
        }
    }

    override suspend fun deleteSkill(
        server: OpenCodeServer,
        skillId: String,
    ): Result<OpenCodeManagedState> = withContext(Dispatchers.IO) {
        runCatching {
            val skillsDir = resolveSkillsRootDir(server)
                ?: throw OpenCodeClientError("Local Redcode skills directory is unavailable on this server.")
            val candidate = File(skillsDir, skillId)
            val skillsCanonical = skillsDir.canonicalFile
            val candidateCanonical = candidate.canonicalFile
            require(candidateCanonical.path.startsWith("${skillsCanonical.path}${File.separator}")) {
                "Invalid skill path."
            }
            if (candidateCanonical.exists()) {
                candidateCanonical.deleteRecursively()
            }
            val client = openCodeClientProvider()
            val reloaded = runCatching { client.reloadLocation(server) }.getOrDefault(false)
            loadStateInternal(server, requiresRestart = !reloaded)
        }
    }

    override suspend fun restartServer(server: OpenCodeServer): Result<Unit> =
        hostBridgeProvider().restartServer(server)

    private fun resolveConfigTarget(
        server: OpenCodeServer,
        documents: List<OpenCodeConfigDocument>,
    ): ConfigResolution {
        val bridge = hostBridgeProvider()
        val dirEntry = documents.lastOrNull { it.type == "directory" }
        val docEntries = documents.filter { it.type == "document" }
        val preferredDoc = docEntries
            .sortedBy { doc ->
                when {
                    doc.path.endsWith("/redcode.jsonc") || doc.path.endsWith("/redcode.json") -> 1
                    else -> 0
                }
            }
            .lastOrNull { doc ->
                dirEntry == null || doc.path.startsWith(dirEntry.path)
            } ?: docEntries.lastOrNull()

        val targetServerPath = preferredDoc?.path ?: dirEntry?.path?.let { dir ->
            val trimmed = dir.trimEnd('/')
            "$trimmed/redcode.json"
        } ?: "/root/.config/redcode/redcode.json".takeIf { fallback ->
            bridge.resolveHostFile(server, fallback) != null
        }
        val hostFile = targetServerPath?.let { bridge.resolveHostFile(server, it) }

        var recovered = false
        val rootObj: JsonObject = if (hostFile != null) {
            readJsonWithRecovery(hostFile) { recovered = true }
                ?: preferredDoc?.info
                ?: JsonObject(emptyMap())
        } else {
            preferredDoc?.info ?: JsonObject(emptyMap())
        }

        return ConfigResolution(
            documents = documents,
            targetServerPath = targetServerPath,
            dirServerPath = dirEntry?.path,
            hostFile = hostFile,
            parsedRoot = rootObj,
            recoveredFromBackup = recovered,
        )
    }

    private fun readJsonWithRecovery(file: File, onRecovered: () -> Unit): JsonObject? {
        if (!file.exists()) return JsonObject(emptyMap())
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        if (raw.isBlank()) return JsonObject(emptyMap())
        parseConfigJson(raw, stripComments = file.extension.equals("jsonc", ignoreCase = true))?.let {
            return it
        }
        // Preserve corrupted file and restore from .bak if valid.
        AppLog.app.error { "Detected malformed Redcode config at ${file.name}; attempting backup recovery" }
        runCatching {
            val corruptCopy = File(file.parentFile, "${file.name}.corrupt.${System.currentTimeMillis()}")
            file.copyTo(corruptCopy, overwrite = true)
        }
        val backup = File(file.parentFile, "${file.name}.bak")
        if (backup.exists()) {
            val backupRaw = runCatching { backup.readText(Charsets.UTF_8) }.getOrNull()
            val parsedBackup = backupRaw?.let { parseConfigJson(it, stripComments = false) }
            if (parsedBackup != null) {
                runCatching {
                    atomicWriteString(file, prettyJson.encodeToString(JsonObject.serializer(), parsedBackup) + "\n")
                }
                onRecovered()
                return parsedBackup
            }
        }
        return null
    }

    private suspend fun writeMergedConfig(
        server: OpenCodeServer,
        resolution: ConfigResolution,
        transform: (JsonObject) -> JsonObject,
    ): Boolean {
        val targetFile = resolution.hostFile
            ?: throw OpenCodeClientError(
                "Remote server config files cannot be edited from this device without local runtime access.",
            )
        val merged = transform(resolution.parsedRoot)
        val encoded = prettyJson.encodeToString(JsonObject.serializer(), merged) + "\n"
        val backupFile = File(targetFile.parentFile, "${targetFile.name}.bak")
        val hadExisting = targetFile.exists()

        targetFile.parentFile?.mkdirs()
        if (hadExisting) {
            runCatching { targetFile.copyTo(backupFile, overwrite = true) }
        }

        atomicWriteString(targetFile, encoded)

        val client = openCodeClientProvider()
        return try {
            val reloaded = client.reloadLocation(server)
            reloaded
        } catch (error: Exception) {
            // Roll back to previous backup if OpenCode rejects the written configuration.
            if (hadExisting && backupFile.exists()) {
                runCatching {
                    atomicWriteString(targetFile, backupFile.readText(Charsets.UTF_8))
                }
            }
            throw error
        }
    }

    private fun atomicWriteString(targetFile: File, content: String) {
        val parent = targetFile.parentFile ?: throw IOException("Missing parent directory for config")
        parent.mkdirs()
        val tmpFile = File(parent, "${targetFile.name}.tmp.${System.nanoTime()}")
        try {
            tmpFile.writeText(content, Charsets.UTF_8)
            try {
                Files.move(
                    tmpFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Exception) {
                Files.move(tmpFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmpFile.exists()) runCatching { tmpFile.delete() }
        }
    }

    private fun parseConfigJson(raw: String, stripComments: Boolean): JsonObject? {
        val cleaned = if (stripComments) stripJsonComments(raw) else raw
        return runCatching { WireJson.parseToJsonElement(cleaned).jsonObject }.getOrNull()
    }

    private fun stripJsonComments(input: String): String {
        val out = StringBuilder(input.length)
        var i = 0
        var inString = false
        var escape = false
        while (i < input.length) {
            val c = input[i]
            if (inString) {
                out.append(c)
                if (escape) {
                    escape = false
                } else if (c == '\\') {
                    escape = true
                } else if (c == '"') {
                    inString = false
                }
                i++
                continue
            }
            if (c == '"') {
                inString = true
                out.append(c)
                i++
            } else if (c == '/' && i + 1 < input.length && input[i + 1] == '/') {
                i += 2
                while (i < input.length && input[i] != '\n') i++
            } else if (c == '/' && i + 1 < input.length && input[i + 1] == '*') {
                i += 2
                while (i + 1 < input.length && !(input[i] == '*' && input[i + 1] == '/')) i++
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    private fun mergeMcpConfigs(
        server: OpenCodeServer,
        root: JsonObject,
        liveStatuses: Map<String, ai.opencode.server.model.OpenCodeMCPServer>,
        resourcesByServer: Map<String, List<OpenCodeMcpResource>>,
    ): List<OpenCodeMcpConfig> {
        val configEntries = extractMcpMap(root)
        val merged = LinkedHashMap<String, OpenCodeMcpConfig>()

        for ((name, entry) in configEntries) {
            val live = liveStatuses[name]
            val storedHeaders = readStoredMcpHeaders(server, name)
            merged[name] = entry.copy(
                liveStatus = live?.status,
                integrationID = live?.integrationID,
                resources = resourcesByServer[name].orEmpty(),
                headers = entry.headers.ifEmpty { storedHeaders },
                hasStoredSecrets = storedHeaders.isNotEmpty() || entry.headers.isNotEmpty() ||
                    entry.environment.keys.any { looksSensitiveKey(it) },
                isFromConfig = true,
            )
        }
        for ((name, live) in liveStatuses) {
            if (name !in merged) {
                merged[name] = OpenCodeMcpConfig(
                    name = name,
                    transport = OpenCodeMcpTransport.Remote,
                    enabled = live.status != ai.opencode.server.model.OpenCodeMCPServer.Status.Disabled,
                    liveStatus = live.status,
                    integrationID = live.integrationID,
                    resources = resourcesByServer[name].orEmpty(),
                    isFromConfig = false,
                )
            }
        }
        return merged.values.sortedBy { it.name.lowercase() }
    }

    private fun extractMcpMap(root: JsonObject): Map<String, OpenCodeMcpConfig> {
        val mcpEl = root["mcp"] as? JsonObject ?: return emptyMap()
        val rawMap = if (mcpEl["servers"] is JsonObject) {
            mcpEl["servers"]!!.jsonObject
        } else {
            mcpEl.filterKeys { it != "timeout" }
        }
        val out = LinkedHashMap<String, OpenCodeMcpConfig>()
        for ((name, value) in rawMap) {
            val obj = value as? JsonObject ?: continue
            val typeStr = obj["type"]?.jsonPrimitive?.content ?: "local"
            val transport = OpenCodeMcpTransport.of(typeStr)
            val command = (obj["command"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.content } ?: emptyList()
            val cwd = obj["cwd"]?.jsonPrimitive?.content
            val env = (obj["environment"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.content }.orEmpty()
            val url = obj["url"]?.jsonPrimitive?.content
            val headers = (obj["headers"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.content }.orEmpty()
            val disabled = obj["disabled"]?.jsonPrimitive?.booleanOrNull == true
            val enabledFlag = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
            val enabled = !disabled && enabledFlag
            val timeoutMs = (obj["timeout"] as? JsonPrimitive)?.intOrNull
                ?: (obj["timeout"] as? JsonObject)?.get("execution")?.jsonPrimitive?.intOrNull
            out[name] = OpenCodeMcpConfig(
                name = name,
                transport = transport,
                command = command,
                cwd = cwd,
                environment = env,
                url = url,
                headers = headers,
                enabled = enabled,
                timeoutMs = timeoutMs,
            )
        }
        return out
    }

    private fun upsertMcpInRoot(root: JsonObject, entry: OpenCodeMcpConfig): JsonObject {
        val existingMcp = (root["mcp"] as? JsonObject) ?: JsonObject(emptyMap())
        val currentServers = extractMcpMap(root).toMutableMap()
        currentServers[entry.name] = entry

        val serversJson = buildJsonObject {
            for ((name, item) in currentServers) {
                put(name, buildMcpWireConfig(item))
            }
        }
        val newMcp = buildJsonObject {
            existingMcp["timeout"]?.let { put("timeout", it) }
            put("servers", serversJson)
        }
        return buildJsonObject {
            if ("\$schema" !in root) put("\$schema", "https://opencode.ai/config.json")
            root.forEach { (k, v) -> if (k != "mcp") put(k, v) }
            put("mcp", newMcp)
        }
    }

    private fun removeMcpFromRoot(root: JsonObject, name: String): JsonObject {
        val existingMcp = (root["mcp"] as? JsonObject) ?: return root
        val currentServers = extractMcpMap(root).toMutableMap()
        currentServers.remove(name)
        val serversJson = buildJsonObject {
            for ((itemName, item) in currentServers) {
                put(itemName, buildMcpWireConfig(item))
            }
        }
        val newMcp = buildJsonObject {
            existingMcp["timeout"]?.let { put("timeout", it) }
            if (serversJson.isNotEmpty()) put("servers", serversJson)
        }
        return buildJsonObject {
            root.forEach { (k, v) ->
                if (k == "mcp") {
                    if (newMcp.isNotEmpty()) put("mcp", newMcp)
                } else {
                    put(k, v)
                }
            }
        }
    }

    private fun mergeAgents(
        root: JsonObject,
        liveAgents: List<OpenCodeAgentConfig>,
        defaultAgentId: String,
    ): List<OpenCodeAgentConfig> {
        val builtInIds = setOf(
            "build", "plan", "chat", "general", "explore", "compaction", "title", "summary",
            "architect", "reviewer", "debugger", "tester", "critic", "swarm", "strategist",
            "tournament", "coordinator",
        )
        val configAgents = extractAgentsFromConfig(root)
        val byId = LinkedHashMap<String, OpenCodeAgentConfig>()

        for (live in liveAgents) {
            val fromCfg = configAgents[live.id]
            byId[live.id] = live.copy(
                description = fromCfg?.description?.ifBlank { live.description } ?: live.description,
                model = fromCfg?.model ?: live.model,
                system = fromCfg?.system ?: live.system,
                temperature = fromCfg?.temperature ?: live.temperature,
                enabled = fromCfg?.enabled ?: live.enabled,
                permissions = fromCfg?.permissions?.takeIf { it.isNotEmpty() } ?: live.permissions,
                isBuiltIn = live.id.lowercase() in builtInIds,
                isDefault = live.id == defaultAgentId && live.mode == OpenCodeAgentMode.Primary,
            )
        }
        for ((id, cfg) in configAgents) {
            if (id !in byId) {
                byId[id] = cfg.copy(
                    isBuiltIn = false,
                    isDefault = id == defaultAgentId && cfg.mode == OpenCodeAgentMode.Primary,
                )
            }
        }
        return byId.values.filter { !it.hidden }.sortedWith(
            compareBy<OpenCodeAgentConfig> { it.mode != OpenCodeAgentMode.Primary }
                .thenBy { !it.isDefault }
                .thenBy { it.name.lowercase() },
        )
    }

    private fun extractAgentsFromConfig(root: JsonObject): Map<String, OpenCodeAgentConfig> {
        val rawAgents = (root["agents"] as? JsonObject) ?: (root["agent"] as? JsonObject) ?: return emptyMap()
        val result = LinkedHashMap<String, OpenCodeAgentConfig>()
        for ((id, value) in rawAgents) {
            val obj = value as? JsonObject ?: continue
            val model = extractModelRefString(obj["model"])
            val mode = OpenCodeAgentMode.of(obj["mode"]?.jsonPrimitive?.content)
            val description = obj["description"]?.jsonPrimitive?.content.orEmpty()
            val system = obj["system"]?.jsonPrimitive?.content ?: obj["prompt"]?.jsonPrimitive?.content
            val disabled = obj["disabled"]?.jsonPrimitive?.booleanOrNull == true
            val temp = ((obj["request"] as? JsonObject)?.get("body") as? JsonObject)
                ?.get("temperature")?.jsonPrimitive?.doubleOrNull
                ?: obj["temperature"]?.jsonPrimitive?.doubleOrNull
            val permissions = (obj["permissions"] as? JsonArray)?.mapNotNull { el ->
                val p = el as? JsonObject ?: return@mapNotNull null
                val action = p["action"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val resource = p["resource"]?.jsonPrimitive?.content ?: "*"
                val effect = OpenCodePermissionEffect.of(p["effect"]?.jsonPrimitive?.content)
                OpenCodePermissionRule(action = action, resource = resource, effect = effect)
            }.orEmpty()
            result[id] = OpenCodeAgentConfig(
                id = id,
                name = id,
                description = description,
                mode = mode,
                model = model,
                system = system,
                temperature = temp,
                enabled = !disabled,
                permissions = permissions,
            )
        }
        return result
    }

    private fun upsertAgentInRoot(
        root: JsonObject,
        agent: OpenCodeAgentConfig,
        patchOnlyDisable: Boolean = false,
    ): JsonObject {
        val existingMap = ((root["agents"] as? JsonObject) ?: (root["agent"] as? JsonObject))
            ?.toMutableMap() ?: LinkedHashMap()
        val prevObj = existingMap[agent.id] as? JsonObject

        val agentObj = if (patchOnlyDisable && prevObj != null) {
            buildJsonObject {
                prevObj.forEach { (k, v) -> if (k != "disabled") put(k, v) }
                if (!agent.enabled) put("disabled", true)
            }
        } else {
            buildJsonObject {
                put("mode", agent.mode.rawValue)
                if (agent.description.isNotBlank()) put("description", agent.description.trim())
                if (!agent.model.isNullOrBlank()) put("model", agent.model.trim())
                if (!agent.system.isNullOrBlank()) put("system", agent.system.trim())
                if (!agent.enabled) put("disabled", true)
                agent.temperature?.let { t ->
                    put(
                        "request",
                        buildJsonObject {
                            put(
                                "body",
                                buildJsonObject {
                                    put("temperature", t)
                                },
                            )
                        },
                    )
                }
                if (agent.permissions.isNotEmpty()) {
                    put(
                        "permissions",
                        buildJsonArray {
                            for (rule in agent.permissions) {
                                add(
                                    buildJsonObject {
                                        put("action", rule.action)
                                        put("resource", rule.resource)
                                        put("effect", rule.effect.rawValue)
                                    },
                                )
                            }
                        },
                    )
                }
            }
        }

        existingMap[agent.id] = agentObj
        return buildJsonObject {
            if ("\$schema" !in root) put("\$schema", "https://opencode.ai/config.json")
            root.forEach { (k, v) -> if (k != "agents" && k != "agent") put(k, v) }
            put("agents", JsonObject(existingMap))
        }
    }

    private fun removeAgentFromRoot(root: JsonObject, agentId: String): JsonObject {
        val existingMap = ((root["agents"] as? JsonObject) ?: (root["agent"] as? JsonObject))
            ?.toMutableMap() ?: return root
        existingMap.remove(agentId)
        return buildJsonObject {
            root.forEach { (k, v) ->
                if (k == "agents" || k == "agent") {
                    if (k == "agents" && existingMap.isNotEmpty()) put("agents", JsonObject(existingMap))
                } else {
                    put(k, v)
                }
            }
        }
    }

    private fun extractModelRefString(element: JsonElement?): String? {
        if (element is JsonPrimitive && element.isString) return element.content.ifBlank { null }
        val obj = element as? JsonObject ?: return null
        val p = obj["providerID"]?.jsonPrimitive?.content ?: return null
        val m = obj["model"]?.jsonPrimitive?.content ?: obj["id"]?.jsonPrimitive?.content ?: return null
        val v = obj["variant"]?.jsonPrimitive?.content
        return if (!v.isNullOrBlank()) "$p/$m#$v" else "$p/$m"
    }

    private fun syncDefaultAgentPreference(agentId: String) {
        runCatching {
            sharedStoreProvider().reference(SharedKeys.defaultAgentID).set(agentId)
        }
    }

    private fun mcpSecretsKey(server: OpenCodeServer, name: String): SharedKey<Map<String, String>> =
        SharedKey.keychain("mcp_headers_${server.persistenceID}_$name", emptyMap())

    private fun readStoredMcpHeaders(server: OpenCodeServer, name: String): Map<String, String> =
        runCatching { sharedStoreProvider().reference(mcpSecretsKey(server, name)).value }.getOrDefault(emptyMap())

    private fun persistAndPrepareMcpSecrets(server: OpenCodeServer, entry: OpenCodeMcpConfig): OpenCodeMcpConfig {
        if (entry.transport == OpenCodeMcpTransport.Remote && entry.headers.isNotEmpty()) {
            runCatching {
                sharedStoreProvider().reference(mcpSecretsKey(server, entry.name)).set(entry.headers)
                sharedStoreProvider().flush()
            }
        }
        return entry
    }

    private fun clearStoredMcpSecrets(server: OpenCodeServer, name: String) {
        runCatching {
            sharedStoreProvider().reference(mcpSecretsKey(server, name)).set(emptyMap())
            sharedStoreProvider().flush()
        }
    }

    private fun looksSensitiveKey(key: String): Boolean {
        val lower = key.lowercase()
        return lower.contains("key") || lower.contains("token") || lower.contains("secret") || lower.contains("auth")
    }

    private fun probeRemoteMcpTools(url: String, headers: Map<String, String>): List<OpenCodeMcpTool> {
        val http = transportProvider().request
        val callClient = http.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

        val initPayload = """
            {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"Redcode","version":"0.2.0"}}}
        """.trimIndent()
        val initReqBuilder = Request.Builder()
            .url(url)
            .post(initPayload.toRequestBody("application/json".toMediaType()))
            .header("Accept", "application/json, text/event-stream")
            .header("Content-Type", "application/json")
        headers.forEach { (k, v) -> if (k.isNotBlank()) initReqBuilder.header(k, v) }

        var mcpSessionId: String? = null
        callClient.newCall(initReqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw OpenCodeClientError("MCP server returned HTTP ${resp.code}")
            }
            mcpSessionId = resp.header("Mcp-Session-Id")
        }

        val listPayload = """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}"""
        val listReqBuilder = Request.Builder()
            .url(url)
            .post(listPayload.toRequestBody("application/json".toMediaType()))
            .header("Accept", "application/json, text/event-stream")
            .header("Content-Type", "application/json")
        mcpSessionId?.let { listReqBuilder.header("Mcp-Session-Id", it) }
        headers.forEach { (k, v) -> if (k.isNotBlank()) listReqBuilder.header(k, v) }

        callClient.newCall(listReqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw OpenCodeClientError("Could not list tools (HTTP ${resp.code})")
            }
            val bodyText = resp.body?.string().orEmpty()
            return parseMcpToolsListPayload(bodyText)
        }
    }

    internal fun parseMcpToolsListPayload(rawBody: String): List<OpenCodeMcpTool> {
        val jsonPayload = if (rawBody.trimStart().startsWith("{")) {
            rawBody
        } else {
            // Streamable HTTP / SSE responds with `data: { ... }` frames.
            rawBody.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("data:") }
                .map { it.removePrefix("data:").trim() }
                .lastOrNull { it.startsWith("{") }
                ?: return emptyList()
        }
        val obj = runCatching { WireJson.parseToJsonElement(jsonPayload).jsonObject }.getOrNull() ?: return emptyList()
        val tools = (obj["result"] as? JsonObject)?.get("tools") as? JsonArray ?: return emptyList()
        return tools.mapNotNull { el ->
            val tool = el as? JsonObject ?: return@mapNotNull null
            val name = tool["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val desc = tool["description"]?.jsonPrimitive?.content.orEmpty()
            OpenCodeMcpTool(name = name, description = desc)
        }
    }

    private fun upsertCustomProviderInRoot(
        root: JsonObject,
        providerId: String,
        displayName: String,
        baseUrl: String,
        packageName: String,
        models: List<OpenCodeModel>,
    ): JsonObject {
        val existingProviders = ((root["providers"] as? JsonObject) ?: (root["provider"] as? JsonObject))
            ?.toMutableMap() ?: LinkedHashMap()
        val prevObj = existingProviders[providerId] as? JsonObject
        val existingModels = (prevObj?.get("models") as? JsonObject)?.toMutableMap() ?: LinkedHashMap()
        for (m in models) {
            existingModels[m.modelID] = buildJsonObject {
                put("modelID", m.modelID)
                put("name", m.name.ifBlank { m.modelID })
            }
        }
        val providerObj = buildJsonObject {
            put("name", displayName)
            put("package", packageName)
            put(
                "settings",
                buildJsonObject {
                    put("baseURL", baseUrl)
                },
            )
            if (existingModels.isNotEmpty()) {
                put("models", JsonObject(existingModels))
            }
        }
        existingProviders[providerId] = providerObj
        return buildJsonObject {
            if ("\$schema" !in root) put("\$schema", "https://opencode.ai/config.json")
            root.forEach { (k, v) -> if (k != "providers" && k != "provider") put(k, v) }
            put("providers", JsonObject(existingProviders))
        }
    }

    private fun resolveSkillsRootDir(server: OpenCodeServer): File? =
        hostBridgeProvider().resolveHostFile(server, "/root/.config/redcode/skills")

    private fun mergeSkills(
        server: OpenCodeServer,
        liveSkills: List<ai.opencode.server.model.OpenCodeAutocompleteSkill>,
    ): List<OpenCodeSkillConfig> {
        val diskRoot = resolveSkillsRootDir(server)
        val byId = LinkedHashMap<String, OpenCodeSkillConfig>()

        diskRoot?.listFiles()?.forEach { entry ->
            if (!entry.isDirectory) return@forEach
            val md = File(entry, "SKILL.md").takeIf { it.isFile } ?: return@forEach
            val raw = runCatching { md.readText(Charsets.UTF_8) }.getOrNull() ?: return@forEach
            val parsed = parseFrontmatterAndBody(raw)
            val id = entry.name
            byId[id] = OpenCodeSkillConfig(
                id = id,
                name = parsed.name.ifBlank { id },
                description = parsed.description,
                content = parsed.body,
                hostPath = md.absolutePath,
                isBuiltIn = false,
                isEditable = true,
            )
        }

        for (live in liveSkills) {
            val existing = byId[live.id]
            if (existing != null) {
                byId[live.id] = existing.copy(
                    name = live.name.ifBlank { existing.name },
                    description = live.description ?: existing.description,
                )
            } else {
                val builtIn = live.id == "redcode" || live.id == "report" || live.id == "opencode"
                byId[live.id] = OpenCodeSkillConfig(
                    id = live.id,
                    name = live.name.ifBlank { live.id },
                    description = live.description.orEmpty(),
                    content = "",
                    hostPath = null,
                    isBuiltIn = builtIn,
                    isEditable = false,
                )
            }
        }

        return byId.values.sortedWith(
            compareBy<OpenCodeSkillConfig> { it.isBuiltIn }
                .thenBy { it.name.lowercase() },
        )
    }

    private data class ParsedSkillMarkdown(
        val hasFrontmatter: Boolean,
        val name: String,
        val description: String,
        val body: String,
    )

    private fun parseFrontmatterAndBody(raw: String): ParsedSkillMarkdown {
        val normalized = raw.replace("\r\n", "\n")
        if (!normalized.startsWith("---\n")) {
            return ParsedSkillMarkdown(hasFrontmatter = false, name = "", description = "", body = normalized.trim())
        }
        val endIdx = normalized.indexOf("\n---\n", startIndex = 4)
        if (endIdx < 0) {
            return ParsedSkillMarkdown(hasFrontmatter = false, name = "", description = "", body = normalized.trim())
        }
        val yaml = normalized.substring(4, endIdx)
        val body = normalized.substring(endIdx + 5).trim()
        var name = ""
        var desc = ""
        for (line in yaml.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("name:", ignoreCase = true)) {
                name = unquoteYamlScalar(trimmed.substringAfter(':'))
            } else if (trimmed.startsWith("description:", ignoreCase = true)) {
                desc = unquoteYamlScalar(trimmed.substringAfter(':'))
            }
        }
        return ParsedSkillMarkdown(hasFrontmatter = true, name = name, description = desc, body = body)
    }

    private fun escapeYamlScalar(value: String): String {
        val clean = value.replace("\r", " ").replace("\n", " ").trim()
        return if (clean.any { it in listOf(':', '#', '"', '\'', '-', '[', ']') }) {
            "\"${clean.replace("\"", "\\\"")}\""
        } else {
            clean
        }
    }

    private fun unquoteYamlScalar(raw: String): String {
        val t = raw.trim()
        return if ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'"))) {
            t.substring(1, t.length - 1)
        } else {
            t
        }
    }

    private fun probeProviderModelsLive(
        providerId: String,
        providerInfo: ai.opencode.server.model.OpenCodeProviderInfo?,
        apiKey: String,
    ): ProviderAuthCheckResult {
        val endpoint = resolveModelsProbeSpec(providerId, providerInfo)
            ?: return ProviderAuthCheckResult.Verified(emptyList(), validatedLive = false)
        return probeEndpointModels(providerId, endpoint, apiKey)
    }

    private fun probeEndpointModels(
        providerId: String,
        endpoint: ProbeSpec,
        apiKey: String,
    ): ProviderAuthCheckResult {
        val http = transportProvider().request
        val client = http.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

        val reqUrl = if (endpoint.isGoogle && apiKey.isNotEmpty()) "${endpoint.url}?key=$apiKey" else endpoint.url
        val reqBuilder = Request.Builder()
            .url(reqUrl)
            .get()
            .header("Accept", "application/json")
        if (apiKey.isNotEmpty()) {
            if (endpoint.isAnthropic) {
                reqBuilder.header("x-api-key", apiKey)
                reqBuilder.header("anthropic-version", "2023-06-01")
            } else if (!endpoint.isGoogle) {
                reqBuilder.header("Authorization", "Bearer $apiKey")
            }
        }

        return try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                when {
                    resp.code == 401 || resp.code == 403 ->
                        ProviderAuthCheckResult.InvalidKey("Invalid API key. Check your key and try again.")
                    !resp.isSuccessful -> {
                        val msg = if (resp.code >= 500) {
                            "Provider service error (HTTP ${resp.code}). Please try again."
                        } else {
                            "Authentication failed (HTTP ${resp.code}). Check your API key."
                        }
                        if (resp.code == 400) ProviderAuthCheckResult.InvalidKey(msg) else ProviderAuthCheckResult.NetworkFailure(msg)
                    }
                    else -> {
                        val raw = resp.body?.string().orEmpty()
                        val discovered = parseProviderModelsJson(providerId, raw, endpoint)
                        ProviderAuthCheckResult.Verified(discovered, validatedLive = true)
                    }
                }
            }
        } catch (error: IOException) {
            AppLog.network.error { "live model discovery failed for $providerId: ${error.javaClass.simpleName}" }
            ProviderAuthCheckResult.NetworkFailure("Network error while fetching models. Check your connection and retry.")
        }
    }

    private data class ProbeSpec(
        val url: String,
        val isAnthropic: Boolean = false,
        val isGoogle: Boolean = false,
    )

    private fun resolveModelsProbeSpec(
        providerId: String,
        info: ai.opencode.server.model.OpenCodeProviderInfo?,
    ): ProbeSpec? {
        val pkg = info?.packageName.orEmpty()
        val id = providerId.lowercase()
        val knownBase = KNOWN_PROVIDER_BASE_URLS[id]
        val base = info?.baseURL?.trimEnd('/') ?: knownBase ?: return null
        return when {
            id == "anthropic" || pkg.contains("anthropic") ->
                ProbeSpec(url = "$base/models", isAnthropic = true)
            id == "google" ->
                ProbeSpec(url = "https://generativelanguage.googleapis.com/v1beta/models", isGoogle = true)
            else ->
                ProbeSpec(url = "$base/models")
        }
    }

    internal fun parseProviderModelsJson(
        providerId: String,
        raw: String,
        isGoogle: Boolean = false,
    ): List<OpenCodeModel> = parseProviderModelsJson(providerId, raw, ProbeSpec("", isGoogle = isGoogle))

    private fun parseProviderModelsJson(
        providerId: String,
        raw: String,
        spec: ProbeSpec,
    ): List<OpenCodeModel> {
        val root = runCatching { WireJson.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return emptyList()
        if (spec.isGoogle) {
            val models = root["models"] as? JsonArray ?: return emptyList()
            return models.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val rawName = obj["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val modelId = rawName.removePrefix("models/")
                val display = obj["displayName"]?.jsonPrimitive?.content ?: modelId
                val context = obj["inputTokenLimit"]?.jsonPrimitive?.intOrNull
                val supportsTemp = obj["temperature"]?.jsonPrimitive?.booleanOrNull ?: true
                OpenCodeModel(
                    modelID = modelId,
                    providerID = providerId,
                    name = display,
                    contextLimit = context,
                    supportsTemperature = supportsTemp,
                )
            }
        }
        val dataArr = root["data"] as? JsonArray ?: return emptyList()
        return dataArr.mapIndexedNotNull { idx, el ->
            val obj = el as? JsonObject ?: return@mapIndexedNotNull null
            val id = obj["id"]?.jsonPrimitive?.content ?: return@mapIndexedNotNull null
            val name = obj["display_name"]?.jsonPrimitive?.content
                ?: obj["name"]?.jsonPrimitive?.content
                ?: id
            val ctx = obj["context_length"]?.jsonPrimitive?.intOrNull
                ?: obj["max_tokens"]?.jsonPrimitive?.intOrNull
                ?: (obj["top_provider"] as? JsonObject)?.get("context_length")?.jsonPrimitive?.intOrNull
            val caps = obj["capabilities"] as? JsonObject
            val supportsTemp = caps?.get("temperature")?.jsonPrimitive?.booleanOrNull ?: true
            val created = obj["created"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            Triple(
                created,
                idx,
                OpenCodeModel(
                    modelID = id,
                    providerID = providerId,
                    name = name,
                    contextLimit = ctx,
                    supportsTemperature = supportsTemp,
                ),
            )
        }.sortedWith(
            compareByDescending<Triple<Long, Int, OpenCodeModel>> { it.first }
                .thenBy { it.second },
        ).map { it.third }
    }

    private fun mergeDiscoveredModels(
        serverModels: List<OpenCodeModel>,
        liveModels: List<OpenCodeModel>,
    ): List<OpenCodeModel> {
        if (liveModels.isEmpty()) return serverModels
        val byId = LinkedHashMap<String, OpenCodeModel>()
        for (m in serverModels) byId[m.modelID] = m
        for (live in liveModels) {
            val existing = byId[live.modelID]
            if (existing == null) {
                byId[live.modelID] = live
            } else if (existing.contextLimit == null && live.contextLimit != null) {
                byId[live.modelID] = existing.copy(contextLimit = live.contextLimit)
            }
        }
        return byId.values.toList()
    }

    private fun normalizeAgentId(raw: String): String =
        raw.trim().lowercase()
            .replace(Regex("[^a-z0-9_-]+"), "-")
            .trim('-')

    companion object {
        private val MCP_NAME_REGEX = Regex("^[a-zA-Z0-9_-]+$")
        private val KNOWN_PROVIDER_BASE_URLS = mapOf(
            "anthropic" to "https://api.anthropic.com/v1",
            "openai" to "https://api.openai.com/v1",
            "google" to "https://generativelanguage.googleapis.com/v1beta",
            "openrouter" to "https://openrouter.ai/api/v1",
            "groq" to "https://api.groq.com/openai/v1",
            "deepseek" to "https://api.deepseek.com",
            "xai" to "https://api.x.ai/v1",
            "mistral" to "https://api.mistral.ai/v1",
            "togetherai" to "https://api.together.xyz/v1",
            "fireworks-ai" to "https://api.fireworks.ai/inference/v1",
            "cerebras" to "https://api.cerebras.ai/v1",
            "deepinfra" to "https://api.deepinfra.com/v1/openai",
            "perplexity" to "https://api.perplexity.ai",
            "cohere" to "https://api.cohere.ai/compatibility/v1",
            "nvidia" to "https://integrate.api.nvidia.com/v1",
            "moonshotai" to "https://api.moonshot.ai/v1",
            "zhipuai" to "https://open.bigmodel.cn/api/paas/v4",
            "siliconflow" to "https://api.siliconflow.cn/v1",
        )
    }
}
