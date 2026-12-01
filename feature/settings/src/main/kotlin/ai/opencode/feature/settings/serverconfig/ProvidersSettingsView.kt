package ai.opencode.feature.settings.serverconfig

import ai.opencode.core.store.collectState
import ai.opencode.core.store.scope
import ai.opencode.core.ui.OpenCodeContentUnavailable
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodePrimaryButton
import ai.opencode.core.ui.OpenCodeRadius
import ai.opencode.core.ui.OpenCodeSecondaryButton
import ai.opencode.core.ui.OpenCodeSurfaces
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.openCodeHairline
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.SettingsDivider
import ai.opencode.feature.settings.SettingsFeature
import ai.opencode.feature.settings.SettingsPageScaffold
import ai.opencode.feature.settings.SettingsStore
import ai.opencode.feature.settings.SettingsTint
import ai.opencode.feature.settings.footerText
import ai.opencode.feature.settings.serverdetails.BrandTile
import ai.opencode.feature.settings.serverdetails.ServerBrand
import ai.opencode.feature.settings.settingsSection
import ai.opencode.server.model.OpenCodeIntegrationInfo
import ai.opencode.server.model.OpenCodeModel
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
fun ProvidersSettingsView(store: SettingsStore) {
    val configStore = remember(store) {
        store.scope(
            state = { it.serverConfig },
            action = { action: ServerConfigFeature.Action -> SettingsFeature.Action.ServerConfig(action) },
        )
    }
    val stateOrNull by configStore.collectState()
    val send = rememberServerConfigSend(store)
    val serverID = stateOrNull?.server?.persistenceID
    val searchFocusRequester = remember { FocusRequester() }
    var addPickerOpen by remember { mutableStateOf(false) }

    LaunchedEffect(configStore, serverID) {
        if (serverID != null) send(ServerConfigFeature.Action.Task)
    }
    DisposableEffect(configStore) {
        onDispose { send(ServerConfigFeature.Action.Disappeared) }
    }

    val defaultModelHeader = stringResource(R.string.settings_providers_default_model_header)
    val connectedHeader = stringResource(R.string.settings_providers_connected_header)
    val availableHeader = stringResource(R.string.settings_providers_available_header)
    val syncedFooter = stateOrNull?.managed?.configFilePath?.let { path ->
        stringResource(R.string.settings_config_synced_with, path)
    }

    SettingsPageScaffold(
        title = stringResource(R.string.settings_providers_title),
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
                contentDescription = stringResource(R.string.settings_providers_add),
                onClick = { addPickerOpen = true },
                style = OpenCodeIconButtonStyle.Standard,
            )
        },
    ) {
        val state = stateOrNull ?: return@SettingsPageScaffold
        item(key = "providers-banners") {
            ServerConfigStatusBanners(state, send)
        }
        item(key = "providers-search") {
            OpenCodeTextField(
                value = state.providerSearchQuery,
                onValueChange = { send(ServerConfigFeature.Action.ProviderSearchChanged(it)) },
                placeholder = stringResource(R.string.settings_providers_search_placeholder),
                leadingIcon = {
                    OpenCodeIcon(SFSymbol.Magnifyingglass, contentDescription = null, size = 18.dp)
                },
                trailingIcon = if (state.providerSearchQuery.isNotEmpty()) {
                    {
                        OpenCodeIconButton(
                            symbol = SFSymbol.XmarkCircleFill,
                            contentDescription = stringResource(R.string.settings_config_clear),
                            onClick = { send(ServerConfigFeature.Action.ProviderSearchChanged("")) },
                            style = OpenCodeIconButtonStyle.Standard,
                        )
                    }
                } else null,
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .focusRequester(searchFocusRequester),
            )
        }

        when {
            state.isLoading && state.managed.integrations.isEmpty() -> item(key = "providers-loading") {
                Box(Modifier.fillMaxWidth().heightIn(min = 200.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            state.loadError != null && state.managed.integrations.isEmpty() -> item(key = "providers-error") {
                OpenCodeContentUnavailable(
                    symbol = SFSymbol.ExclamationmarkTriangle,
                    title = stringResource(R.string.settings_providers_load_failed),
                    description = state.loadError,
                    action = stringResource(R.string.settings_config_retry),
                    onAction = { send(ServerConfigFeature.Action.RefreshTapped) },
                    modifier = Modifier.fillMaxWidth().padding(top = 36.dp),
                )
            }
            else -> {
                val query = state.providerSearchQuery.trim().lowercase()
                val activeProviderIds = state.managed.activeProviders.map { it.id.lowercase() }.toSet()
                val allKeyIntegrations = state.managed.integrations.filter {
                    it.supportsKey || it.isConnected || it.id.lowercase() in activeProviderIds
                }
                val filtered = if (query.isEmpty()) {
                    allKeyIntegrations
                } else {
                    allKeyIntegrations.filter {
                        val display = ServerBrand.displayProviderName(it.id, it.name)
                        display.lowercase().contains(query) || it.id.lowercase().contains(query)
                    }
                }
                val connected = filtered.filter {
                    it.isConnected || it.id.lowercase() in activeProviderIds
                }
                val disconnected = filtered.filter { it !in connected }

                state.managed.defaultModelRef?.let { defaultRef ->
                    settingsSection(
                        key = "default-model-summary",
                        header = defaultModelHeader,
                    ) {
                        val parts = defaultRef.split("/", limit = 2)
                        val pId = parts.firstOrNull().orEmpty()
                        val modelObj = state.managed.models.firstOrNull { it.id == defaultRef }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            BrandTile(
                                brand = ServerBrand.integration(pId, pId),
                                size = 34.dp,
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = modelObj?.name ?: defaultRef,
                                    style = OpenCodeTextStyles.callout.copy(fontWeight = FontWeight.SemiBold),
                                    color = OpenCodeTheme.colors.text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${ServerBrand.displayProviderName(pId, pId)} · $defaultRef",
                                    style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.monospace),
                                    color = OpenCodeTheme.colors.secondaryText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                if (connected.isNotEmpty()) {
                    settingsSection(
                        key = "providers-connected",
                        header = connectedHeader,
                    ) {
                        connected.forEachIndexed { index, integration ->
                            if (index > 0) SettingsDivider(inset = true)
                            ProviderCardRow(
                                integration = integration,
                                isConnected = true,
                                models = state.modelsForProvider(integration.id),
                                defaultModelRef = state.managed.defaultModelRef,
                                expanded = integration.id in state.expandedProviderIds,
                                send = send,
                            )
                        }
                    }
                }

                if (disconnected.isNotEmpty()) {
                    settingsSection(
                        key = "providers-available",
                        header = availableHeader,
                        footer = syncedFooter?.let { footerText(it) },
                    ) {
                        disconnected.forEachIndexed { index, integration ->
                            if (index > 0) SettingsDivider(inset = true)
                            ProviderCardRow(
                                integration = integration,
                                isConnected = false,
                                models = emptyList(),
                                defaultModelRef = state.managed.defaultModelRef,
                                expanded = false,
                                send = send,
                            )
                        }
                    }
                }
            }
        }
    }

    val state = stateOrNull ?: return
    if (addPickerOpen) {
        ProviderQuickAddPopup(
            integrations = state.managed.integrations.filter { it.supportsKey },
            onSelect = { integration ->
                addPickerOpen = false
                send(ServerConfigFeature.Action.ProviderConnectTapped(integration))
            },
            onDismiss = { addPickerOpen = false },
        )
    }
    state.providerConnect?.let { connect ->
        ProviderConnectPopup(
            connect = connect,
            defaultModelRef = state.managed.defaultModelRef,
            send = send,
        )
    }
    ServerConfigDeleteConfirmDialog(target = state.deleteTarget, send = send)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderCardRow(
    integration: OpenCodeIntegrationInfo,
    isConnected: Boolean,
    models: List<OpenCodeModel>,
    defaultModelRef: String?,
    expanded: Boolean,
    send: (ServerConfigFeature.Action) -> Unit,
) {
    val colors = OpenCodeTheme.colors
    val displayName = ServerBrand.displayProviderName(integration.id, integration.name)
    val brand = ServerBrand.integration(integration.id, displayName)

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    if (isConnected) {
                        send(ServerConfigFeature.Action.ProviderExpandToggled(integration.id))
                    } else if (integration.supportsKey) {
                        send(ServerConfigFeature.Action.ProviderConnectTapped(integration))
                    }
                }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BrandTile(brand = brand, size = 38.dp, muted = !isConnected)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = displayName,
                    style = OpenCodeTextStyles.callout.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ConfigStatusBadge(
                        text = if (isConnected) {
                            stringResource(R.string.settings_providers_status_connected)
                        } else {
                            stringResource(R.string.settings_providers_status_disconnected)
                        },
                        color = if (isConnected) SettingsTint.Green.color() else colors.secondaryText,
                    )
                    if (isConnected && models.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.settings_providers_models_count, models.size),
                            style = OpenCodeTextStyles.caption1,
                            color = colors.secondaryText,
                        )
                    }
                }
            }
            if (isConnected) {
                OpenCodeIcon(
                    symbol = if (expanded) SFSymbol.ChevronUp else SFSymbol.ChevronDown,
                    contentDescription = null,
                    size = 16.dp,
                    tint = colors.tertiaryText,
                )
            } else if (integration.supportsKey) {
                ConfigActionChip(
                    label = stringResource(R.string.settings_providers_connect_button),
                    onClick = { send(ServerConfigFeature.Action.ProviderConnectTapped(integration)) },
                )
            }
        }

        AnimatedVisibility(visible = isConnected && expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 66.dp, end = 16.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (integration.supportsKey) {
                        ConfigActionChip(
                            label = stringResource(R.string.settings_providers_update_key),
                            symbol = SFSymbol.KeyFill,
                            onClick = { send(ServerConfigFeature.Action.ProviderConnectTapped(integration)) },
                        )
                    }
                    if (integration.hasStoredCredential) {
                        ConfigActionChip(
                            label = stringResource(R.string.settings_providers_disconnect),
                            symbol = SFSymbol.Trash,
                            tint = colors.destructive,
                            onClick = {
                                send(ServerConfigFeature.Action.ProviderDisconnectTapped(integration.id, displayName))
                            },
                        )
                    }
                }

                if (models.isEmpty()) {
                    Text(
                        text = stringResource(R.string.settings_providers_no_models_yet),
                        style = OpenCodeTextStyles.caption1,
                        color = colors.secondaryText,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.settings_providers_available_models_label),
                        style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.text,
                    )
                    models.forEach { model ->
                        val isDefault = defaultModelRef == model.id
                        ProviderModelSelectRow(
                            model = model,
                            isDefault = isDefault,
                            onSelectDefault = {
                                send(ServerConfigFeature.Action.DefaultModelSelected(model.providerID, model.key))
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProviderModelSelectRow(
    model: OpenCodeModel,
    isDefault: Boolean,
    onSelectDefault: () -> Unit,
) {
    val colors = OpenCodeTheme.colors
    val shape = RoundedCornerShape(OpenCodeRadius.control)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (isDefault) SettingsTint.Green.color().copy(alpha = 0.12f) else OpenCodeSurfaces.neutralFill)
            .openCodeHairline(shape)
            .clickable(onClick = onSelectDefault)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = model.name,
                style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium),
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val metaParts = buildList {
                add(model.modelID)
                model.contextLimit?.let { limit ->
                    add(if (limit >= 1_000_000) "${limit / 1_000_000}M ctx" else "${limit / 1000}K ctx")
                }
                if ("image" in model.inputs) add("Vision")
            }
            Text(
                text = metaParts.joinToString(" · "),
                style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.monospace),
                color = colors.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (isDefault) {
            OpenCodeIcon(
                symbol = SFSymbol.CheckmarkCircleFill,
                contentDescription = stringResource(R.string.settings_providers_default_badge),
                size = 18.dp,
                tint = SettingsTint.Green.color(),
            )
        } else {
            Text(
                text = stringResource(R.string.settings_providers_set_default),
                style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold),
                color = colors.secondaryText,
            )
        }
    }
}

@Composable
private fun ProviderConnectPopup(
    connect: ServerConfigFeature.ProviderConnectState,
    defaultModelRef: String?,
    send: (ServerConfigFeature.Action) -> Unit,
) {
    val displayName = ServerBrand.displayProviderName(connect.integration.id, connect.integration.name)
    val brand = ServerBrand.integration(connect.integration.id, displayName)
    var showKey by remember { mutableStateOf(false) }

    ConfigAnimatedPopup(
        title = displayName,
        onDismiss = { send(ServerConfigFeature.Action.ProviderConnectDismissed) },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BrandTile(brand = brand, size = 48.dp)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = displayName,
                    style = OpenCodeTextStyles.headline.copy(fontWeight = FontWeight.SemiBold),
                    color = OpenCodeTheme.colors.text,
                )
                Text(
                    text = if (connect.completed) {
                        stringResource(R.string.settings_providers_connected_models_summary, connect.connectedModels.size)
                    } else {
                        stringResource(R.string.settings_providers_enter_key_hint, displayName)
                    },
                    style = OpenCodeTextStyles.footnote,
                    color = if (connect.completed) SettingsTint.Green.color() else OpenCodeTheme.colors.secondaryText,
                )
            }
        }

        OpenCodeTextField(
            value = connect.apiKey,
            onValueChange = { send(ServerConfigFeature.Action.ProviderApiKeyChanged(it)) },
            label = stringResource(R.string.settings_providers_api_key_label),
            placeholder = "sk-...",
            enabled = !connect.isSubmitting,
            singleLine = true,
            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                OpenCodeIconButton(
                    symbol = if (showKey) SFSymbol.EyeSlash else SFSymbol.Eye,
                    contentDescription = stringResource(R.string.settings_config_toggle_visibility),
                    onClick = { showKey = !showKey },
                    style = OpenCodeIconButtonStyle.Standard,
                )
            },
        )

        PopupInlineError(connect.error)

        if (connect.completed && connect.connectedModels.isNotEmpty()) {
            Text(
                text = stringResource(R.string.settings_providers_available_models_label),
                style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.SemiBold),
                color = OpenCodeTheme.colors.text,
            )
            connect.connectedModels.take(12).forEach { model ->
                ProviderModelSelectRow(
                    model = model,
                    isDefault = defaultModelRef == model.id,
                    onSelectDefault = {
                        send(ServerConfigFeature.Action.DefaultModelSelected(model.providerID, model.key))
                    },
                )
            }
            OpenCodePrimaryButton(
                text = stringResource(ai.opencode.core.R.string.common_done),
                onClick = { send(ServerConfigFeature.Action.ProviderConnectDismissed) },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OpenCodeSecondaryButton(
                    text = stringResource(ai.opencode.core.R.string.common_cancel),
                    onClick = { send(ServerConfigFeature.Action.ProviderConnectDismissed) },
                    enabled = !connect.isSubmitting,
                    modifier = Modifier.weight(1f),
                )
                OpenCodePrimaryButton(
                    onClick = { send(ServerConfigFeature.Action.ProviderConnectSubmitted) },
                    enabled = !connect.isSubmitting,
                    modifier = Modifier.weight(1f),
                ) {
                    if (connect.isSubmitting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = androidx.compose.ui.graphics.Color.White,
                        )
                    } else {
                        Text(
                            text = if (connect.isNetworkError) {
                                stringResource(R.string.settings_config_retry)
                            } else {
                                stringResource(R.string.settings_providers_connect_button)
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProviderQuickAddPopup(
    integrations: List<OpenCodeIntegrationInfo>,
    onSelect: (OpenCodeIntegrationInfo) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(integrations, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) integrations else integrations.filter {
            ServerBrand.displayProviderName(it.id, it.name).lowercase().contains(q) ||
                it.id.lowercase().contains(q)
        }
    }

    ConfigAnimatedPopup(
        title = stringResource(R.string.settings_providers_add),
        onDismiss = onDismiss,
    ) {
        OpenCodeTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.settings_providers_search_placeholder),
            leadingIcon = { OpenCodeIcon(SFSymbol.Magnifyingglass, contentDescription = null, size = 18.dp) },
            singleLine = true,
        )
        if (filtered.isEmpty()) {
            Text(
                text = stringResource(R.string.settings_providers_search_empty),
                style = OpenCodeTextStyles.footnote,
                color = OpenCodeTheme.colors.secondaryText,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        } else {
            filtered.take(40).forEach { integration ->
                val displayName = ServerBrand.displayProviderName(integration.id, integration.name)
                val brand = ServerBrand.integration(integration.id, displayName)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(OpenCodeRadius.control))
                        .clickable { onSelect(integration) }
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    BrandTile(brand = brand, size = 34.dp)
                    Text(
                        text = displayName,
                        style = OpenCodeTextStyles.callout.copy(fontWeight = FontWeight.Medium),
                        color = OpenCodeTheme.colors.text,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (integration.isConnected) {
                        ConfigStatusBadge(
                            text = stringResource(R.string.settings_providers_status_connected),
                            color = SettingsTint.Green.color(),
                        )
                    } else {
                        OpenCodeIcon(SFSymbol.ChevronRight, contentDescription = null, size = 14.dp, tint = OpenCodeTheme.colors.tertiaryText)
                    }
                }
            }
        }
    }
}
