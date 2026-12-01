package ai.opencode.feature.settings.connectors

import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.collectState
import ai.opencode.core.store.scope
import ai.opencode.core.ui.ConnectorBrandTile
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodeRadius
import ai.opencode.core.ui.OpenCodeSearchField
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.SettingsDivider
import ai.opencode.feature.settings.SettingsFeature
import ai.opencode.feature.settings.SettingsPageScaffold
import ai.opencode.feature.settings.SettingsRowFrame
import ai.opencode.feature.settings.SettingsStore
import ai.opencode.feature.settings.SettingsText
import ai.opencode.feature.settings.SettingsTint
import ai.opencode.feature.settings.settingsSection
import ai.opencode.server.connectors.ConnectorConnectionStatus
import ai.opencode.server.connectors.ConnectorMetadata
import ai.opencode.server.connectors.ConnectorRuntimeRecord
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

typealias ConnectorMarketplaceStore = StoreOf<ConnectorMarketplaceFeature.State?, ConnectorMarketplaceFeature.Action>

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

    val keyboard = LocalSoftwareKeyboardController.current
    val sections = remember(
        state.searchQuery,
        state.selectedCategory,
        state.statusFilter,
        state.marketplace.catalog,
        state.marketplace.runtimeById,
        state.marketplace.busyConnectorId,
        state.marketplace.authInProgressConnectorId,
    ) {
        state.filteredSections()
    }

    SettingsPageScaffold(
        title = stringResource(R.string.connectors_title),
        store = settingsStore,
    ) {
        item(key = "marketplace-controls", contentType = "connector-controls") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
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
                    header = category.title,
                ) {
                    connectors.forEachIndexed { index, connector ->
                        if (index > 0) SettingsDivider()
                        ConnectorRow(
                            connector = connector,
                            status = state.effectiveStatus(connector),
                            runtime = state.marketplace.runtimeById[connector.id],
                            onRowClick = { store.send(ConnectorMarketplaceFeature.Action.ConnectorTapped(connector.id)) },
                            onActionClick = {
                                val st = state.effectiveStatus(connector)
                                if (st == ConnectorConnectionStatus.NeedsAuth) {
                                    store.send(ConnectorMarketplaceFeature.Action.ReconnectTapped(connector.id))
                                } else {
                                    store.send(ConnectorMarketplaceFeature.Action.PlusTapped(connector.id))
                                }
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
        horizontalArrangement = Arrangement.spacedBy(8.dp),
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
            .padding(horizontal = 12.dp, vertical = 6.dp),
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
    onActionClick: () -> Unit,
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
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                connector.displayName,
                style = SettingsText.title,
                color = OpenCodeTheme.colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                connector.description,
                style = SettingsText.summary,
                color = OpenCodeTheme.colors.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        when (status) {
            ConnectorConnectionStatus.Connected -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .background(SettingsTint.Green.color().copy(alpha = 0.12f), RoundedCornerShape(OpenCodeRadius.sm))
                        .border(1.dp, SettingsTint.Green.color().copy(alpha = 0.35f), RoundedCornerShape(OpenCodeRadius.sm))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    OpenCodeIcon(
                        symbol = SFSymbol.CheckmarkCircleFill,
                        contentDescription = stringResource(R.string.connectors_connected),
                        size = 14.dp,
                        tint = SettingsTint.Green.color(),
                    )
                    Text(
                        stringResource(R.string.connectors_connected),
                        style = OpenCodeTextStyles.caption2.copy(fontWeight = FontWeight.Medium),
                        color = SettingsTint.Green.color(),
                        maxLines = 1,
                    )
                }
            }
            ConnectorConnectionStatus.Connecting -> {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            ConnectorConnectionStatus.ComingSoon, ConnectorConnectionStatus.Unsupported -> {
                Text(
                    stringResource(R.string.connectors_coming_soon),
                    style = OpenCodeTextStyles.caption2.copy(fontWeight = FontWeight.Medium),
                    color = OpenCodeTheme.colors.tertiaryText,
                    maxLines = 1,
                    modifier = Modifier
                        .background(OpenCodeTheme.colors.inlineCodeFill, RoundedCornerShape(OpenCodeRadius.sm))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
            ConnectorConnectionStatus.NeedsAuth -> {
                Box(
                    modifier = Modifier
                        .clip(OpenCodeShape.control)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                        .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f), OpenCodeShape.control)
                        .clickable(role = Role.Button, onClick = onActionClick)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Text(
                        stringResource(R.string.connectors_reconnect),
                        style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            else -> {
                Box(
                    modifier = Modifier
                        .clip(OpenCodeShape.control)
                        .background(OpenCodeTheme.colors.inlineCodeFill)
                        .border(1.dp, OpenCodeTheme.colors.border, OpenCodeShape.control)
                        .clickable(role = Role.Button, onClick = onActionClick)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Text(
                        stringResource(R.string.connectors_connect),
                        style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                        color = OpenCodeTheme.colors.text,
                    )
                }
            }
        }
    }
}
