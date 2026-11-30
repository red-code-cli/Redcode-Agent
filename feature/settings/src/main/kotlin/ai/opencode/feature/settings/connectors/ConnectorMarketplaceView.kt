package ai.opencode.feature.settings.connectors

import ai.opencode.core.motion.MotionPhase
import ai.opencode.core.motion.MotionRole
import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.collectState
import ai.opencode.core.store.scope
import ai.opencode.core.ui.ConnectorBrandTile
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodeRadius
import ai.opencode.core.ui.OpenCodeSearchField
import ai.opencode.core.ui.OpenCodeSecondaryButton
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.SettingsDivider
import ai.opencode.feature.settings.SettingsFeature
import ai.opencode.feature.settings.SettingsPageScaffold
import ai.opencode.feature.settings.SettingsRowFrame
import ai.opencode.feature.settings.SettingsSection
import ai.opencode.feature.settings.SettingsStore
import ai.opencode.feature.settings.SettingsText
import ai.opencode.feature.settings.SettingsTint
import ai.opencode.feature.settings.settingsSection
import ai.opencode.server.connectors.ConnectorCategory
import ai.opencode.server.connectors.ConnectorConnectionStatus
import ai.opencode.server.connectors.ConnectorMetadata
import ai.opencode.server.connectors.ConnectorRuntimeRecord
import ai.opencode.server.connectors.ConnectorSupportStatus
import ai.opencode.server.connectors.DiscoveredMcpServer
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.opencode.core.ui.OpenCodeShape

typealias ConnectorMarketplaceStore = StoreOf<ConnectorMarketplaceFeature.State, ConnectorMarketplaceFeature.Action>

@Composable
internal fun ConnectorsPage(settingsStore: SettingsStore) {
    val store: ConnectorMarketplaceStore = remember(settingsStore) {
        settingsStore.scope(
            state = { it.connectors },
            action = { action: ConnectorMarketplaceFeature.Action -> SettingsFeature.Action.Connectors(action) },
        )
    }
    val stateOrNull by store.collectState()
    val state = stateOrNull ?: return

    LaunchedEffect(Unit) {
        store.send(ConnectorMarketplaceFeature.Action.Task)
    }

    val reduceMotion = rememberReduceMotion()
    val keyboard = LocalSoftwareKeyboardController.current
    val sections = remember(
        state.searchQuery,
        state.selectedCategory,
        state.statusFilter,
        state.marketplace.runtimeById,
        state.marketplace.busyConnectorId,
        state.marketplace.authInProgressConnectorId,
    ) {
        state.filteredSections()
    }

    SettingsPageScaffold(
        title = stringResource(R.string.connectors_title),
        store = settingsStore,
        actions = {
            OpenCodeIconButton(
                symbol = SFSymbol.ServerRack,
                contentDescription = stringResource(R.string.connectors_registry_button),
                onClick = { store.send(ConnectorMarketplaceFeature.Action.RegistrySheetToggled(true)) },
                style = OpenCodeIconButtonStyle.Standard,
            )
            if (state.marketplace.isRefreshing) {
                Box(
                    Modifier.size(48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            } else {
                OpenCodeIconButton(
                    symbol = SFSymbol.ArrowClockwise,
                    contentDescription = stringResource(R.string.connectors_refresh),
                    onClick = { store.send(ConnectorMarketplaceFeature.Action.RefreshTapped(queryRegistry = true)) },
                    style = OpenCodeIconButtonStyle.Standard,
                )
            }
        },
    ) {
        item(key = "marketplace-controls", contentType = "connector-controls") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MarketplaceSummaryCard(
                    totalCount = state.marketplace.catalog.size,
                    connectedCount = state.marketplace.connectedCount,
                    configPath = state.marketplace.openCodeConfigPath,
                    backupAvailable = state.marketplace.backupAvailable,
                    onRollback = { store.send(ConnectorMarketplaceFeature.Action.RollbackConfigTapped) },
                )

                OpenCodeSearchField(
                    value = state.searchQuery,
                    onValueChange = { store.send(ConnectorMarketplaceFeature.Action.SearchQueryChanged(it)) },
                    placeholder = stringResource(R.string.connectors_search_placeholder),
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                    trailingIcon = if (state.searchQuery.isNotEmpty()) {
                        {
                            OpenCodeIconButton(
                                symbol = SFSymbol.XmarkCircleFill,
                                contentDescription = "Clear search",
                                onClick = { store.send(ConnectorMarketplaceFeature.Action.SearchQueryChanged("")) },
                                style = OpenCodeIconButtonStyle.Standard,
                            )
                        }
                    } else null,
                )

                StatusFilterStrip(
                    selected = state.statusFilter,
                    connectedCount = state.marketplace.connectedCount,
                    onSelect = { store.send(ConnectorMarketplaceFeature.Action.StatusFilterSelected(it)) },
                )

                CategoryFilterStrip(
                    selected = state.selectedCategory,
                    onSelect = { store.send(ConnectorMarketplaceFeature.Action.CategorySelected(it)) },
                )
            }
        }

        val bannerError = state.marketplace.errorBanner
        val bannerStatus = state.marketplace.statusBanner
        if (bannerError != null || bannerStatus != null) {
            item(key = "marketplace-banner", contentType = "connector-banner") {
                AnimatedVisibility(
                    visible = true,
                    enter = fadeIn(MotionRole.Dialog.animation(MotionPhase.Enter, reduceMotion)) +
                        expandVertically(MotionRole.Layout.animation(MotionPhase.Enter, reduceMotion)),
                    exit = fadeOut(MotionRole.Dialog.animation(MotionPhase.Exit, reduceMotion)) +
                        shrinkVertically(MotionRole.Layout.animation(MotionPhase.Exit, reduceMotion)),
                ) {
                    BannerCard(
                        message = bannerError ?: bannerStatus.orEmpty(),
                        isError = bannerError != null,
                        onDismiss = { store.send(ConnectorMarketplaceFeature.Action.DismissBanner) },
                    )
                }
            }
        }

        if (sections.isEmpty()) {
            settingsSection(key = "marketplace-empty") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OpenCodeIcon(
                        symbol = SFSymbol.Magnifyingglass,
                        contentDescription = null,
                        size = 24.dp,
                        tint = OpenCodeTheme.colors.secondaryText,
                    )
                    Text(
                        stringResource(R.string.connectors_empty_title),
                        style = SettingsText.title,
                        color = OpenCodeTheme.colors.text,
                    )
                    Text(
                        stringResource(R.string.connectors_empty_subtitle),
                        style = SettingsText.summary,
                        color = OpenCodeTheme.colors.secondaryText,
                    )
                }
            }
        } else {
            sections.forEach { (category, connectors) ->
                settingsSection(
                    key = "cat-${category.code}",
                    header = "${category.code}. ${category.title}",
                    description = "${connectors.size} ${if (connectors.size == 1) "connector" else "connectors"}",
                ) {
                    connectors.forEachIndexed { index, connector ->
                        if (index > 0) SettingsDivider()
                        ConnectorRow(
                            connector = connector,
                            status = state.effectiveStatus(connector),
                            runtime = state.marketplace.runtimeById[connector.id],
                            onRowClick = { store.send(ConnectorMarketplaceFeature.Action.ConnectorTapped(connector.id)) },
                            onPlusClick = { store.send(ConnectorMarketplaceFeature.Action.PlusTapped(connector.id)) },
                            onDisconnectClick = {
                                store.send(ConnectorMarketplaceFeature.Action.DisconnectTapped(connector.id))
                            },
                        )
                    }
                }
            }
        }
    }

    val activeConnector = state.activeConnector
    if (activeConnector != null) {
        ConnectorDetailSheet(
            connector = activeConnector,
            status = state.effectiveStatus(activeConnector),
            runtime = state.activeRuntime,
            isBusy = state.marketplace.busyConnectorId == activeConnector.id ||
                state.marketplace.authInProgressConnectorId == activeConnector.id,
            selectedAuthType = state.selectedAuthType ?: activeConnector.authType,
            secretInput = state.secretInput,
            secondarySecretInput = state.secondarySecretInput,
            customClientIdInput = state.customClientIdInput,
            customEndpointInput = state.customEndpointInput,
            confirmFinancialWrites = state.confirmFinancialWrites,
            testResultMessage = state.testResultMessage,
            testResultSuccess = state.testResultSuccess,
            onAction = store::send,
        )
    }

    if (state.showRegistrySheet) {
        RegistryDiscoverySheet(
            servers = state.marketplace.discoveredFromRegistry,
            isRefreshing = state.marketplace.isRefreshing,
            onRefresh = { store.send(ConnectorMarketplaceFeature.Action.RefreshTapped(queryRegistry = true)) },
            onOpenUrl = { url -> store.send(ConnectorMarketplaceFeature.Action.OpenUrlTapped(url)) },
            onDismiss = { store.send(ConnectorMarketplaceFeature.Action.RegistrySheetToggled(false)) },
        )
    }
}

@Composable
private fun MarketplaceSummaryCard(
    totalCount: Int,
    connectedCount: Int,
    configPath: String,
    backupAvailable: Boolean,
    onRollback: () -> Unit,
) {
    Surface(
        color = OpenCodeTheme.colors.groupedCard,
        shape = OpenCodeShape.card,
        border = BorderStroke(1.dp, OpenCodeTheme.colors.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Universal MCP Marketplace",
                        style = OpenCodeTextStyles.headline,
                        color = OpenCodeTheme.colors.strongText,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        "$connectedCount connected • $totalCount platforms across 12 categories",
                        style = OpenCodeTextStyles.footnote,
                        color = OpenCodeTheme.colors.secondaryText,
                    )
                }
                if (backupAvailable) {
                    FilterChipBox(
                        label = stringResource(R.string.connectors_rollback_button),
                        selected = false,
                        onClick = onRollback,
                    )
                }
            }
            if (configPath.isNotBlank()) {
                Text(
                    "OpenCode config: $configPath",
                    style = OpenCodeTextStyles.caption1,
                    color = OpenCodeTheme.colors.tertiaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun BannerCard(
    message: String,
    isError: Boolean,
    onDismiss: () -> Unit,
) {
    val accent = if (isError) SettingsTint.Red.color() else SettingsTint.Green.color()
    Surface(
        color = OpenCodeTheme.colors.groupedCard,
        shape = OpenCodeShape.card,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.5f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OpenCodeIcon(
                symbol = if (isError) SFSymbol.ExclamationmarkTriangleFill else SFSymbol.CheckmarkCircleFill,
                contentDescription = null,
                size = 18.dp,
                tint = accent,
            )
            Text(
                message,
                style = OpenCodeTextStyles.footnote,
                color = OpenCodeTheme.colors.text,
                modifier = Modifier.weight(1f),
            )
            OpenCodeIconButton(
                symbol = SFSymbol.Xmark,
                contentDescription = "Dismiss",
                onClick = onDismiss,
                style = OpenCodeIconButtonStyle.Standard,
            )
        }
    }
}

@Composable
private fun StatusFilterStrip(
    selected: ConnectorStatusFilter,
    connectedCount: Int,
    onSelect: (ConnectorStatusFilter) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ConnectorStatusFilter.entries.forEach { filter ->
            val label = if (filter == ConnectorStatusFilter.Connected && connectedCount > 0) {
                "${filter.label} ($connectedCount)"
            } else {
                filter.label
            }
            FilterChipBox(
                label = label,
                selected = selected == filter,
                onClick = { onSelect(filter) },
            )
        }
    }
}

@Composable
private fun CategoryFilterStrip(
    selected: ConnectorCategory?,
    onSelect: (ConnectorCategory?) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FilterChipBox(
            label = stringResource(R.string.connectors_all_categories),
            selected = selected == null,
            onClick = { onSelect(null) },
        )
        ConnectorCategory.entries.forEach { category ->
            FilterChipBox(
                label = "${category.code}. ${category.title}",
                selected = selected == category,
                onClick = { onSelect(category) },
            )
        }
    }
}

@Composable
private fun FilterChipBox(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val bg = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else OpenCodeTheme.colors.groupedCard
    val border = if (selected) MaterialTheme.colorScheme.primary else OpenCodeTheme.colors.border
    val textColor = if (selected) MaterialTheme.colorScheme.primary else OpenCodeTheme.colors.secondaryText
    Box(
        modifier = Modifier
            .clip(OpenCodeShape.control)
            .background(bg)
            .border(1.dp, border, OpenCodeShape.control)
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = OpenCodeTextStyles.caption1.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium),
            color = textColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun ConnectorRow(
    connector: ConnectorMetadata,
    status: ConnectorConnectionStatus,
    runtime: ConnectorRuntimeRecord?,
    onRowClick: () -> Unit,
    onPlusClick: () -> Unit,
    onDisconnectClick: () -> Unit,
) {
    SettingsRowFrame(onClick = onRowClick) {
        ConnectorBrandTile(
            connectorId = connector.id,
            displayName = connector.displayName,
            brandColorHex = connector.brandColorHex,
            size = 40.dp,
        )

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    connector.displayName,
                    style = SettingsText.title,
                    color = OpenCodeTheme.colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                StatusPill(status)
            }
            Text(
                connector.description,
                style = SettingsText.summary,
                color = OpenCodeTheme.colors.secondaryText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val metaLine = when {
                status == ConnectorConnectionStatus.Error && !runtime?.lastError.isNullOrBlank() ->
                    runtime?.lastError.orEmpty()
                status == ConnectorConnectionStatus.Connected && !runtime?.accountLabel.isNullOrBlank() ->
                    "${runtime?.accountLabel} • ${connector.authType.label}"
                connector.supportStatus != ConnectorSupportStatus.Available && !connector.unsupportedRequirements.isNullOrBlank() ->
                    connector.unsupportedRequirements.orEmpty()
                else ->
                    "${connector.authType.label} • ${connector.supportedTools.size} tools"
            }
            Text(
                metaLine,
                style = OpenCodeTextStyles.caption1,
                color = if (status == ConnectorConnectionStatus.Error) SettingsTint.Red.color() else OpenCodeTheme.colors.tertiaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        when (status) {
            ConnectorConnectionStatus.Connected -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    Box(
                        modifier = Modifier
                            .clip(OpenCodeShape.control)
                            .background(OpenCodeTheme.colors.inlineCodeFill)
                            .border(1.dp, OpenCodeTheme.colors.border, OpenCodeShape.control)
                            .clickable(role = Role.Button, onClick = onRowClick)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Text(
                            stringResource(R.string.connectors_manage),
                            style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                            color = OpenCodeTheme.colors.text,
                        )
                    }
                    OpenCodeIconButton(
                        symbol = SFSymbol.Trash,
                        contentDescription = stringResource(R.string.connectors_disconnect),
                        onClick = onDisconnectClick,
                        style = OpenCodeIconButtonStyle.Standard,
                    )
                }
            }
            ConnectorConnectionStatus.Connecting -> {
                Box(
                    Modifier.size(48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            else -> {
                OpenCodeIconButton(
                    symbol = SFSymbol.Plus,
                    contentDescription = "Configure ${connector.displayName}",
                    onClick = onPlusClick,
                    style = OpenCodeIconButtonStyle.Standard,
                )
            }
        }
    }
}

@Composable
internal fun StatusPill(status: ConnectorConnectionStatus) {
    val color = statusTint(status)
    Text(
        status.label,
        style = OpenCodeTextStyles.caption2.copy(fontWeight = FontWeight.Medium),
        color = color,
        maxLines = 1,
        modifier = Modifier
            .background(color.copy(alpha = 0.12f), RoundedCornerShape(OpenCodeRadius.sm))
            .border(1.dp, color.copy(alpha = 0.35f), RoundedCornerShape(OpenCodeRadius.sm))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
internal fun statusTint(status: ConnectorConnectionStatus): Color = when (status) {
    ConnectorConnectionStatus.Connected -> SettingsTint.Green.color()
    ConnectorConnectionStatus.Connecting -> MaterialTheme.colorScheme.primary
    ConnectorConnectionStatus.Disconnected -> OpenCodeTheme.colors.secondaryText
    ConnectorConnectionStatus.NeedsAuth -> SettingsTint.Orange.color()
    ConnectorConnectionStatus.Error -> SettingsTint.Red.color()
    ConnectorConnectionStatus.Available -> SettingsTint.Blue.color()
    ConnectorConnectionStatus.ComingSoon -> SettingsTint.Orange.color()
    ConnectorConnectionStatus.Unsupported -> SettingsTint.Gray.color()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RegistryDiscoverySheet(
    servers: List<DiscoveredMcpServer>,
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = OpenCodeShape.sheetTop,
        containerColor = OpenCodeTheme.colors.groupedCanvas,
        contentColor = OpenCodeTheme.colors.text,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Official MCP Registry",
                        style = OpenCodeTextStyles.title3,
                        color = OpenCodeTheme.colors.strongText,
                    )
                    Text(
                        "Live metadata from registry.modelcontextprotocol.io",
                        style = OpenCodeTextStyles.footnote,
                        color = OpenCodeTheme.colors.secondaryText,
                    )
                }
                OpenCodeSecondaryButton(
                    text = if (isRefreshing) "Refreshing…" else "Sync",
                    enabled = !isRefreshing,
                    onClick = onRefresh,
                )
            }

            if (servers.isEmpty()) {
                SettingsSection {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            "No registry entries loaded yet",
                            style = SettingsText.title,
                            color = OpenCodeTheme.colors.text,
                        )
                        Text(
                            "Tap Sync to query the official Model Context Protocol registry.",
                            style = SettingsText.summary,
                            color = OpenCodeTheme.colors.secondaryText,
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(380.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(servers, key = { it.registryName }) { server ->
                        Surface(
                            color = OpenCodeTheme.colors.groupedCard,
                            shape = OpenCodeShape.card,
                            border = BorderStroke(1.dp, OpenCodeTheme.colors.border),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    server.title,
                                    style = SettingsText.title,
                                    color = OpenCodeTheme.colors.text,
                                )
                                if (server.description.isNotBlank()) {
                                    Text(
                                        server.description,
                                        style = SettingsText.summary,
                                        color = OpenCodeTheme.colors.secondaryText,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                val targetUrl = server.remoteUrl.ifBlank { server.websiteUrl.ifBlank { server.repositoryUrl } }
                                if (targetUrl.isNotBlank()) {
                                    Text(
                                        targetUrl,
                                        style = OpenCodeTextStyles.caption1,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.clickable { onOpenUrl(targetUrl) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
