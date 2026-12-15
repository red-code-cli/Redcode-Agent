package ai.opencode.feature.settings.serverconfig

import ai.opencode.core.dependencies.Dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.cancellable
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeServerEvent
import ai.opencode.server.config.OpenCodeConfigClient
import ai.opencode.server.model.CustomProviderProtocol
import ai.opencode.server.model.CustomProviderSaveResult
import ai.opencode.server.model.OpenCodeAgentConfig
import ai.opencode.server.model.OpenCodeAgentMode
import ai.opencode.server.model.OpenCodeIntegrationInfo
import ai.opencode.server.model.OpenCodeManagedState
import ai.opencode.server.model.OpenCodeMcpConfig
import ai.opencode.server.model.OpenCodeMcpTool
import ai.opencode.server.model.OpenCodeMcpTransport
import ai.opencode.server.model.OpenCodeModel
import ai.opencode.server.model.OpenCodePermissionRule
import ai.opencode.server.model.OpenCodeSkillConfig
import ai.opencode.server.model.ProviderAuthCheckResult
import kotlinx.coroutines.flow.catch

class ServerConfigFeature : Reducer<ServerConfigFeature.State, ServerConfigFeature.Action> {

    data class KeyValueDraft(
        val key: String = "",
        val value: String = "",
    )

    data class McpEditorState(
        val isEdit: Boolean = false,
        val name: String = "",
        val transport: OpenCodeMcpTransport = OpenCodeMcpTransport.Remote,
        val command: String = "",
        val args: String = "",
        val cwd: String = "",
        val environment: List<KeyValueDraft> = emptyList(),
        val url: String = "",
        val headers: List<KeyValueDraft> = emptyList(),
        val enabled: Boolean = true,
        val isSaving: Boolean = false,
        val error: String? = null,
    ) {
        companion object {
            fun create(): McpEditorState = McpEditorState()

            fun edit(entry: OpenCodeMcpConfig): McpEditorState = McpEditorState(
                isEdit = true,
                name = entry.name,
                transport = entry.transport,
                command = entry.command.firstOrNull().orEmpty(),
                args = entry.command.drop(1).joinToString(" "),
                cwd = entry.cwd.orEmpty(),
                environment = entry.environment.entries.map { KeyValueDraft(it.key, it.value) },
                url = entry.url.orEmpty(),
                headers = entry.headers.entries.map { KeyValueDraft(it.key, it.value) },
                enabled = entry.enabled,
            )
        }
    }

    data class AgentEditorState(
        val originalId: String? = null,
        val name: String = "",
        val description: String = "",
        val mode: OpenCodeAgentMode = OpenCodeAgentMode.Primary,
        val modelRef: String = "",
        val systemPrompt: String = "",
        val temperatureText: String = "",
        val permissions: List<OpenCodePermissionRule> = defaultToolPermissions(),
        val setAsDefault: Boolean = false,
        val enabled: Boolean = true,
        val isSaving: Boolean = false,
        val error: String? = null,
    ) {
        companion object {
            fun defaultToolPermissions(): List<OpenCodePermissionRule> = listOf(
                OpenCodePermissionRule("read"),
                OpenCodePermissionRule("edit"),
                OpenCodePermissionRule("write"),
                OpenCodePermissionRule("bash"),
                OpenCodePermissionRule("glob"),
                OpenCodePermissionRule("grep"),
                OpenCodePermissionRule("webfetch"),
                OpenCodePermissionRule("websearch"),
                OpenCodePermissionRule("subagent"),
            )

            fun create(defaultModelRef: String?): AgentEditorState = AgentEditorState(
                modelRef = defaultModelRef.orEmpty(),
            )

            fun edit(agent: OpenCodeAgentConfig): AgentEditorState {
                val existingByAction = agent.permissions.associateBy { it.action }
                val baseActions = defaultToolPermissions().map { it.action }
                val mergedRules = baseActions.map { act ->
                    existingByAction[act] ?: OpenCodePermissionRule(action = act)
                } + agent.permissions.filter { it.action !in baseActions }
                return AgentEditorState(
                    originalId = agent.id,
                    name = agent.name,
                    description = agent.description,
                    mode = agent.mode,
                    modelRef = agent.model.orEmpty(),
                    systemPrompt = agent.system.orEmpty(),
                    temperatureText = agent.temperature?.let { "%.2f".format(it).trimEnd('0').trimEnd('.') }.orEmpty(),
                    permissions = mergedRules,
                    setAsDefault = agent.isDefault,
                    enabled = agent.enabled,
                )
            }
        }
    }

    data class ProviderConnectState(
        val integration: OpenCodeIntegrationInfo,
        val apiKey: String = "",
        val isSubmitting: Boolean = false,
        val isNetworkError: Boolean = false,
        val error: String? = null,
        val connectedModels: List<OpenCodeModel> = emptyList(),
        val validatedLive: Boolean = false,
        val completed: Boolean = false,
    )

    data class CustomProviderDraft(
        val displayName: String = "",
        val providerId: String = "",
        val baseUrl: String = "https://",
        val apiKey: String = "",
        val protocol: CustomProviderProtocol = CustomProviderProtocol.OpenAICompatible,
        val fetchedModels: List<OpenCodeModel> = emptyList(),
        val isFetchingModels: Boolean = false,
        val isSaving: Boolean = false,
        val infoMessage: String? = null,
        val error: String? = null,
    )

    data class SkillEditorState(
        val originalId: String? = null,
        val name: String = "",
        val description: String = "",
        val instructions: String = "",
        val isSaving: Boolean = false,
        val error: String? = null,
    ) {
        companion object {
            fun create(): SkillEditorState = SkillEditorState()
            fun edit(skill: OpenCodeSkillConfig): SkillEditorState = SkillEditorState(
                originalId = skill.id,
                name = skill.name,
                description = skill.description,
                instructions = skill.content,
            )
        }
    }

    sealed interface DeleteTarget {
        data class Mcp(val name: String) : DeleteTarget
        data class Agent(val id: String, val name: String) : DeleteTarget
        data class Provider(val integrationId: String, val name: String) : DeleteTarget
        data class Skill(val id: String, val name: String) : DeleteTarget
    }

    data class State(
        val server: OpenCodeServer,
        val managed: OpenCodeManagedState = OpenCodeManagedState(serverID = server.persistenceID),
        val isLoading: Boolean = false,
        val isMutating: Boolean = false,
        val isRestarting: Boolean = false,
        val loadError: String? = null,
        val actionError: String? = null,
        val statusNotice: String? = null,
        val expandedMcpNames: Set<String> = emptySet(),
        val discoveredToolsByMcp: Map<String, List<OpenCodeMcpTool>> = emptyMap(),
        val discoveringMcpTools: Set<String> = emptySet(),
        val mcpProbeErrors: Map<String, String> = emptyMap(),
        val expandedAgentIds: Set<String> = emptySet(),
        val providerSearchQuery: String = "",
        val expandedProviderIds: Set<String> = emptySet(),
        val fetchedModelsByProvider: Map<String, List<OpenCodeModel>> = emptyMap(),
        val mcpEditor: McpEditorState? = null,
        val agentEditor: AgentEditorState? = null,
        val providerConnect: ProviderConnectState? = null,
        val customProvider: CustomProviderDraft? = null,
        val skillEditor: SkillEditorState? = null,
        val deleteTarget: DeleteTarget? = null,
    ) {
        fun modelsForProvider(providerId: String): List<OpenCodeModel> {
            val fromCatalog = managed.models.filter { it.providerID.equals(providerId, ignoreCase = true) }
            val extra = fetchedModelsByProvider[providerId.lowercase()].orEmpty()
            if (extra.isEmpty()) return fromCatalog
            val byId = LinkedHashMap<String, OpenCodeModel>()
            fromCatalog.forEach { byId[it.modelID] = it }
            extra.forEach { if (it.modelID !in byId) byId[it.modelID] = it }
            return byId.values.toList()
        }
    }

    sealed interface Action {
        data object Task : Action
        data object Disappeared : Action
        data object RefreshTapped : Action
        data class Loaded(val result: Result<OpenCodeManagedState>, val silent: Boolean = false) : Action
        data object DismissBanner : Action
        data object RestartServerTapped : Action
        data class RestartServerFinished(val result: Result<Unit>) : Action

        // MCPs
        data class McpExpandToggled(val name: String) : Action
        data object McpAddTapped : Action
        data class McpEditTapped(val entry: OpenCodeMcpConfig) : Action
        data class McpEditorChanged(val editor: McpEditorState) : Action
        data object McpEditorDismissed : Action
        data object McpSaveSubmitted : Action
        data class McpSaveFinished(val name: String, val result: Result<OpenCodeManagedState>) : Action
        data class McpEnabledToggled(val name: String, val enabled: Boolean) : Action
        data class McpDiscoverToolsTapped(val entry: OpenCodeMcpConfig) : Action
        data class McpToolsDiscovered(val name: String, val result: Result<List<OpenCodeMcpTool>>) : Action
        data class McpDeleteTapped(val name: String) : Action

        // Agents
        data class AgentExpandToggled(val id: String) : Action
        data object AgentCreateTapped : Action
        data class AgentEditTapped(val agent: OpenCodeAgentConfig) : Action
        data class AgentEditorChanged(val editor: AgentEditorState) : Action
        data object AgentEditorDismissed : Action
        data object AgentSaveSubmitted : Action
        data class AgentSaveFinished(val result: Result<OpenCodeManagedState>) : Action
        data class AgentEnabledToggled(val agentId: String, val enabled: Boolean) : Action
        data class AgentSetDefaultTapped(val agentId: String) : Action
        data class AgentDeleteTapped(val agentId: String, val name: String) : Action

        // Providers
        data class ProviderSearchChanged(val query: String) : Action
        data class ProviderExpandToggled(val providerId: String) : Action
        data class ProviderConnectTapped(val integration: OpenCodeIntegrationInfo) : Action
        data class ProviderApiKeyChanged(val apiKey: String) : Action
        data object ProviderConnectDismissed : Action
        data object ProviderConnectSubmitted : Action
        data class ProviderConnectFinished(val providerId: String, val outcome: ProviderAuthCheckResult) : Action
        data class DefaultModelSelected(val providerId: String, val modelId: String) : Action
        data class ProviderDisconnectTapped(val integrationId: String, val name: String) : Action

        // Custom Provider
        data object CustomProviderOpenTapped : Action
        data class CustomProviderChanged(val draft: CustomProviderDraft) : Action
        data object CustomProviderDismissed : Action
        data object CustomProviderFetchModelsTapped : Action
        data class CustomProviderFetchFinished(val outcome: ProviderAuthCheckResult) : Action
        data object CustomProviderSaveSubmitted : Action
        data class CustomProviderSaveFinished(val outcome: CustomProviderSaveResult) : Action

        // Skills
        data object SkillCreateTapped : Action
        data class SkillEditTapped(val skill: OpenCodeSkillConfig) : Action
        data class SkillEditorChanged(val editor: SkillEditorState) : Action
        data object SkillEditorDismissed : Action
        data object SkillSaveSubmitted : Action
        data class SkillImportSubmitted(val fileName: String, val bytes: ByteArray) : Action
        data class SkillDeleteTapped(val skillId: String, val name: String) : Action
        data class SkillOperationFinished(val result: Result<OpenCodeManagedState>, val notice: String, val closeEditor: Boolean = false) : Action

        // Delete confirm
        data object DeleteDismissed : Action
        data object DeleteConfirmed : Action
        data class MutationFinished(val result: Result<OpenCodeManagedState>, val notice: String? = null) : Action
    }

    private enum class CancelKey { Load, Events, Mutate }

    private val configClient by Dependency(OpenCodeConfigClient)
    private val openCodeClient by Dependency(OpenCodeClient)
    private val haptics by Dependency(HapticsClient)

    override fun reduce(state: State, action: Action): Reduced<State, Action> = when (action) {
        Action.Task -> {
            val server = state.server
            val cfg = configClient
            val oc = openCodeClient
            Reduced(
                state.copy(isLoading = state.managed.configFilePath == null && state.managed.integrations.isEmpty(), loadError = null),
                Effect.merge(
                    Effect.run<Action> { send ->
                        send(Action.Loaded(cfg.loadState(server)))
                    }.cancellable(CancelKey.Load, cancelInFlight = true),
                    Effect.run<Action> { send ->
                        oc.events(server)
                            .catch { /* SSE reconnects are owned by Home; silently ignore stream closure here. */ }
                            .collect { event ->
                                when (event) {
                                    OpenCodeServerEvent.ModelsChanged,
                                    OpenCodeServerEvent.AgentsChanged,
                                    OpenCodeServerEvent.SkillsChanged,
                                    OpenCodeServerEvent.CapabilitiesChanged,
                                    -> send(Action.Loaded(cfg.loadState(server), silent = true))
                                    else -> Unit
                                }
                            }
                    }.cancellable(CancelKey.Events, cancelInFlight = true),
                ),
            )
        }

        Action.Disappeared -> Reduced(
            state,
            Effect.cancel(listOf(CancelKey.Load, CancelKey.Events)),
        )

        Action.RefreshTapped -> {
            val server = state.server
            val cfg = configClient
            Reduced(
                state.copy(isLoading = true, loadError = null, actionError = null),
                Effect.run<Action> { send ->
                    send(Action.Loaded(cfg.loadState(server)))
                }.cancellable(CancelKey.Load, cancelInFlight = true),
            )
        }

        is Action.Loaded -> action.result.fold(
            onSuccess = { loaded ->
                val notice = when {
                    loaded.recoveredFromBackup -> "Recovered configuration from backup."
                    else -> state.statusNotice
                }
                Reduced(
                    state.copy(
                        managed = loaded,
                        isLoading = false,
                        loadError = null,
                        statusNotice = notice,
                    ),
                )
            },
            onFailure = { error ->
                if (action.silent) {
                    Reduced(state)
                } else {
                    Reduced(
                        state.copy(
                            isLoading = false,
                            loadError = error.message ?: "Could not load configuration from Redcode.",
                        ),
                    )
                }
            },
        )

        Action.DismissBanner -> Reduced(state.copy(actionError = null, statusNotice = null))

        Action.RestartServerTapped -> {
            val server = state.server
            val cfg = configClient
            Reduced(
                state.copy(isRestarting = true, actionError = null),
                Effect.run<Action> { send ->
                    send(Action.RestartServerFinished(cfg.restartServer(server)))
                },
            )
        }

        is Action.RestartServerFinished -> action.result.fold(
            onSuccess = {
                val server = state.server
                val cfg = configClient
                Reduced(
                    state.copy(
                        isRestarting = false,
                        statusNotice = "Redcode server restarted cleanly.",
                    ),
                    Effect.run<Action> { send ->
                        send(Action.Loaded(cfg.loadState(server)))
                    }.cancellable(CancelKey.Load, cancelInFlight = true),
                )
            },
            onFailure = { err ->
                Reduced(
                    state.copy(
                        isRestarting = false,
                        actionError = err.message ?: "Could not restart Redcode server.",
                    ),
                )
            },
        )

        // --- MCPs ---
        is Action.McpExpandToggled -> {
            val next = if (action.name in state.expandedMcpNames) {
                state.expandedMcpNames - action.name
            } else {
                state.expandedMcpNames + action.name
            }
            Reduced(state.copy(expandedMcpNames = next))
        }

        Action.McpAddTapped -> Reduced(
            state.copy(mcpEditor = McpEditorState.create(), actionError = null),
        )

        is Action.McpEditTapped -> Reduced(
            state.copy(mcpEditor = McpEditorState.edit(action.entry), actionError = null),
        )

        is Action.McpEditorChanged -> Reduced(
            state.copy(mcpEditor = action.editor.copy(error = null)),
        )

        Action.McpEditorDismissed -> if (state.mcpEditor?.isSaving == true) {
            Reduced(state)
        } else {
            Reduced(state.copy(mcpEditor = null))
        }

        Action.McpSaveSubmitted -> {
            val editor = state.mcpEditor ?: return Reduced(state)
            if (editor.isSaving) return Reduced(state)
            val validation = validateMcpEditor(editor)
            if (validation != null) {
                return Reduced(state.copy(mcpEditor = editor.copy(error = validation)))
            }
            val entry = buildMcpConfigFromEditor(editor)
            val server = state.server
            val cfg = configClient
            Reduced(
                state.copy(mcpEditor = editor.copy(isSaving = true, error = null)),
                Effect.run<Action> { send ->
                    send(Action.McpSaveFinished(entry.name, cfg.saveMcpServer(server, entry, editor.isEdit)))
                }.cancellable(CancelKey.Mutate, cancelInFlight = false),
            )
        }

        is Action.McpSaveFinished -> action.result.fold(
            onSuccess = { loaded ->
                val savedEntry = loaded.mcpServers.firstOrNull { it.name == action.name }
                val discoverEffect = if (savedEntry != null && savedEntry.transport == OpenCodeMcpTransport.Remote && savedEntry.enabled) {
                    Effect.send(Action.McpDiscoverToolsTapped(savedEntry))
                } else {
                    Effect.none()
                }
                Reduced(
                    state.copy(
                        managed = loaded,
                        mcpEditor = null,
                        statusNotice = "Saved MCP server \"${action.name}\".",
                        expandedMcpNames = state.expandedMcpNames + action.name,
                    ),
                    Effect.merge(
                        Effect.run { haptics.play(Haptic.confirm) },
                        discoverEffect,
                    ),
                )
            },
            onFailure = { error ->
                Reduced(
                    state.copy(
                        mcpEditor = state.mcpEditor?.copy(
                            isSaving = false,
                            error = error.message ?: "Could not save MCP server.",
                        ),
                    ),
                )
            },
        )

        is Action.McpEnabledToggled -> {
            val server = state.server
            val cfg = configClient
            Reduced(
                state.copy(isMutating = true, actionError = null),
                Effect.run<Action> { send ->
                    send(Action.MutationFinished(cfg.setMcpEnabled(server, action.name, action.enabled)))
                },
            )
        }

        is Action.McpDiscoverToolsTapped -> {
            val entry = action.entry
            val server = state.server
            val cfg = configClient
            Reduced(
                state.copy(
                    discoveringMcpTools = state.discoveringMcpTools + entry.name,
                    mcpProbeErrors = state.mcpProbeErrors - entry.name,
                ),
                Effect.run<Action> { send ->
                    send(Action.McpToolsDiscovered(entry.name, cfg.discoverMcpTools(server, entry)))
                },
            )
        }

        is Action.McpToolsDiscovered -> action.result.fold(
            onSuccess = { tools ->
                Reduced(
                    state.copy(
                        discoveringMcpTools = state.discoveringMcpTools - action.name,
                        discoveredToolsByMcp = state.discoveredToolsByMcp + (action.name to tools),
                    ),
                )
            },
            onFailure = { error ->
                Reduced(
                    state.copy(
                        discoveringMcpTools = state.discoveringMcpTools - action.name,
                        mcpProbeErrors = state.mcpProbeErrors + (action.name to (error.message ?: "Verification failed.")),
                    ),
                )
            },
        )

        is Action.McpDeleteTapped -> Reduced(
            state.copy(deleteTarget = DeleteTarget.Mcp(action.name)),
        )

        // --- Agents ---
        is Action.AgentExpandToggled -> {
            val next = if (action.id in state.expandedAgentIds) {
                state.expandedAgentIds - action.id
            } else {
                state.expandedAgentIds + action.id
            }
            Reduced(state.copy(expandedAgentIds = next))
        }

        Action.AgentCreateTapped -> Reduced(
            state.copy(
                agentEditor = AgentEditorState.create(state.managed.defaultModelRef),
                actionError = null,
            ),
        )

        is Action.AgentEditTapped -> Reduced(
            state.copy(agentEditor = AgentEditorState.edit(action.agent), actionError = null),
        )

        is Action.AgentEditorChanged -> Reduced(
            state.copy(agentEditor = action.editor.copy(error = null)),
        )

        Action.AgentEditorDismissed -> if (state.agentEditor?.isSaving == true) {
            Reduced(state)
        } else {
            Reduced(state.copy(agentEditor = null))
        }

        Action.AgentSaveSubmitted -> {
            val editor = state.agentEditor ?: return Reduced(state)
            if (editor.isSaving) return Reduced(state)
            val err = validateAgentEditor(editor)
            if (err != null) {
                return Reduced(state.copy(agentEditor = editor.copy(error = err)))
            }
            val parsedTemp = editor.temperatureText.trim().takeIf { it.isNotEmpty() }?.toDoubleOrNull()
            val selectedModelObj = state.managed.models.firstOrNull {
                it.id == editor.modelRef.trim() || it.modelID == editor.modelRef.trim()
            }
            val modelSupportsTemp = selectedModelObj?.supportsTemperature ?: true
            val slug = editor.originalId ?: editor.name.trim().lowercase()
                .replace(Regex("[^a-z0-9_-]+"), "-")
                .trim('-')
            val cfgAgent = OpenCodeAgentConfig(
                id = slug,
                name = editor.name.trim(),
                description = editor.description.trim(),
                mode = editor.mode,
                model = editor.modelRef.trim().ifBlank { null },
                system = editor.systemPrompt.trim().ifBlank { null },
                temperature = if (modelSupportsTemp) parsedTemp else null,
                enabled = editor.enabled,
                permissions = editor.permissions,
                isDefault = editor.setAsDefault && editor.mode == OpenCodeAgentMode.Primary,
            )
            val server = state.server
            val cfg = configClient
            Reduced(
                state.copy(agentEditor = editor.copy(isSaving = true, error = null)),
                Effect.run<Action> { send ->
                    send(Action.AgentSaveFinished(cfg.saveAgent(server, cfgAgent, editor.originalId, editor.setAsDefault)))
                },
            )
        }

        is Action.AgentSaveFinished -> action.result.fold(
            onSuccess = { loaded ->
                Reduced(
                    state.copy(
                        managed = loaded,
                        agentEditor = null,
                        statusNotice = "Saved agent configuration.",
                    ),
                    Effect.run { haptics.play(Haptic.confirm) },
                )
            },
            onFailure = { error ->
                Reduced(
                    state.copy(
                        agentEditor = state.agentEditor?.copy(
                            isSaving = false,
                            error = error.message ?: "Could not save agent.",
                        ),
                    ),
                )
            },
        )

        is Action.AgentEnabledToggled -> {
            val server = state.server
            val cfg = configClient
            Reduced(
                state.copy(isMutating = true, actionError = null),
                Effect.run<Action> { send ->
                    send(Action.MutationFinished(cfg.setAgentEnabled(server, action.agentId, action.enabled)))
                },
            )
        }

        is Action.AgentSetDefaultTapped -> {
            val server = state.server
            val cfg = configClient
            Reduced(
                state.copy(isMutating = true, actionError = null),
                Effect.run<Action> { send ->
                    send(Action.MutationFinished(cfg.setDefaultAgent(server, action.agentId), "Default primary agent updated."))
                },
            )
        }

        is Action.AgentDeleteTapped -> Reduced(
            state.copy(deleteTarget = DeleteTarget.Agent(action.agentId, action.name)),
        )

        // --- Providers ---
        is Action.ProviderSearchChanged -> Reduced(state.copy(providerSearchQuery = action.query))

        is Action.ProviderExpandToggled -> {
            val next = if (action.providerId in state.expandedProviderIds) {
                state.expandedProviderIds - action.providerId
            } else {
                state.expandedProviderIds + action.providerId
            }
            Reduced(state.copy(expandedProviderIds = next))
        }

        is Action.ProviderConnectTapped -> Reduced(
            state.copy(
                providerConnect = ProviderConnectState(integration = action.integration),
                actionError = null,
            ),
        )

        is Action.ProviderApiKeyChanged -> Reduced(
            state.copy(
                providerConnect = state.providerConnect?.copy(
                    apiKey = action.apiKey,
                    error = null,
                    isNetworkError = false,
                ),
            ),
        )

        Action.ProviderConnectDismissed -> if (state.providerConnect?.isSubmitting == true) {
            Reduced(state)
        } else {
            Reduced(state.copy(providerConnect = null))
        }

        Action.ProviderConnectSubmitted -> {
            val connect = state.providerConnect ?: return Reduced(state)
            if (connect.isSubmitting) return Reduced(state)
            val key = connect.apiKey.trim()
            if (key.isEmpty()) {
                return Reduced(state.copy(providerConnect = connect.copy(error = "Enter an API key.")))
            }
            val server = state.server
            val cfg = configClient
            val providerId = connect.integration.id
            Reduced(
                state.copy(providerConnect = connect.copy(isSubmitting = true, error = null, isNetworkError = false)),
                Effect.run<Action> { send ->
                    send(Action.ProviderConnectFinished(providerId, cfg.authenticateProviderAndFetchModels(server, providerId, key)))
                },
            )
        }

        is Action.ProviderConnectFinished -> when (val outcome = action.outcome) {
            is ProviderAuthCheckResult.InvalidKey -> Reduced(
                state.copy(
                    providerConnect = state.providerConnect?.copy(
                        isSubmitting = false,
                        isNetworkError = false,
                        error = outcome.message,
                    ),
                ),
            )
            is ProviderAuthCheckResult.NetworkFailure -> Reduced(
                state.copy(
                    providerConnect = state.providerConnect?.copy(
                        isSubmitting = false,
                        isNetworkError = true,
                        error = outcome.message,
                    ),
                ),
            )
            is ProviderAuthCheckResult.Verified -> {
                val server = state.server
                val cfg = configClient
                val updatedMap = if (outcome.models.isNotEmpty()) {
                    state.fetchedModelsByProvider + (action.providerId.lowercase() to outcome.models)
                } else {
                    state.fetchedModelsByProvider
                }
                Reduced(
                    state.copy(
                        providerConnect = state.providerConnect?.copy(
                            isSubmitting = false,
                            error = null,
                            isNetworkError = false,
                            connectedModels = outcome.models,
                            validatedLive = outcome.validatedLive,
                            completed = true,
                        ),
                        fetchedModelsByProvider = updatedMap,
                        expandedProviderIds = state.expandedProviderIds + action.providerId,
                        statusNotice = "Provider connected (${outcome.models.size} models available).",
                    ),
                    Effect.merge(
                        Effect.run { haptics.play(Haptic.confirm) },
                        Effect.run<Action> { send -> send(Action.Loaded(cfg.loadState(server), silent = true)) },
                    ),
                )
            }
        }

        is Action.DefaultModelSelected -> {
            val server = state.server
            val cfg = configClient
            Reduced(
                state.copy(isMutating = true, actionError = null),
                Effect.run<Action> { send ->
                    send(
                        Action.MutationFinished(
                            cfg.setDefaultModel(server, action.providerId, action.modelId),
                            "Default model updated.",
                        ),
                    )
                },
            )
        }

        is Action.ProviderDisconnectTapped -> Reduced(
            state.copy(deleteTarget = DeleteTarget.Provider(action.integrationId, action.name)),
        )

        // --- Custom Provider ---
        Action.CustomProviderOpenTapped -> Reduced(
            state.copy(customProvider = CustomProviderDraft(), actionError = null),
        )

        is Action.CustomProviderChanged -> Reduced(
            state.copy(customProvider = action.draft.copy(error = null)),
        )

        Action.CustomProviderDismissed -> if (state.customProvider?.isSaving == true || state.customProvider?.isFetchingModels == true) {
            Reduced(state)
        } else {
            Reduced(state.copy(customProvider = null))
        }

        Action.CustomProviderFetchModelsTapped -> {
            val draft = state.customProvider ?: return Reduced(state)
            if (draft.isFetchingModels || draft.isSaving) return Reduced(state)
            val cfg = configClient
            val id = draft.providerId.ifBlank { draft.displayName }.trim().ifEmpty { "custom-provider" }
            Reduced(
                state.copy(customProvider = draft.copy(isFetchingModels = true, error = null, infoMessage = null)),
                Effect.run<Action> { send ->
                    send(Action.CustomProviderFetchFinished(cfg.fetchCustomProviderModels(id, draft.baseUrl, draft.apiKey, draft.protocol)))
                },
            )
        }

        is Action.CustomProviderFetchFinished -> {
            val draft = state.customProvider ?: return Reduced(state)
            when (val outcome = action.outcome) {
                is ProviderAuthCheckResult.InvalidKey -> Reduced(
                    state.copy(customProvider = draft.copy(isFetchingModels = false, error = outcome.message)),
                )
                is ProviderAuthCheckResult.NetworkFailure -> Reduced(
                    state.copy(customProvider = draft.copy(isFetchingModels = false, error = outcome.message)),
                )
                is ProviderAuthCheckResult.Verified -> Reduced(
                    state.copy(
                        customProvider = draft.copy(
                            isFetchingModels = false,
                            fetchedModels = outcome.models,
                            infoMessage = if (outcome.models.isEmpty()) {
                                "Endpoint reachable, no /models returned yet — you can still save."
                            } else {
                                "Fetched ${outcome.models.size} latest model(s)."
                            },
                            error = null,
                        ),
                    ),
                )
            }
        }

        Action.CustomProviderSaveSubmitted -> {
            val draft = state.customProvider ?: return Reduced(state)
            if (draft.isSaving || draft.isFetchingModels) return Reduced(state)
            val cfg = configClient
            val server = state.server
            Reduced(
                state.copy(customProvider = draft.copy(isSaving = true, error = null)),
                Effect.run<Action> { send ->
                    send(
                        Action.CustomProviderSaveFinished(
                            cfg.saveCustomProvider(
                                server = server,
                                providerId = draft.providerId,
                                displayName = draft.displayName,
                                baseUrl = draft.baseUrl,
                                apiKey = draft.apiKey,
                                protocol = draft.protocol,
                                models = draft.fetchedModels,
                            ),
                        ),
                    )
                },
            )
        }

        is Action.CustomProviderSaveFinished -> when (val outcome = action.outcome) {
            is CustomProviderSaveResult.Failed -> Reduced(
                state.copy(customProvider = state.customProvider?.copy(isSaving = false, error = outcome.message)),
            )
            is CustomProviderSaveResult.Saved -> {
                val pId = (state.customProvider?.providerId?.ifBlank { state.customProvider.displayName } ?: "")
                    .trim().lowercase()
                val updatedMap = if (outcome.fetchedModels.isNotEmpty() && pId.isNotEmpty()) {
                    state.fetchedModelsByProvider + (pId to outcome.fetchedModels)
                } else {
                    state.fetchedModelsByProvider
                }
                Reduced(
                    state.copy(
                        managed = outcome.state,
                        customProvider = null,
                        fetchedModelsByProvider = updatedMap,
                        statusNotice = "Saved custom provider (${outcome.fetchedModels.size} models).",
                    ),
                    Effect.run { haptics.play(Haptic.confirm) },
                )
            }
        }

        // --- Skills ---
        Action.SkillCreateTapped -> Reduced(
            state.copy(skillEditor = SkillEditorState.create(), actionError = null),
        )

        is Action.SkillEditTapped -> Reduced(
            state.copy(skillEditor = SkillEditorState.edit(action.skill), actionError = null),
        )

        is Action.SkillEditorChanged -> Reduced(
            state.copy(skillEditor = action.editor.copy(error = null)),
        )

        Action.SkillEditorDismissed -> if (state.skillEditor?.isSaving == true) {
            Reduced(state)
        } else {
            Reduced(state.copy(skillEditor = null))
        }

        Action.SkillSaveSubmitted -> {
            val ed = state.skillEditor ?: return Reduced(state)
            if (ed.isSaving) return Reduced(state)
            if (ed.name.trim().isEmpty()) {
                return Reduced(state.copy(skillEditor = ed.copy(error = "Enter a skill name.")))
            }
            if (ed.instructions.trim().isEmpty()) {
                return Reduced(state.copy(skillEditor = ed.copy(error = "Enter Markdown instructions.")))
            }
            val server = state.server
            val cfg = configClient
            Reduced(
                state.copy(skillEditor = ed.copy(isSaving = true, error = null)),
                Effect.run<Action> { send ->
                    send(
                        Action.SkillOperationFinished(
                            result = cfg.saveCustomSkill(server, ed.originalId, ed.name, ed.description, ed.instructions),
                            notice = "Saved skill \"${ed.name.trim()}\" to Redcode.",
                            closeEditor = true,
                        ),
                    )
                },
            )
        }

        is Action.SkillImportSubmitted -> {
            val server = state.server
            val cfg = configClient
            Reduced(
                state.copy(isMutating = true, actionError = null),
                Effect.run<Action> { send ->
                    send(
                        Action.SkillOperationFinished(
                            result = cfg.importSkillArchive(server, action.fileName, action.bytes),
                            notice = "Imported skill from ${action.fileName}.",
                            closeEditor = false,
                        ),
                    )
                },
            )
        }

        is Action.SkillDeleteTapped -> Reduced(
            state.copy(deleteTarget = DeleteTarget.Skill(action.skillId, action.name)),
        )

        is Action.SkillOperationFinished -> action.result.fold(
            onSuccess = { loaded ->
                Reduced(
                    state.copy(
                        managed = loaded,
                        isMutating = false,
                        skillEditor = if (action.closeEditor) null else state.skillEditor,
                        statusNotice = action.notice,
                    ),
                    Effect.run { haptics.play(Haptic.confirm) },
                )
            },
            onFailure = { error ->
                Reduced(
                    state.copy(
                        isMutating = false,
                        skillEditor = if (action.closeEditor) {
                            state.skillEditor?.copy(isSaving = false, error = error.message ?: "Could not save skill.")
                        } else {
                            state.skillEditor
                        },
                        actionError = if (action.closeEditor) null else (error.message ?: "Could not process skill."),
                    ),
                )
            },
        )

        // --- Delete / Disconnect Confirm ---
        Action.DeleteDismissed -> Reduced(state.copy(deleteTarget = null))

        Action.DeleteConfirmed -> {
            val target = state.deleteTarget ?: return Reduced(state)
            val server = state.server
            val cfg = configClient
            Reduced(
                state.copy(deleteTarget = null, isMutating = true, actionError = null),
                when (target) {
                    is DeleteTarget.Mcp -> Effect.run<Action> { send ->
                        send(Action.MutationFinished(cfg.deleteMcpServer(server, target.name), "Removed \"${target.name}\"."))
                    }
                    is DeleteTarget.Agent -> Effect.run<Action> { send ->
                        send(Action.MutationFinished(cfg.deleteAgent(server, target.id), "Removed \"${target.name}\"."))
                    }
                    is DeleteTarget.Provider -> Effect.run<Action> { send ->
                        send(Action.MutationFinished(cfg.disconnectProvider(server, target.integrationId), "Disconnected \"${target.name}\"."))
                    }
                    is DeleteTarget.Skill -> Effect.run<Action> { send ->
                        send(Action.MutationFinished(cfg.deleteSkill(server, target.id), "Deleted skill \"${target.name}\"."))
                    }
                },
            )
        }

        is Action.MutationFinished -> action.result.fold(
            onSuccess = { loaded ->
                Reduced(
                    state.copy(
                        managed = loaded,
                        isMutating = false,
                        statusNotice = action.notice ?: state.statusNotice,
                    ),
                )
            },
            onFailure = { error ->
                Reduced(
                    state.copy(
                        isMutating = false,
                        actionError = error.message ?: "Action could not be completed.",
                    ),
                )
            },
        )
    }

    private fun validateMcpEditor(editor: McpEditorState): String? {
        val name = editor.name.trim()
        if (name.isEmpty()) return "Enter a server name."
        if (!Regex("^[a-zA-Z0-9_-]+$").matches(name)) {
            return "Use only letters, numbers, hyphens, or underscores in the name."
        }
        return when (editor.transport) {
            OpenCodeMcpTransport.Local -> {
                if (editor.command.trim().isEmpty()) "Enter a command to run." else null
            }
            OpenCodeMcpTransport.Remote -> {
                val url = editor.url.trim()
                if (!url.startsWith("https://") && !url.startsWith("http://")) {
                    "Enter a valid http:// or https:// server URL."
                } else {
                    null
                }
            }
        }
    }

    private fun buildMcpConfigFromEditor(editor: McpEditorState): OpenCodeMcpConfig {
        val cleanArgs = editor.args.trim()
            .takeIf { it.isNotEmpty() }
            ?.let(::splitCommandArguments)
            .orEmpty()
        val envMap = editor.environment
            .mapNotNull { kv -> kv.key.trim().takeIf { it.isNotEmpty() }?.let { it to kv.value } }
            .toMap()
        val headerMap = editor.headers
            .mapNotNull { kv -> kv.key.trim().takeIf { it.isNotEmpty() }?.let { it to kv.value } }
            .toMap()

        return OpenCodeMcpConfig(
            name = editor.name.trim(),
            transport = editor.transport,
            command = if (editor.transport == OpenCodeMcpTransport.Local) {
                listOf(editor.command.trim()) + cleanArgs
            } else {
                emptyList()
            },
            cwd = editor.cwd.trim().ifBlank { null },
            environment = if (editor.transport == OpenCodeMcpTransport.Local) envMap else emptyMap(),
            url = if (editor.transport == OpenCodeMcpTransport.Remote) editor.url.trim() else null,
            headers = if (editor.transport == OpenCodeMcpTransport.Remote) headerMap else emptyMap(),
            enabled = editor.enabled,
        )
    }

    private fun splitCommandArguments(raw: String): List<String> {
        val tokens = ArrayList<String>()
        val current = StringBuilder()
        var quote: Char? = null
        for (ch in raw) {
            when {
                quote != null -> if (ch == quote) quote = null else current.append(ch)
                ch == '"' || ch == '\'' -> quote = ch
                ch.isWhitespace() -> if (current.isNotEmpty()) {
                    tokens += current.toString()
                    current.clear()
                }
                else -> current.append(ch)
            }
        }
        if (current.isNotEmpty()) tokens += current.toString()
        return tokens
    }

    private fun validateAgentEditor(editor: AgentEditorState): String? {
        if (editor.name.trim().isEmpty()) return "Enter an agent name."
        val tempStr = editor.temperatureText.trim()
        if (tempStr.isNotEmpty()) {
            val num = tempStr.toDoubleOrNull() ?: return "Enter a valid temperature between 0.0 and 2.0."
            if (num < 0.0 || num > 2.0) return "Temperature must be between 0.0 and 2.0."
        }
        return null
    }
}
