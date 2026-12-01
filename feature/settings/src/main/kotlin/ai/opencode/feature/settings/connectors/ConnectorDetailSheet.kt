package ai.opencode.feature.settings.connectors

import ai.opencode.core.ui.ConnectorBrandTile
import ai.opencode.core.ui.OpenCodeButtonRole
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodePrimaryButton
import ai.opencode.core.ui.OpenCodeSecondaryButton
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.SettingsDivider
import ai.opencode.feature.settings.SettingsSection
import ai.opencode.feature.settings.SettingsText
import ai.opencode.feature.settings.SettingsTint
import ai.opencode.server.connectors.ConnectorAuthType
import ai.opencode.server.connectors.ConnectorConnectionStatus
import ai.opencode.server.connectors.ConnectorMcpTransport
import ai.opencode.server.connectors.ConnectorMetadata
import ai.opencode.server.connectors.ConnectorRuntimeRecord
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConnectorDetailSheet(
    connector: ConnectorMetadata,
    status: ConnectorConnectionStatus,
    runtime: ConnectorRuntimeRecord?,
    isBusy: Boolean,
    selectedAuthType: ConnectorAuthType,
    secretInput: String,
    secondarySecretInput: String,
    customClientIdInput: String,
    customEndpointInput: String,
    confirmFinancialWrites: Boolean,
    testResultMessage: String?,
    testResultSuccess: Boolean?,
    onAction: (ConnectorMarketplaceFeature.Action) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var advancedExpanded by rememberSaveable(connector.id) { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = { onAction(ConnectorMarketplaceFeature.Action.DismissSheet) },
        sheetState = sheetState,
        shape = OpenCodeShape.sheetTop,
        containerColor = OpenCodeTheme.colors.groupedCanvas,
        contentColor = OpenCodeTheme.colors.text,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ConnectorBrandTile(
                    connectorId = connector.id,
                    displayName = connector.displayName,
                    brandColorHex = connector.brandColorHex,
                    size = 48.dp,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        connector.displayName,
                        style = OpenCodeTextStyles.title3,
                        color = OpenCodeTheme.colors.strongText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        connector.description,
                        style = OpenCodeTextStyles.footnote,
                        color = OpenCodeTheme.colors.secondaryText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OpenCodeIconButton(
                    symbol = SFSymbol.Xmark,
                    contentDescription = "Close",
                    onClick = { onAction(ConnectorMarketplaceFeature.Action.DismissSheet) },
                    style = OpenCodeIconButtonStyle.Standard,
                )
            }

            if (testResultMessage != null && testResultSuccess == false) {
                Surface(
                    color = OpenCodeTheme.colors.groupedCard,
                    shape = OpenCodeShape.card,
                    border = BorderStroke(1.dp, OpenCodeTheme.colors.destructive.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = testResultMessage,
                        style = OpenCodeTextStyles.footnote,
                        color = OpenCodeTheme.colors.destructive,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            when (status) {
                ConnectorConnectionStatus.Connected -> {
                    ConnectedSimpleSection(
                        accountLabel = runtime?.accountLabel.orEmpty(),
                        isBusy = isBusy,
                        onDisconnect = { onAction(ConnectorMarketplaceFeature.Action.DisconnectTapped(connector.id)) },
                    )
                }
                ConnectorConnectionStatus.ComingSoon, ConnectorConnectionStatus.Unsupported -> {
                    Surface(
                        color = OpenCodeTheme.colors.groupedCard,
                        shape = OpenCodeShape.card,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.connectors_coming_soon),
                            style = SettingsText.title,
                            color = OpenCodeTheme.colors.secondaryText,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                }
                else -> {
                    ConnectSimpleSection(
                        connector = connector,
                        status = status,
                        isBusy = isBusy,
                        selectedAuthType = selectedAuthType,
                        secretInput = secretInput,
                        secondarySecretInput = secondarySecretInput,
                        confirmFinancialWrites = confirmFinancialWrites,
                        hasRetryError = testResultSuccess == false && testResultMessage != null,
                        onAction = onAction,
                    )
                }
            }

            val capabilitySummary = connector.plainCapabilities.ifBlank { connector.description }
            Surface(
                color = OpenCodeTheme.colors.groupedCard,
                shape = OpenCodeShape.card,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        stringResource(R.string.connectors_what_it_can_do),
                        style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold),
                        color = OpenCodeTheme.colors.strongText,
                    )
                    Text(
                        capabilitySummary,
                        style = OpenCodeTextStyles.footnote,
                        color = OpenCodeTheme.colors.secondaryText,
                    )
                }
            }

            // Technical metadata stays collapsed inside "Advanced" (default closed).
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { advancedExpanded = !advancedExpanded }
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.connectors_advanced),
                        style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium),
                        color = OpenCodeTheme.colors.secondaryText,
                    )
                    OpenCodeIcon(
                        symbol = if (advancedExpanded) SFSymbol.ChevronUp else SFSymbol.ChevronDown,
                        contentDescription = null,
                        size = 16.dp,
                        tint = OpenCodeTheme.colors.tertiaryText,
                    )
                }
                AnimatedVisibility(visible = advancedExpanded) {
                    AdvancedTechnicalDetails(
                        connector = connector,
                        onOpenUrl = { url -> onAction(ConnectorMarketplaceFeature.Action.OpenUrlTapped(url)) },
                    )
                }
            }

            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun ConnectedSimpleSection(
    accountLabel: String,
    isBusy: Boolean,
    onDisconnect: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (accountLabel.isNotBlank()) {
            Surface(
                color = OpenCodeTheme.colors.groupedCard,
                shape = OpenCodeShape.card,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        stringResource(R.string.connectors_connected_account),
                        style = OpenCodeTextStyles.caption1,
                        color = OpenCodeTheme.colors.secondaryText,
                    )
                    Text(
                        accountLabel,
                        style = SettingsText.title,
                        color = OpenCodeTheme.colors.strongText,
                    )
                }
            }
        }
        OpenCodeSecondaryButton(
            onClick = onDisconnect,
            enabled = !isBusy,
            role = OpenCodeButtonRole.Destructive,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (isBusy) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
                Text(stringResource(R.string.connectors_disconnect))
            }
        }
    }
}

@Composable
private fun ConnectSimpleSection(
    connector: ConnectorMetadata,
    status: ConnectorConnectionStatus,
    isBusy: Boolean,
    selectedAuthType: ConnectorAuthType,
    secretInput: String,
    secondarySecretInput: String,
    confirmFinancialWrites: Boolean,
    hasRetryError: Boolean,
    onAction: (ConnectorMarketplaceFeature.Action) -> Unit,
) {
    val isOAuth = selectedAuthType == ConnectorAuthType.OAuth21PkceDcr ||
        selectedAuthType == ConnectorAuthType.OAuth2Pkce

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!isOAuth && selectedAuthType != ConnectorAuthType.NoneRequired) {
            OpenCodeTextField(
                value = secretInput,
                onValueChange = { onAction(ConnectorMarketplaceFeature.Action.SecretChanged(it)) },
                label = stringResource(R.string.connectors_api_key_label),
                placeholder = connector.tokenHint.ifBlank { "Paste key or token" },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            if (!connector.secondaryFieldLabel.isNullOrBlank()) {
                OpenCodeTextField(
                    value = secondarySecretInput,
                    onValueChange = { onAction(ConnectorMarketplaceFeature.Action.SecondarySecretChanged(it)) },
                    label = connector.secondaryFieldLabel.orEmpty(),
                    placeholder = connector.secondaryFieldLabel.orEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            }
            if (connector.tokenSetupUrl.isNotBlank()) {
                Text(
                    stringResource(R.string.connectors_where_to_find),
                    style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable {
                        onAction(ConnectorMarketplaceFeature.Action.OpenUrlTapped(connector.tokenSetupUrl))
                    },
                )
            }
        }

        if (connector.requiresFinancialConfirmation) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        onAction(ConnectorMarketplaceFeature.Action.FinancialConfirmationToggled(!confirmFinancialWrites))
                    }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Checkbox(
                    checked = confirmFinancialWrites,
                    onCheckedChange = {
                        onAction(ConnectorMarketplaceFeature.Action.FinancialConfirmationToggled(it))
                    },
                )
                Text(
                    "Confirm write access for this billing/finance tool.",
                    style = OpenCodeTextStyles.caption1,
                    color = OpenCodeTheme.colors.text,
                )
            }
        }

        val buttonText = when {
            hasRetryError -> "Retry"
            status == ConnectorConnectionStatus.NeedsAuth -> stringResource(R.string.connectors_reconnect)
            isOAuth -> stringResource(R.string.connectors_connect)
            else -> stringResource(R.string.connectors_save)
        }

        OpenCodePrimaryButton(
            onClick = {
                if (status == ConnectorConnectionStatus.NeedsAuth && isOAuth) {
                    onAction(ConnectorMarketplaceFeature.Action.ReconnectTapped(connector.id))
                } else {
                    onAction(ConnectorMarketplaceFeature.Action.ConnectSubmitted)
                }
            },
            enabled = !isBusy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (isBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            } else {
                Text(buttonText)
            }
        }
    }
}

@Composable
private fun AdvancedTechnicalDetails(
    connector: ConnectorMetadata,
    onOpenUrl: (String) -> Unit,
) {
    SettingsSection {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DetailLine("Auth", connector.authType.label)
            connector.mcpSpec?.let { spec ->
                DetailLine(
                    "Transport",
                    if (spec.transport == ConnectorMcpTransport.RemoteHttp) "Remote HTTPS MCP" else "Local MCP Bridge",
                )
                if (spec.remoteUrl.isNotBlank()) DetailLine("Endpoint", spec.remoteUrl)
            }
            if (connector.officialWebsite.isNotBlank() || connector.documentationUrl.isNotBlank()) {
                SettingsDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (connector.officialWebsite.isNotBlank()) {
                        Text(
                            "Official Website",
                            style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable { onOpenUrl(connector.officialWebsite) },
                        )
                    }
                    if (connector.documentationUrl.isNotBlank()) {
                        Text(
                            "API Docs",
                            style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable { onOpenUrl(connector.documentationUrl) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            label,
            style = OpenCodeTextStyles.caption1,
            color = OpenCodeTheme.colors.secondaryText,
            modifier = Modifier.padding(end = 12.dp),
        )
        Text(
            value,
            style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
            color = OpenCodeTheme.colors.text,
        )
    }
}
