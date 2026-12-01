package ai.opencode.feature.settings.serverconfig

import ai.opencode.core.store.collectState
import ai.opencode.core.store.scope
import ai.opencode.core.ui.OpenCodeContentUnavailable
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodeRadius
import ai.opencode.core.ui.OpenCodeSurfaces
import ai.opencode.core.ui.OpenCodeSwitch
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.openCodeHairline
import ai.opencode.core.ui.openCodeTapTarget
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.SettingsBadge
import ai.opencode.feature.settings.SettingsDivider
import ai.opencode.feature.settings.SettingsFeature
import ai.opencode.feature.settings.SettingsPageScaffold
import ai.opencode.feature.settings.SettingsRowFrame
import ai.opencode.feature.settings.SettingsSegmentedControl
import ai.opencode.feature.settings.SettingsStore
import ai.opencode.feature.settings.SettingsText
import ai.opencode.feature.settings.SettingsTint
import ai.opencode.feature.settings.serverdetails.ProviderLogoTile
import ai.opencode.feature.settings.serverdetails.ServerBrand
import ai.opencode.feature.settings.settingsSection
import ai.opencode.server.model.OpenCodeAgentConfig
import ai.opencode.server.model.OpenCodeAgentMode
import ai.opencode.server.model.OpenCodeModel
import ai.opencode.server.model.OpenCodePermissionEffect
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
fun AgentsSettingsView(store: SettingsStore) {
    val configStore = remember(store) {
        store.scope(
            state = { it.serverConfig },
            action = { action: ServerConfigFeature.Action -> SettingsFeature.Action.ServerConfig(action) },
        )
    }
    val stateOrNull by configStore.collectState()
    val send = rememberServerConfigSend(store)
    val serverID = stateOrNull?.server?.persistenceID

    LaunchedEffect(configStore, serverID) {
        if (serverID != null) send(ServerConfigFeature.Action.Task)
    }
    DisposableEffect(configStore) {
        onDispose { send(ServerConfigFeature.Action.Disappeared) }
    }

    val primaryHeader = stringResource(R.string.settings_agents_primary_header)
    val subagentsHeader = stringResource(R.string.settings_agents_subagents_header)

    SettingsPageScaffold(
        title = stringResource(R.string.settings_agents_title),
        store = store,
        actions = {
            OpenCodeIconButton(
                symbol = SFSymbol.ArrowClockwise,
                contentDescription = stringResource(R.string.settings_config_refresh),
                onClick = { send(ServerConfigFeature.Action.RefreshTapped) },
                style = OpenCodeIconButtonStyle.Standard,
            )
            OpenCodeIconButton(
                symbol = SFSymbol.Plus,
                contentDescription = stringResource(R.string.settings_agents_add),
                onClick = { send(ServerConfigFeature.Action.AgentCreateTapped) },
                style = OpenCodeIconButtonStyle.Standard,
            )
        },
    ) {
        val state = stateOrNull ?: return@SettingsPageScaffold
        item(key = "agents-banners") {
            ServerConfigStatusBanners(state, send)
        }
        when {
            state.isLoading && state.managed.agents.isEmpty() -> item(key = "agents-loading") {
                Box(Modifier.fillMaxWidth().heightIn(min = 200.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            state.loadError != null && state.managed.agents.isEmpty() -> item(key = "agents-error") {
                OpenCodeContentUnavailable(
                    symbol = SFSymbol.ExclamationmarkTriangle,
                    title = stringResource(R.string.settings_agents_load_failed),
                    description = sanitizeUserError(state.loadError, stringResource(R.string.settings_agents_load_failed)),
                    action = stringResource(R.string.settings_config_retry),
                    onAction = { send(ServerConfigFeature.Action.RefreshTapped) },
                    modifier = Modifier.fillMaxWidth().padding(top = 36.dp),
                )
            }
            else -> {
                val primary = state.managed.primaryAgents
                val subagents = state.managed.subagents
                if (primary.isNotEmpty()) {
                    settingsSection(
                        key = "agents-primary",
                        header = primaryHeader,
                    ) {
                        primary.forEachIndexed { index, agent ->
                            if (index > 0) SettingsDivider(inset = true)
                            AgentCardRow(
                                agent = agent,
                                models = state.managed.models,
                                expanded = agent.id in state.expandedAgentIds,
                                send = send,
                            )
                        }
                    }
                }
                if (subagents.isNotEmpty()) {
                    settingsSection(
                        key = "agents-subagents",
                        header = subagentsHeader,
                    ) {
                        subagents.forEachIndexed { index, agent ->
                            if (index > 0) SettingsDivider(inset = true)
                            AgentCardRow(
                                agent = agent,
                                models = state.managed.models,
                                expanded = agent.id in state.expandedAgentIds,
                                send = send,
                            )
                        }
                    }
                }
            }
        }
    }

    val state = stateOrNull ?: return
    state.agentEditor?.let { editor ->
        AgentEditorPopup(
            editor = editor,
            models = state.managed.models,
            defaultModelRef = state.managed.defaultModelRef,
            send = send,
        )
    }
    ServerConfigDeleteConfirmDialog(target = state.deleteTarget, send = send)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentCardRow(
    agent: OpenCodeAgentConfig,
    models: List<OpenCodeModel>,
    expanded: Boolean,
    send: (ServerConfigFeature.Action) -> Unit,
) {
    val colors = OpenCodeTheme.colors
    val modelLabel = remember(agent.model, models) { displayModelName(agent.model, models) }
    val statusText = if (agent.enabled) {
        stringResource(R.string.settings_agents_status_active)
    } else {
        stringResource(R.string.settings_mcp_status_disabled)
    }
    val statusColor = if (agent.enabled) SettingsTint.Green.color() else colors.secondaryText

    Column(modifier = Modifier.fillMaxWidth()) {
        SettingsRowFrame(
            onClick = { send(ServerConfigFeature.Action.AgentExpandToggled(agent.id)) },
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .background(colors.inlineCodeFill, RoundedCornerShape(OpenCodeRadius.control))
                    .border(1.dp, colors.border, RoundedCornerShape(OpenCodeRadius.control)),
                contentAlignment = Alignment.Center,
            ) {
                OpenCodeIcon(
                    symbol = if (agent.mode == OpenCodeAgentMode.Primary) SFSymbol.Sparkles else SFSymbol.Person2,
                    contentDescription = null,
                    size = 18.dp,
                    tint = if (agent.isDefault) MaterialTheme.colorScheme.primary else colors.secondaryText,
                )
            }

            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = agent.name,
                        style = SettingsText.title,
                        color = colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (agent.isDefault) {
                        SettingsBadge(stringResource(R.string.settings_agents_default_badge))
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ConfigStatusBadge(text = statusText, color = statusColor)
                    Text(
                        text = modelLabel ?: stringResource(R.string.settings_agents_inherits_default_model),
                        style = SettingsText.summary,
                        color = colors.tertiaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            OpenCodeSwitch(
                checked = agent.enabled,
                onCheckedChange = { on -> send(ServerConfigFeature.Action.AgentEnabledToggled(agent.id, on)) },
            )
            OpenCodeIcon(
                symbol = if (expanded) SFSymbol.ChevronUp else SFSymbol.ChevronDown,
                contentDescription = null,
                size = 16.dp,
                tint = colors.tertiaryText,
            )
        }

        ConfigExpandableContent(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 68.dp, end = 16.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (agent.description.isNotBlank()) {
                    Text(
                        text = agent.description,
                        style = SettingsText.summary,
                        color = colors.secondaryText,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SettingsBadge(
                        if (agent.mode == OpenCodeAgentMode.Primary) {
                            stringResource(R.string.settings_agents_mode_primary)
                        } else {
                            stringResource(R.string.settings_agents_mode_subagent)
                        },
                    )
                    agent.temperature?.let { temp ->
                        SettingsBadge("Temp ${"%.2f".format(temp).trimEnd('0').trimEnd('.')}")
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (agent.mode == OpenCodeAgentMode.Primary && !agent.isDefault && agent.enabled) {
                        ConfigActionChip(
                            label = stringResource(R.string.settings_agents_set_default),
                            symbol = SFSymbol.CheckmarkCircle,
                            tint = SettingsTint.Green.color(),
                            onClick = { send(ServerConfigFeature.Action.AgentSetDefaultTapped(agent.id)) },
                        )
                    }
                    ConfigActionChip(
                        label = stringResource(R.string.settings_config_edit),
                        symbol = SFSymbol.Pencil,
                        onClick = { send(ServerConfigFeature.Action.AgentEditTapped(agent)) },
                    )
                    if (!agent.isBuiltIn) {
                        ConfigActionChip(
                            label = stringResource(R.string.settings_config_delete),
                            symbol = SFSymbol.Trash,
                            tint = colors.destructive,
                            onClick = { send(ServerConfigFeature.Action.AgentDeleteTapped(agent.id, agent.name)) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentEditorPopup(
    editor: ServerConfigFeature.AgentEditorState,
    models: List<OpenCodeModel>,
    defaultModelRef: String?,
    send: (ServerConfigFeature.Action) -> Unit,
) {
    val colors = OpenCodeTheme.colors
    var modelDropdownOpen by remember { mutableStateOf(false) }

    val selectedModel = remember(editor.modelRef, models) {
        models.firstOrNull { it.id == editor.modelRef || it.modelID == editor.modelRef }
    }
    val supportsTemp = selectedModel?.supportsTemperature ?: true
    val primaryLabel = stringResource(R.string.settings_agents_mode_primary)
    val subagentLabel = stringResource(R.string.settings_agents_mode_subagent)
    val selectedDisplayName = selectedModel?.name
        ?: displayModelName(editor.modelRef.takeIf { it.isNotBlank() }, models)
        ?: displayModelName(defaultModelRef, models)?.let { "$it (${stringResource(R.string.settings_agents_default_badge)})" }
        ?: stringResource(R.string.settings_agents_inherits_default_model)

    ConfigAnimatedPopup(
        title = if (editor.originalId != null) {
            stringResource(R.string.settings_agents_edit_title)
        } else {
            stringResource(R.string.settings_agents_create_title)
        },
        onDismiss = { send(ServerConfigFeature.Action.AgentEditorDismissed) },
    ) {
        OpenCodeTextField(
            value = editor.name,
            onValueChange = { send(ServerConfigFeature.Action.AgentEditorChanged(editor.copy(name = it))) },
            label = stringResource(R.string.settings_agents_field_name),
            placeholder = "reviewer",
            enabled = !editor.isSaving,
            singleLine = true,
        )

        OpenCodeTextField(
            value = editor.description,
            onValueChange = { send(ServerConfigFeature.Action.AgentEditorChanged(editor.copy(description = it))) },
            label = stringResource(R.string.settings_agents_field_description),
            placeholder = "Code review and security analysis",
            enabled = !editor.isSaving,
            singleLine = false,
            maxLines = 2,
        )

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.settings_agents_field_mode),
                style = SettingsText.summary.copy(fontWeight = FontWeight.Medium),
                color = colors.secondaryText,
            )
            SettingsSegmentedControl(
                options = listOf(OpenCodeAgentMode.Primary, OpenCodeAgentMode.Subagent),
                selected = editor.mode,
                title = { if (it == OpenCodeAgentMode.Primary) primaryLabel else subagentLabel },
                onSelect = { mode ->
                    if (!editor.isSaving) {
                        send(
                            ServerConfigFeature.Action.AgentEditorChanged(
                                editor.copy(
                                    mode = mode,
                                    setAsDefault = if (mode == OpenCodeAgentMode.Subagent) false else editor.setAsDefault,
                                ),
                            ),
                        )
                    }
                },
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.settings_agents_field_model),
                style = SettingsText.summary.copy(fontWeight = FontWeight.Medium),
                color = colors.secondaryText,
            )
            Box {
                val shape = RoundedCornerShape(OpenCodeRadius.control)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(shape)
                        .background(OpenCodeSurfaces.neutralFill)
                        .openCodeHairline(shape)
                        .clickable(enabled = !editor.isSaving) { modelDropdownOpen = true }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (selectedModel != null) {
                        ProviderLogoTile(
                            providerID = selectedModel.providerID,
                            displayName = ServerBrand.displayProviderName(selectedModel.providerID, selectedModel.providerID),
                            canonical = selectedModel.canonicalProviderID,
                            size = 24.dp,
                        )
                    }
                    Text(
                        text = selectedDisplayName,
                        style = OpenCodeTextStyles.callout,
                        color = colors.text,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    OpenCodeIcon(SFSymbol.ChevronUpChevronDown, contentDescription = null, size = 16.dp, tint = colors.secondaryText)
                }

                DropdownMenu(
                    expanded = modelDropdownOpen,
                    onDismissRequest = { modelDropdownOpen = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.settings_agents_inherits_default_model)) },
                        onClick = {
                            modelDropdownOpen = false
                            send(ServerConfigFeature.Action.AgentEditorChanged(editor.copy(modelRef = "")))
                        },
                    )
                    models.forEach { model ->
                        val providerDisplay = ServerBrand.displayProviderName(model.providerID, model.providerID)
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "${model.name} · $providerDisplay",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            leadingIcon = {
                                ProviderLogoTile(
                                    providerID = model.providerID,
                                    displayName = providerDisplay,
                                    canonical = model.canonicalProviderID,
                                    size = 22.dp,
                                )
                            },
                            onClick = {
                                modelDropdownOpen = false
                                send(ServerConfigFeature.Action.AgentEditorChanged(editor.copy(modelRef = model.id)))
                            },
                        )
                    }
                }
            }
        }

        OpenCodeTextField(
            value = editor.systemPrompt,
            onValueChange = { send(ServerConfigFeature.Action.AgentEditorChanged(editor.copy(systemPrompt = it))) },
            label = stringResource(R.string.settings_agents_field_instructions),
            placeholder = "Focus on clarity, correctness, and safety.",
            enabled = !editor.isSaving,
            singleLine = false,
            minLines = 3,
            maxLines = 6,
        )

        if (supportsTemp) {
            OpenCodeTextField(
                value = editor.temperatureText,
                onValueChange = { send(ServerConfigFeature.Action.AgentEditorChanged(editor.copy(temperatureText = it))) },
                label = stringResource(R.string.settings_agents_field_temperature),
                placeholder = "0.2 (0.0 – 2.0)",
                enabled = !editor.isSaving,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.settings_agents_field_permissions),
                style = SettingsText.summary.copy(fontWeight = FontWeight.Medium),
                color = colors.secondaryText,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                editor.permissions.forEachIndexed { idx, rule ->
                    val (tint, suffix) = when (rule.effect) {
                        OpenCodePermissionEffect.Allow -> SettingsTint.Green.color() to stringResource(R.string.settings_agents_perm_allow)
                        OpenCodePermissionEffect.Ask -> SettingsTint.Orange.color() to stringResource(R.string.settings_agents_perm_ask)
                        OpenCodePermissionEffect.Deny -> colors.destructive to stringResource(R.string.settings_agents_perm_deny)
                    }
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(tint.copy(alpha = 0.14f))
                            .clickable(enabled = !editor.isSaving) {
                                val nextEffect = when (rule.effect) {
                                    OpenCodePermissionEffect.Allow -> OpenCodePermissionEffect.Ask
                                    OpenCodePermissionEffect.Ask -> OpenCodePermissionEffect.Deny
                                    OpenCodePermissionEffect.Deny -> OpenCodePermissionEffect.Allow
                                }
                                val updated = editor.permissions.toMutableList().apply {
                                    set(idx, rule.copy(effect = nextEffect))
                                }
                                send(ServerConfigFeature.Action.AgentEditorChanged(editor.copy(permissions = updated)))
                            }
                            .openCodeTapTarget()
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "${rule.action}: $suffix",
                            style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                            color = tint,
                        )
                    }
                }
            }
        }

        if (editor.mode == OpenCodeAgentMode.Primary) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !editor.isSaving) {
                        send(ServerConfigFeature.Action.AgentEditorChanged(editor.copy(setAsDefault = !editor.setAsDefault)))
                    }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.settings_agents_make_default_toggle),
                    style = SettingsText.title,
                    color = colors.text,
                    modifier = Modifier.weight(1f),
                )
                OpenCodeSwitch(
                    checked = editor.setAsDefault,
                    onCheckedChange = { checked ->
                        if (!editor.isSaving) {
                            send(ServerConfigFeature.Action.AgentEditorChanged(editor.copy(setAsDefault = checked)))
                        }
                    },
                )
            }
        }

        PopupInlineError(editor.error)

        PopupButtonRow(
            primaryLabel = stringResource(R.string.settings_config_save),
            secondaryLabel = stringResource(ai.opencode.core.R.string.common_cancel),
            isBusy = editor.isSaving,
            onPrimary = { send(ServerConfigFeature.Action.AgentSaveSubmitted) },
            onSecondary = { send(ServerConfigFeature.Action.AgentEditorDismissed) },
        )
    }
}
