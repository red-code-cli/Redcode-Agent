package ai.opencode.feature.settings.serverconfig

import ai.opencode.core.ui.OpenCodeContentUnavailable
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodeRadius
import ai.opencode.core.ui.OpenCodeSwitch
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.SettingsDivider
import ai.opencode.feature.settings.SettingsPageScaffold
import ai.opencode.feature.settings.SettingsStore
import ai.opencode.feature.settings.SettingsTint
import ai.opencode.feature.settings.footerText
import ai.opencode.feature.settings.serverdetails.BrandTile
import ai.opencode.feature.settings.serverdetails.ServerBrand
import ai.opencode.feature.settings.settingsSection
import ai.opencode.server.model.OpenCodeMCPServer
import ai.opencode.server.model.OpenCodeMcpConfig
import ai.opencode.server.model.OpenCodeMcpTransport
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.opencode.core.store.collectState
import ai.opencode.core.store.scope

@Composable
fun McpSettingsView(store: SettingsStore) {
    val configStore = androidx.compose.runtime.remember(store) {
        store.scope(
            state = { it.serverConfig },
            action = { action: ServerConfigFeature.Action -> ai.opencode.feature.settings.SettingsFeature.Action.ServerConfig(action) },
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

    val connectedHeader = stringResource(R.string.settings_mcps_connected_header)
    val syncedFooter = stateOrNull?.managed?.configFilePath?.let { path ->
        stringResource(R.string.settings_config_synced_with, path)
    }

    SettingsPageScaffold(
        title = stringResource(R.string.settings_mcps_title),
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
                contentDescription = stringResource(R.string.settings_mcps_add),
                onClick = { send(ServerConfigFeature.Action.McpAddTapped) },
                style = OpenCodeIconButtonStyle.Standard,
            )
        },
    ) {
        val state = stateOrNull ?: return@SettingsPageScaffold
        item(key = "mcp-banners") {
            ServerConfigStatusBanners(state, send)
        }
        when {
            state.isLoading && state.managed.mcpServers.isEmpty() -> item(key = "mcp-loading") {
                Box(Modifier.fillMaxWidth().heightIn(min = 200.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            state.loadError != null && state.managed.mcpServers.isEmpty() -> item(key = "mcp-error") {
                OpenCodeContentUnavailable(
                    symbol = SFSymbol.ExclamationmarkTriangle,
                    title = stringResource(R.string.settings_mcps_load_failed),
                    description = state.loadError,
                    action = stringResource(R.string.settings_config_retry),
                    onAction = { send(ServerConfigFeature.Action.RefreshTapped) },
                    modifier = Modifier.fillMaxWidth().padding(top = 36.dp),
                )
            }
            state.managed.mcpServers.isEmpty() -> item(key = "mcp-empty") {
                OpenCodeContentUnavailable(
                    symbol = SFSymbol.Point3ConnectedTrianglepathDotted,
                    title = stringResource(R.string.settings_mcps_empty_title),
                    description = stringResource(R.string.settings_mcps_empty_desc),
                    action = stringResource(R.string.settings_mcps_add),
                    onAction = { send(ServerConfigFeature.Action.McpAddTapped) },
                    modifier = Modifier.fillMaxWidth().padding(top = 36.dp),
                )
            }
            else -> {
                settingsSection(
                    key = "mcp-list",
                    header = connectedHeader,
                    footer = syncedFooter?.let { footerText(it) },
                ) {
                    state.managed.mcpServers.forEachIndexed { index, entry ->
                        if (index > 0) SettingsDivider(inset = true)
                        McpServerCardRow(
                            entry = entry,
                            expanded = entry.name in state.expandedMcpNames,
                            discoveredTools = state.discoveredToolsByMcp[entry.name] ?: entry.discoveredTools,
                            isDiscoveringTools = entry.name in state.discoveringMcpTools,
                            probeError = state.mcpProbeErrors[entry.name],
                            send = send,
                        )
                    }
                }
            }
        }
    }

    val state = stateOrNull ?: return
    state.mcpEditor?.let { editor ->
        McpEditorPopup(editor = editor, send = send)
    }
    ServerConfigDeleteConfirmDialog(target = state.deleteTarget, send = send)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun McpServerCardRow(
    entry: OpenCodeMcpConfig,
    expanded: Boolean,
    discoveredTools: List<ai.opencode.server.model.OpenCodeMcpTool>,
    isDiscoveringTools: Boolean,
    probeError: String?,
    send: (ServerConfigFeature.Action) -> Unit,
) {
    val colors = OpenCodeTheme.colors
    val brand = ServerBrand.mcp(entry.name)
    val (statusText, statusColor) = when (val st = entry.liveStatus) {
        OpenCodeMCPServer.Status.Connected -> stringResource(R.string.settings_mcp_status_connected) to SettingsTint.Green.color()
        OpenCodeMCPServer.Status.Pending -> stringResource(R.string.settings_mcp_status_pending) to SettingsTint.Orange.color()
        OpenCodeMCPServer.Status.Disabled -> stringResource(R.string.settings_mcp_status_disabled) to colors.secondaryText
        is OpenCodeMCPServer.Status.NeedsAuth -> stringResource(R.string.settings_mcp_status_needs_auth) to SettingsTint.Orange.color()
        is OpenCodeMCPServer.Status.Failed -> stringResource(R.string.settings_mcp_status_failed) to colors.destructive
        is OpenCodeMCPServer.Status.Unknown -> st.raw to colors.secondaryText
        null -> if (entry.enabled) {
            stringResource(R.string.settings_mcp_status_configured) to SettingsTint.Blue.color()
        } else {
            stringResource(R.string.settings_mcp_status_disabled) to colors.secondaryText
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { send(ServerConfigFeature.Action.McpExpandToggled(entry.name)) }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BrandTile(brand = brand, size = 38.dp, muted = !entry.enabled)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = entry.name,
                    style = OpenCodeTextStyles.callout.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ConfigStatusBadge(text = statusText, color = statusColor)
                    Text(
                        text = if (entry.transport == OpenCodeMcpTransport.Remote) {
                            stringResource(R.string.settings_mcp_transport_remote)
                        } else {
                            stringResource(R.string.settings_mcp_transport_local)
                        },
                        style = OpenCodeTextStyles.caption1,
                        color = colors.secondaryText,
                    )
                }
            }
            OpenCodeSwitch(
                checked = entry.enabled,
                onCheckedChange = { on -> send(ServerConfigFeature.Action.McpEnabledToggled(entry.name, on)) },
            )
            OpenCodeIcon(
                symbol = if (expanded) SFSymbol.ChevronUp else SFSymbol.ChevronDown,
                contentDescription = null,
                size = 16.dp,
                tint = colors.tertiaryText,
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 66.dp, end = 16.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (entry.transport == OpenCodeMcpTransport.Local && entry.command.isNotEmpty()) {
                    Text(
                        text = entry.command.joinToString(" "),
                        style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.monospace),
                        color = colors.secondaryText,
                    )
                } else if (!entry.url.isNullOrBlank()) {
                    Text(
                        text = entry.url.orEmpty(),
                        style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.monospace),
                        color = colors.secondaryText,
                    )
                }
                if (entry.environment.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.settings_mcp_env_count, entry.environment.size),
                        style = OpenCodeTextStyles.caption1,
                        color = colors.tertiaryText,
                    )
                }
                if (entry.hasStoredSecrets) {
                    Text(
                        text = stringResource(R.string.settings_mcp_secrets_secured),
                        style = OpenCodeTextStyles.caption1,
                        color = SettingsTint.Green.color(),
                    )
                }
                (entry.liveStatus as? OpenCodeMCPServer.Status.Failed)?.error?.takeIf { it.isNotBlank() }?.let { err ->
                    Text(
                        text = err,
                        style = OpenCodeTextStyles.caption1,
                        color = colors.destructive,
                    )
                }
                probeError?.let { err ->
                    Text(text = err, style = OpenCodeTextStyles.caption1, color = colors.destructive)
                }
                if (discoveredTools.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.settings_mcp_tools_count, discoveredTools.size),
                        style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.text,
                    )
                    discoveredTools.take(8).forEach { tool ->
                        Text(
                            text = "• ${tool.name}",
                            style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.monospace),
                            color = colors.secondaryText,
                        )
                    }
                }
                if (entry.resources.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.settings_mcp_resources_count, entry.resources.size),
                        style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.text,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (entry.transport == OpenCodeMcpTransport.Remote) {
                        ConfigActionChip(
                            label = if (isDiscoveringTools) {
                                stringResource(R.string.settings_mcp_verifying)
                            } else {
                                stringResource(R.string.settings_mcp_verify_tools)
                            },
                            symbol = SFSymbol.ArrowClockwise,
                            onClick = { if (!isDiscoveringTools) send(ServerConfigFeature.Action.McpDiscoverToolsTapped(entry)) },
                        )
                    }
                    ConfigActionChip(
                        label = stringResource(R.string.settings_config_edit),
                        symbol = SFSymbol.Pencil,
                        onClick = { send(ServerConfigFeature.Action.McpEditTapped(entry)) },
                    )
                    if (entry.isFromConfig) {
                        ConfigActionChip(
                            label = stringResource(R.string.settings_config_delete),
                            symbol = SFSymbol.Trash,
                            tint = colors.destructive,
                            onClick = { send(ServerConfigFeature.Action.McpDeleteTapped(entry.name)) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun McpEditorPopup(
    editor: ServerConfigFeature.McpEditorState,
    send: (ServerConfigFeature.Action) -> Unit,
) {
    ConfigAnimatedPopup(
        title = if (editor.isEdit) stringResource(R.string.settings_mcp_edit_title) else stringResource(R.string.settings_mcp_add_title),
        onDismiss = { send(ServerConfigFeature.Action.McpEditorDismissed) },
    ) {
        OpenCodeTextField(
            value = editor.name,
            onValueChange = { send(ServerConfigFeature.Action.McpEditorChanged(editor.copy(name = it))) },
            label = stringResource(R.string.settings_mcp_field_name),
            placeholder = "github",
            enabled = !editor.isEdit && !editor.isSaving,
            singleLine = true,
        )

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.settings_mcp_field_transport),
                style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium),
                color = OpenCodeTheme.colors.secondaryText,
            )
            ConfigSegmentedRow(
                options = listOf(OpenCodeMcpTransport.Local, OpenCodeMcpTransport.Remote),
                selected = editor.transport,
                onSelected = { t ->
                    if (!editor.isSaving) send(ServerConfigFeature.Action.McpEditorChanged(editor.copy(transport = t)))
                },
                labelFor = { t ->
                    if (t == OpenCodeMcpTransport.Local) {
                        stringResource(R.string.settings_mcp_transport_local)
                    } else {
                        stringResource(R.string.settings_mcp_transport_remote)
                    }
                },
            )
        }

        if (editor.transport == OpenCodeMcpTransport.Local) {
            OpenCodeTextField(
                value = editor.command,
                onValueChange = { send(ServerConfigFeature.Action.McpEditorChanged(editor.copy(command = it))) },
                label = stringResource(R.string.settings_mcp_field_command),
                placeholder = "npx",
                enabled = !editor.isSaving,
                singleLine = true,
            )
            OpenCodeTextField(
                value = editor.args,
                onValueChange = { send(ServerConfigFeature.Action.McpEditorChanged(editor.copy(args = it))) },
                label = stringResource(R.string.settings_mcp_field_args),
                placeholder = "-y @modelcontextprotocol/server-filesystem /root",
                enabled = !editor.isSaving,
                singleLine = false,
                maxLines = 3,
            )
            OpenCodeTextField(
                value = editor.cwd,
                onValueChange = { send(ServerConfigFeature.Action.McpEditorChanged(editor.copy(cwd = it))) },
                label = stringResource(R.string.settings_mcp_field_cwd),
                placeholder = "/root",
                enabled = !editor.isSaving,
                singleLine = true,
            )
            KeyValueListEditor(
                title = stringResource(R.string.settings_mcp_field_env),
                keyPlaceholder = "API_KEY",
                valuePlaceholder = "value",
                addLabel = stringResource(R.string.settings_mcp_add_var),
                items = editor.environment,
                maskValues = true,
                onChange = { list ->
                    send(ServerConfigFeature.Action.McpEditorChanged(editor.copy(environment = list)))
                },
            )
        } else {
            OpenCodeTextField(
                value = editor.url,
                onValueChange = { send(ServerConfigFeature.Action.McpEditorChanged(editor.copy(url = it))) },
                label = stringResource(R.string.settings_mcp_field_url),
                placeholder = "https://mcp.example.com/mcp",
                enabled = !editor.isSaving,
                singleLine = true,
            )
            KeyValueListEditor(
                title = stringResource(R.string.settings_mcp_field_auth_headers),
                keyPlaceholder = "Authorization",
                valuePlaceholder = "Bearer ...",
                addLabel = stringResource(R.string.settings_mcp_add_header),
                items = editor.headers,
                maskValues = true,
                onChange = { list ->
                    send(ServerConfigFeature.Action.McpEditorChanged(editor.copy(headers = list)))
                },
            )
        }

        PopupInlineError(editor.error)

        PopupButtonRow(
            primaryLabel = stringResource(R.string.settings_config_save),
            secondaryLabel = stringResource(ai.opencode.core.R.string.common_cancel),
            isBusy = editor.isSaving,
            onPrimary = { send(ServerConfigFeature.Action.McpSaveSubmitted) },
            onSecondary = { send(ServerConfigFeature.Action.McpEditorDismissed) },
        )
    }
}
