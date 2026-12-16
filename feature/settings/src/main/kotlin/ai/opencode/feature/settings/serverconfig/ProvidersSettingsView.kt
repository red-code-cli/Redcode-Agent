package ai.opencode.feature.settings.serverconfig

import ai.opencode.core.store.collectState
import ai.opencode.core.store.scope
import ai.opencode.core.ui.OpenCodeContentUnavailable
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodePrimaryButton
import ai.opencode.core.ui.OpenCodeRadius
import ai.opencode.core.ui.OpenCodeSearchField
import ai.opencode.core.ui.OpenCodeSecondaryButton
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.openCodeHairline
import ai.opencode.feature.settings.R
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
import ai.opencode.server.model.CustomProviderProtocol
import ai.opencode.server.model.OpenCodeIntegrationInfo
import ai.opencode.server.model.OpenCodeModel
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private val FEATURED_PROVIDER_ORDER: List<String> = listOf(
    "opencode",
    "opencode-go",
    "openai",
    "anthropic",
    "google",
    "deepseek",
    "xai",
    "openrouter",
    "groq",
    "mistral",
    "perplexity",
    "togetherai",
    "fireworks-ai",
    "cohere",
    "nvidia",
    "huggingface",
    "amazon-bedrock",
    "azure",
    "google-vertex",
    "cerebras",
    "moonshotai",
    "kimi-for-coding",
    "zhipuai",
    "minimax",
    "alibaba",
    "ollama-cloud",
    "lmstudio",
    "github-copilot",
    "gitlab",
    "vercel",
)

private val FEATURED_RANK: Map<String, Int> = FEATURED_PROVIDER_ORDER
    .mapIndexed { idx, id -> id to idx }
    .toMap()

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
            OpenCodeSearchField(
                value = state.providerSearchQuery,
                onValueChange = { send(ServerConfigFeature.Action.ProviderSearchChanged(it)) },
                placeholder = stringResource(R.string.settings_providers_search_placeholder),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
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
                    description = sanitizeUserError(state.loadError, stringResource(R.string.settings_providers_load_failed)),
                    action = stringResource(R.string.settings_config_retry),
                    onAction = { send(ServerConfigFeature.Action.RefreshTapped) },
                    modifier = Modifier.fillMaxWidth().padding(top = 36.dp),
                )
            }
            else -> {
                val query = state.providerSearchQuery.trim().lowercase()
                val activeProviderIds = state.managed.activeProviders.map { it.id.lowercase() }.toSet()
                val allKeyIntegrations = state.managed.integrations
                    .filter { it.supportsKey || it.isConnected || it.id.lowercase() in activeProviderIds }
                    .sortedWith(
                        compareBy<OpenCodeIntegrationInfo>(
                            { FEATURED_RANK[it.id.lowercase()] ?: Int.MAX_VALUE },
                            { ServerBrand.displayProviderName(it.id, it.name).lowercase() },
                        ),
                    )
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
                    val parts = defaultRef.split("/", limit = 2)
                    val pId = parts.firstOrNull().orEmpty()
                    val matchedIntegration = state.managed.integrations.firstOrNull { it.id.equals(pId, ignoreCase = true) }
                    val providerDisplay = ServerBrand.displayProviderName(pId, matchedIntegration?.name ?: pId)
                    val modelDisplay = displayModelName(defaultRef, state.managed.models) ?: providerDisplay
                    settingsSection(
                        key = "default-model-summary",
                        header = defaultModelHeader,
                    ) {
                        SettingsRowFrame {
                            ProviderLogoTile(
                                providerID = pId,
                                displayName = providerDisplay,
                                size = 36.dp,
                            )
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = modelDisplay,
                                    style = SettingsText.title,
                                    color = OpenCodeTheme.colors.text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                ConfigStatusBadge(
                                    text = "$providerDisplay · ${stringResource(R.string.settings_agents_status_active)}",
                                    color = SettingsTint.Green.color(),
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
                } else if (filtered.isEmpty()) {
                    item(key = "providers-empty") {
                        OpenCodeContentUnavailable(
                            symbol = SFSymbol.Magnifyingglass,
                            title = stringResource(R.string.settings_providers_search_empty),
                            modifier = Modifier.fillMaxWidth().padding(top = 36.dp),
                        )
                    }
                }
            }
        }
    }

    val state = stateOrNull ?: return
    if (addPickerOpen) {
        val sortedForPicker = remember(state.managed.integrations) {
            state.managed.integrations
                .filter { it.supportsKey }
                .sortedWith(
                    compareBy<OpenCodeIntegrationInfo>(
                        { FEATURED_RANK[it.id.lowercase()] ?: Int.MAX_VALUE },
                        { ServerBrand.displayProviderName(it.id, it.name).lowercase() },
                    ),
                )
        }
        ProviderQuickAddPopup(
            integrations = sortedForPicker,
            onSelect = { integration ->
                addPickerOpen = false
                send(ServerConfigFeature.Action.ProviderConnectTapped(integration))
            },
            onCustomProvider = {
                addPickerOpen = false
                send(ServerConfigFeature.Action.CustomProviderOpenTapped)
            },
            onDismiss = { addPickerOpen = false },
        )
    }
    state.customProvider?.let { customDraft ->
        CustomProviderPopup(
            draft = customDraft,
            send = send,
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

    Column(modifier = Modifier.fillMaxWidth()) {
        SettingsRowFrame(
            onClick = {
                if (isConnected) {
                    send(ServerConfigFeature.Action.ProviderExpandToggled(integration.id))
                } else if (integration.supportsKey) {
                    send(ServerConfigFeature.Action.ProviderConnectTapped(integration))
                }
            },
        ) {
            ProviderLogoTile(
                providerID = integration.id,
                displayName = displayName,
                size = 36.dp,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = displayName,
                    style = SettingsText.title,
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                            style = SettingsText.summary,
                            color = colors.tertiaryText,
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

        ConfigExpandableContent(visible = isConnected && expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 68.dp, end = 16.dp, bottom = 14.dp),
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
                        style = SettingsText.summary,
                        color = colors.secondaryText,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.settings_providers_available_models_label),
                        style = SettingsText.summary.copy(fontWeight = FontWeight.Medium),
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
            .background(if (isDefault) SettingsTint.Green.color().copy(alpha = 0.1f) else colors.inlineCodeFill)
            .openCodeHairline(shape)
            .clickable(onClick = onSelectDefault)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = model.name,
                style = SettingsText.title,
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val metaParts = buildList {
                model.contextLimit?.let { limit ->
                    add(if (limit >= 1_000_000) "${limit / 1_000_000}M context" else "${limit / 1000}K context")
                }
                if ("image" in model.inputs) add("Vision")
                if (isDefault) add(stringResource(R.string.settings_providers_default_badge))
            }
            if (metaParts.isNotEmpty()) {
                Text(
                    text = metaParts.joinToString(" · "),
                    style = SettingsText.summary,
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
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
                style = SettingsText.summary.copy(fontWeight = FontWeight.Medium),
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
            ProviderLogoTile(
                providerID = connect.integration.id,
                displayName = displayName,
                size = 44.dp,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = displayName,
                    style = SettingsText.title,
                    color = OpenCodeTheme.colors.text,
                )
                Text(
                    text = if (connect.completed) {
                        stringResource(R.string.settings_providers_connected_models_summary, connect.connectedModels.size)
                    } else {
                        stringResource(R.string.settings_providers_enter_key_hint, displayName)
                    },
                    style = SettingsText.summary,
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
                style = SettingsText.summary.copy(fontWeight = FontWeight.Medium),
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
                            color = Color.White,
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
    onCustomProvider: () -> Unit,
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
        val colors = OpenCodeTheme.colors
        val customShape = RoundedCornerShape(OpenCodeRadius.control)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(customShape)
                .background(colors.inlineCodeFill)
                .openCodeHairline(customShape)
                .clickable(onClick = onCustomProvider)
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .background(SettingsTint.Blue.color().copy(alpha = 0.14f), RoundedCornerShape(OpenCodeRadius.control)),
                contentAlignment = Alignment.Center,
            ) {
                OpenCodeIcon(SFSymbol.Plus, contentDescription = null, size = 16.dp, tint = SettingsTint.Blue.color())
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.settings_custom_provider_title),
                    style = SettingsText.title,
                    color = colors.text,
                    maxLines = 1,
                )
                Text(
                    text = stringResource(R.string.settings_custom_provider_subtitle),
                    style = SettingsText.summary,
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            OpenCodeIcon(SFSymbol.ChevronRight, contentDescription = null, size = 14.dp, tint = colors.tertiaryText)
        }

        OpenCodeSearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.settings_providers_search_placeholder),
            modifier = Modifier.fillMaxWidth(),
        )
        if (filtered.isEmpty()) {
            Text(
                text = stringResource(R.string.settings_providers_search_empty),
                style = SettingsText.summary,
                color = OpenCodeTheme.colors.secondaryText,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        } else {
            filtered.take(40).forEach { integration ->
                val displayName = ServerBrand.displayProviderName(integration.id, integration.name)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(OpenCodeRadius.control))
                        .clickable { onSelect(integration) }
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ProviderLogoTile(
                        providerID = integration.id,
                        displayName = displayName,
                        size = 34.dp,
                    )
                    Text(
                        text = displayName,
                        style = SettingsText.title,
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

@Composable
internal fun CustomProviderPopup(
    draft: ServerConfigFeature.CustomProviderDraft,
    send: (ServerConfigFeature.Action) -> Unit,
) {
    val colors = OpenCodeTheme.colors
    var showKey by remember { mutableStateOf(false) }

    ConfigAnimatedPopup(
        title = stringResource(R.string.settings_custom_provider_title),
        onDismiss = { send(ServerConfigFeature.Action.CustomProviderDismissed) },
    ) {
        OpenCodeTextField(
            value = draft.displayName,
            onValueChange = { send(ServerConfigFeature.Action.CustomProviderChanged(draft.copy(displayName = it))) },
            label = stringResource(R.string.settings_custom_provider_name),
            placeholder = "My OpenAI Proxy",
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OpenCodeTextField(
            value = draft.providerId,
            onValueChange = { send(ServerConfigFeature.Action.CustomProviderChanged(draft.copy(providerId = it))) },
            label = stringResource(R.string.settings_custom_provider_id),
            placeholder = "my-custom-provider",
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.settings_custom_provider_protocol),
                style = SettingsText.summary.copy(fontWeight = FontWeight.Medium),
                color = colors.secondaryText,
            )
            SettingsSegmentedControl(
                options = listOf(CustomProviderProtocol.OpenAICompatible, CustomProviderProtocol.AnthropicCompatible),
                selected = draft.protocol,
                title = { it.label },
                onSelect = { proto ->
                    send(ServerConfigFeature.Action.CustomProviderChanged(draft.copy(protocol = proto)))
                },
            )
        }
        OpenCodeTextField(
            value = draft.baseUrl,
            onValueChange = { send(ServerConfigFeature.Action.CustomProviderChanged(draft.copy(baseUrl = it))) },
            label = stringResource(R.string.settings_custom_provider_url),
            placeholder = "https://api.example.com/v1",
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OpenCodeTextField(
                value = draft.apiKey,
                onValueChange = { send(ServerConfigFeature.Action.CustomProviderChanged(draft.copy(apiKey = it))) },
                label = stringResource(R.string.settings_providers_api_key_label),
                placeholder = "sk-...",
                singleLine = true,
                visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                modifier = Modifier.weight(1f),
            )
            OpenCodeIconButton(
                symbol = if (showKey) SFSymbol.EyeSlash else SFSymbol.Eye,
                contentDescription = stringResource(R.string.settings_config_toggle_visibility),
                onClick = { showKey = !showKey },
                style = OpenCodeIconButtonStyle.Standard,
            )
        }

        OpenCodeSecondaryButton(
            onClick = { send(ServerConfigFeature.Action.CustomProviderFetchModelsTapped) },
            enabled = !draft.isFetchingModels && !draft.isSaving,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (draft.isFetchingModels) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            } else {
                Text(stringResource(R.string.settings_custom_provider_fetch), maxLines = 1)
            }
        }

        draft.infoMessage?.let { msg ->
            Text(
                text = msg,
                style = SettingsText.summary,
                color = SettingsTint.Green.color(),
            )
        }

        if (draft.fetchedModels.isNotEmpty()) {
            Text(
                text = "${draft.fetchedModels.size} models discovered (latest first)",
                style = SettingsText.summary.copy(fontWeight = FontWeight.Medium),
                color = colors.text,
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                draft.fetchedModels.take(8).forEach { m ->
                    Text(
                        text = "• ${m.name}",
                        style = SettingsText.summary,
                        color = colors.secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (draft.fetchedModels.size > 8) {
                    Text(
                        text = "+ ${draft.fetchedModels.size - 8} more models",
                        style = SettingsText.summary,
                        color = colors.tertiaryText,
                    )
                }
            }
        }

        PopupInlineError(draft.error)

        PopupButtonRow(
            primaryLabel = stringResource(R.string.settings_config_save),
            secondaryLabel = stringResource(ai.opencode.core.R.string.common_cancel),
            isBusy = draft.isSaving,
            enabled = !draft.isFetchingModels,
            onPrimary = { send(ServerConfigFeature.Action.CustomProviderSaveSubmitted) },
            onSecondary = { send(ServerConfigFeature.Action.CustomProviderDismissed) },
        )
    }
}
