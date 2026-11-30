package ai.opencode.feature.settings.connectors

import ai.opencode.core.ui.ConnectorBrandTile
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodePrimaryButton
import ai.opencode.core.ui.OpenCodeRadius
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
import ai.opencode.server.connectors.ConnectorSupportStatus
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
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
            verticalArrangement = Arrangement.spacedBy(12.dp),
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
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            connector.displayName,
                            style = OpenCodeTextStyles.title3,
                            color = OpenCodeTheme.colors.strongText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        StatusPill(status)
                    }
                    Text(
                        "${connector.allCategories.joinToString(" • ") { "${it.code}. ${it.title}" }}",
                        style = OpenCodeTextStyles.caption1,
                        color = OpenCodeTheme.colors.secondaryText,
                        maxLines = 1,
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

            Text(
                connector.description,
                style = OpenCodeTextStyles.body,
                color = OpenCodeTheme.colors.text,
            )

            if (testResultMessage != null) {
                val color = when (testResultSuccess) {
                    true -> SettingsTint.Green.color()
                    false -> SettingsTint.Red.color()
                    null -> MaterialTheme.colorScheme.primary
                }
                Surface(
                    color = OpenCodeTheme.colors.groupedCard,
                    shape = OpenCodeShape.card,
                    border = BorderStroke(1.dp, color.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (testResultSuccess == null) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = color)
                        } else {
                            OpenCodeIcon(
                                symbol = if (testResultSuccess) SFSymbol.CheckmarkCircleFill else SFSymbol.ExclamationmarkTriangleFill,
                                contentDescription = null,
                                size = 18.dp,
                                tint = color,
                            )
                        }
                        Text(
                            testResultMessage,
                            style = OpenCodeTextStyles.footnote,
                            color = OpenCodeTheme.colors.text,
                        )
                    }
                }
            }

            if (connector.supportStatus != ConnectorSupportStatus.Available) {
                SettingsSection(header = "Integration Status") {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            connector.supportStatus.label,
                            style = SettingsText.title,
                            color = SettingsTint.Orange.color(),
                        )
                        Text(
                            connector.unsupportedRequirements ?: "This integration is not yet generally available via public MCP.",
                            style = OpenCodeTextStyles.footnote,
                            color = OpenCodeTheme.colors.secondaryText,
                        )
                    }
                }
            } else if (status == ConnectorConnectionStatus.Connected) {
                ConnectedManageSection(
                    connector = connector,
                    runtime = runtime,
                    isBusy = isBusy,
                    onTest = { onAction(ConnectorMarketplaceFeature.Action.TestConnectionTapped(connector.id)) },
                    onReconnect = { onAction(ConnectorMarketplaceFeature.Action.ReconnectTapped(connector.id)) },
                    onDisconnect = { onAction(ConnectorMarketplaceFeature.Action.DisconnectTapped(connector.id)) },
                )
            } else {
                AuthenticationFormSection(
                    connector = connector,
                    isBusy = isBusy,
                    selectedAuthType = selectedAuthType,
                    secretInput = secretInput,
                    secondarySecretInput = secondarySecretInput,
                    customClientIdInput = customClientIdInput,
                    customEndpointInput = customEndpointInput,
                    confirmFinancialWrites = confirmFinancialWrites,
                    onAction = onAction,
                )
            }

            TechnicalDetailsSection(
                connector = connector,
                runtime = runtime,
                onOpenUrl = { url -> onAction(ConnectorMarketplaceFeature.Action.OpenUrlTapped(url)) },
            )

            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun ConnectedManageSection(
    connector: ConnectorMetadata,
    runtime: ConnectorRuntimeRecord?,
    isBusy: Boolean,
    onTest: () -> Unit,
    onReconnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    SettingsSection(header = "Active Connection") {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!runtime?.accountLabel.isNullOrBlank()) {
                DetailLine("Account", runtime?.accountLabel.orEmpty())
            }
            DetailLine("MCP Key", connector.uniqueMcpKey)
            DetailLine("Auth Method", (runtime?.activeAuthType ?: connector.authType).label)
            DetailLine("OpenCode MCP", if (runtime?.installedInOpenCode == true) "Registered in opencode.json" else "Pending sync")
            val tools = runtime?.discoveredTools?.takeIf { it.isNotEmpty() }
                ?: connector.supportedTools.map { it.name }
            if (tools.isNotEmpty()) {
                DetailLine("Verified Tools", tools.joinToString(", "))
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OpenCodeSecondaryButton(
                    text = stringResource(R.string.connectors_test_health),
                    enabled = !isBusy,
                    onClick = onTest,
                    modifier = Modifier.weight(1f),
                )
                OpenCodeSecondaryButton(
                    text = stringResource(R.string.connectors_reconnect),
                    enabled = !isBusy,
                    onClick = onReconnect,
                    modifier = Modifier.weight(1f),
                )
            }
            OpenCodeSecondaryButton(
                text = if (isBusy) "Working…" else stringResource(R.string.connectors_disconnect),
                enabled = !isBusy,
                onClick = onDisconnect,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun AuthenticationFormSection(
    connector: ConnectorMetadata,
    isBusy: Boolean,
    selectedAuthType: ConnectorAuthType,
    secretInput: String,
    secondarySecretInput: String,
    customClientIdInput: String,
    customEndpointInput: String,
    confirmFinancialWrites: Boolean,
    onAction: (ConnectorMarketplaceFeature.Action) -> Unit,
) {
    val isOAuth = selectedAuthType == ConnectorAuthType.OAuth21PkceDcr ||
        selectedAuthType == ConnectorAuthType.OAuth2Pkce

    SettingsSection(header = "Authentication & Verification") {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (connector.supportedAuthTypes.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    connector.supportedAuthTypes.forEach { method ->
                        val selected = method == selectedAuthType
                        Box(
                            modifier = Modifier
                                .clip(OpenCodeShape.control)
                                .background(
                                    if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                    else OpenCodeTheme.colors.inlineCodeFill,
                                )
                                .border(
                                    1.dp,
                                    if (selected) MaterialTheme.colorScheme.primary else OpenCodeTheme.colors.border,
                                    OpenCodeShape.control,
                                )
                                .clickable(role = Role.RadioButton) {
                                    onAction(ConnectorMarketplaceFeature.Action.AuthTypeSelected(method))
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(
                                method.label,
                                style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                                color = if (selected) MaterialTheme.colorScheme.primary else OpenCodeTheme.colors.text,
                            )
                        }
                    }
                }
            }

            val mcp = connector.mcpSpec
            if (mcp != null && mcp.transport == ConnectorMcpTransport.RemoteHttp) {
                OpenCodeTextField(
                    value = customEndpointInput,
                    onValueChange = { onAction(ConnectorMarketplaceFeature.Action.CustomEndpointChanged(it)) },
                    label = "MCP Server Endpoint (HTTPS)",
                    placeholder = mcp.remoteUrl.ifBlank { "https://..." },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            }

            if (isOAuth) {
                val oauthSpec = connector.oauthSpec
                Text(
                    buildString {
                        append("Real OAuth ")
                        append(oauthSpec?.oauthVersion ?: "2.0")
                        append(" with PKCE (S256)")
                        if (oauthSpec?.supportsDcr == true) append(" + Dynamic Client Registration (RFC 7591)")
                        append(". Redirects to Redcode loopback/app callback and verifies live endpoint before registering MCP.")
                    },
                    style = OpenCodeTextStyles.footnote,
                    color = OpenCodeTheme.colors.secondaryText,
                )

                val needsClientId = oauthSpec?.requiresCustomClientId == true || oauthSpec?.supportsDcr != true
                OpenCodeTextField(
                    value = customClientIdInput,
                    onValueChange = { onAction(ConnectorMarketplaceFeature.Action.CustomClientIdChanged(it)) },
                    label = if (needsClientId) "OAuth Client ID" else "OAuth Client ID (Optional override for DCR)",
                    placeholder = "Paste OAuth Client ID",
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )

                val developerConsole = oauthSpec?.developerConsoleUrl?.takeIf { it.isNotBlank() }
                if (developerConsole != null) {
                    Text(
                        "Open Developer Console / Setup Guide",
                        style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable {
                            onAction(ConnectorMarketplaceFeature.Action.OpenUrlTapped(developerConsole))
                        },
                    )
                }
            } else {
                OpenCodeTextField(
                    value = secretInput,
                    onValueChange = { onAction(ConnectorMarketplaceFeature.Action.SecretChanged(it)) },
                    label = selectedAuthType.label,
                    placeholder = connector.tokenHint.ifBlank { "Paste verified credential" },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                if (!connector.secondaryFieldLabel.isNullOrBlank()) {
                    OpenCodeTextField(
                        value = secondarySecretInput,
                        onValueChange = { onAction(ConnectorMarketplaceFeature.Action.SecondarySecretChanged(it)) },
                        label = connector.secondaryFieldLabel.orEmpty(),
                        placeholder = "Required secondary credential / domain",
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                }
                if (connector.tokenSetupUrl.isNotBlank()) {
                    Text(
                        "Create / inspect ${selectedAuthType.label}",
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
                        .clip(OpenCodeShape.control)
                        .background(OpenCodeTheme.colors.inlineCodeFill)
                        .border(1.dp, SettingsTint.Orange.color().copy(alpha = 0.45f), OpenCodeShape.control)
                        .clickable {
                            onAction(ConnectorMarketplaceFeature.Action.FinancialConfirmationToggled(!confirmFinancialWrites))
                        }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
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
                        "Confirm financial/billing write guardrails (mutations require explicit user confirmation; default read-safe).",
                        style = OpenCodeTextStyles.caption1,
                        color = OpenCodeTheme.colors.text,
                    )
                }
            }

            OpenCodePrimaryButton(
                text = when {
                    isBusy -> "Verifying…"
                    isOAuth -> stringResource(R.string.connectors_authorize_oauth)
                    else -> stringResource(R.string.connectors_save_and_verify)
                },
                enabled = !isBusy,
                onClick = { onAction(ConnectorMarketplaceFeature.Action.ConnectSubmitted) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun TechnicalDetailsSection(
    connector: ConnectorMetadata,
    runtime: ConnectorRuntimeRecord?,
    onOpenUrl: (String) -> Unit,
) {
    SettingsSection(header = "Capabilities & Permissions") {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            connector.mcpSpec?.let { spec ->
                DetailLine(
                    "Transport",
                    if (spec.transport == ConnectorMcpTransport.RemoteHttp) "Remote Streamable HTTPS MCP" else "Local Isolated Python MCP Bridge",
                )
                DetailLine("Priority", spec.officialPriority)
                if (spec.remoteUrl.isNotBlank()) DetailLine("Endpoint", spec.remoteUrl)
                if (spec.packageOrRepo.isNotBlank()) DetailLine("Upstream", spec.packageOrRepo)
            }
            if (connector.permissions.isNotEmpty()) {
                DetailLine("Permissions", connector.permissions.joinToString(", "))
            }
            if (connector.supportedTools.isNotEmpty()) {
                SettingsDivider()
                Text(
                    "Available MCP Tools (${connector.supportedTools.size})",
                    style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold),
                    color = OpenCodeTheme.colors.strongText,
                )
                connector.supportedTools.forEach { tool ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                tool.name,
                                style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                                color = OpenCodeTheme.colors.text,
                            )
                            Text(
                                tool.description,
                                style = OpenCodeTextStyles.caption2,
                                color = OpenCodeTheme.colors.secondaryText,
                            )
                        }
                        Text(
                            if (tool.isFinancialWrite) "Confirmed Write" else if (tool.isWriteOperation) "Write" else "Read",
                            style = OpenCodeTextStyles.caption2,
                            color = if (tool.isWriteOperation) SettingsTint.Orange.color() else SettingsTint.Green.color(),
                            modifier = Modifier
                                .background(OpenCodeTheme.colors.inlineCodeFill, RoundedCornerShape(OpenCodeRadius.xs))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
            SettingsDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    "Official Website",
                    style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { onOpenUrl(connector.officialWebsite) },
                )
                Text(
                    "API / MCP Docs",
                    style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { onOpenUrl(connector.documentationUrl) },
                )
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
