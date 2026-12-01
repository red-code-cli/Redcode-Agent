package ai.opencode.feature.settings.serverconfig

import ai.opencode.core.motion.MotionPhase
import ai.opencode.core.motion.MotionRole
import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.ui.OpenCodeAlertDialog
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodePrimaryButton
import ai.opencode.core.ui.OpenCodeRadius
import ai.opencode.core.ui.OpenCodeSecondaryButton
import ai.opencode.core.ui.OpenCodeSpacing
import ai.opencode.core.ui.OpenCodeSurfaces
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.openCodeHairline
import ai.opencode.feature.settings.R
import ai.opencode.feature.settings.SettingsBadge
import ai.opencode.feature.settings.SettingsFeature
import ai.opencode.feature.settings.SettingsStore
import ai.opencode.feature.settings.SettingsText
import ai.opencode.feature.settings.SettingsTint
import ai.opencode.server.model.OpenCodeModel
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun rememberServerConfigSend(store: SettingsStore): (ServerConfigFeature.Action) -> Unit = remember(store) {
    { action -> store.send(SettingsFeature.Action.ServerConfig(action)) }
}

/** Strips filesystem paths and config filenames so UI errors never expose internal storage details. */
internal fun sanitizeUserError(raw: String?, fallback: String): String {
    if (raw.isNullOrBlank()) return fallback
    val lower = raw.lowercase()
    return if (
        lower.contains("/data/") ||
        lower.contains("/root") ||
        lower.contains("/usr/") ||
        lower.contains("/tmp/") ||
        lower.contains("opencode.json") ||
        lower.contains("ubuntu-rootfs")
    ) {
        fallback
    } else {
        raw
    }
}

/** Formats a stored `provider/model#variant` ref cleanly for display without leaking raw IDs. */
internal fun displayModelName(rawRef: String?, models: List<OpenCodeModel>): String? {
    val clean = rawRef?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    models.firstOrNull { it.id == clean || it.modelID == clean }?.let { return it.name }
    val withoutProvider = clean.substringAfter('/')
    val base = withoutProvider.substringBefore('#')
    return base.replace('-', ' ').replace('_', ' ')
        .split(' ')
        .filter { it.isNotBlank() }
        .joinToString(" ") { word ->
            word.replaceFirstChar { ch -> ch.uppercase() }
        }
        .ifBlank { clean }
}

@Composable
internal fun ServerConfigStatusBanners(
    state: ServerConfigFeature.State,
    send: (ServerConfigFeature.Action) -> Unit,
) {
    val colors = OpenCodeTheme.colors
    if (state.managed.requiresRestart) {
        StatusCardBanner(
            message = stringResource(R.string.settings_config_restart_required),
            tint = SettingsTint.Orange.color(),
            actionLabel = if (state.isRestarting) null else stringResource(R.string.settings_config_restart_action),
            onAction = { send(ServerConfigFeature.Action.RestartServerTapped) },
        )
    }
    state.actionError?.let { error ->
        StatusCardBanner(
            message = sanitizeUserError(error, stringResource(R.string.settings_mcp_status_failed)),
            tint = colors.destructive,
            actionLabel = stringResource(R.string.settings_config_dismiss),
            onAction = { send(ServerConfigFeature.Action.DismissBanner) },
        )
    }
    state.statusNotice?.let { notice ->
        StatusCardBanner(
            message = sanitizeUserError(notice, stringResource(R.string.settings_config_saved_status)),
            tint = SettingsTint.Green.color(),
            actionLabel = stringResource(R.string.settings_config_dismiss),
            onAction = { send(ServerConfigFeature.Action.DismissBanner) },
        )
    }
}

@Composable
private fun StatusCardBanner(
    message: String,
    tint: Color,
    actionLabel: String?,
    onAction: () -> Unit,
) {
    val colors = OpenCodeTheme.colors
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        color = colors.groupedCard,
        shape = RoundedCornerShape(OpenCodeRadius.card),
        border = BorderStroke(1.dp, colors.border),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.size(8.dp).background(tint, CircleShape))
            Text(
                text = message,
                style = SettingsText.summary,
                color = colors.text,
                modifier = Modifier.weight(1f),
            )
            if (actionLabel != null) {
                TextButton(onClick = onAction) {
                    Text(
                        actionLabel,
                        color = MaterialTheme.colorScheme.primary,
                        style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium),
                    )
                }
            }
        }
    }
}

@Composable
internal fun ConfigStatusBadge(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(6.dp).background(color, CircleShape))
        Text(
            text = text,
            style = SettingsText.summary,
            color = OpenCodeTheme.colors.secondaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun ConfigExpandableContent(
    visible: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val reduceMotion = rememberReduceMotion()
    AnimatedVisibility(
        visible = visible,
        enter = if (reduceMotion) {
            fadeIn(MotionRole.Reduced.animation(MotionPhase.Enter, true))
        } else {
            expandVertically(
                animationSpec = MotionRole.Layout.animation<IntSize>(MotionPhase.Enter, false),
            ) + fadeIn(MotionRole.MicroIn.animation(MotionPhase.Enter, false))
        },
        exit = if (reduceMotion) {
            fadeOut(MotionRole.Reduced.animation(MotionPhase.Exit, true))
        } else {
            shrinkVertically(
                animationSpec = MotionRole.Collapse.animation<IntSize>(MotionPhase.Exit, false),
            ) + fadeOut(MotionRole.MicroOut.animation(MotionPhase.Exit, false))
        },
    ) {
        Column(modifier = Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
internal fun ConfigAnimatedPopup(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val reduceMotion = rememberReduceMotion()
    val visibleState = remember { MutableTransitionState(false).apply { targetState = true } }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        AnimatedVisibility(
            visibleState = visibleState,
            enter = if (reduceMotion) {
                fadeIn(MotionRole.Reduced.animation(MotionPhase.Enter, true))
            } else {
                fadeIn(MotionRole.PanelOpen.animation(MotionPhase.Enter, false)) +
                    scaleIn(
                        initialScale = 0.98f,
                        animationSpec = MotionRole.PanelOpen.animation(MotionPhase.Enter, false),
                    )
            },
            exit = fadeOut(MotionRole.PanelClose.animation(MotionPhase.Exit, reduceMotion)),
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 24.dp),
                shape = OpenCodeSurfaces.dialogShape,
                color = OpenCodeSurfaces.color,
                border = OpenCodeSurfaces.border,
                shadowElevation = OpenCodeSurfaces.popoverShadow,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 620.dp)
                        .padding(horizontal = 20.dp, vertical = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(OpenCodeSpacing.s12),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = title,
                            style = OpenCodeTextStyles.title3.copy(fontWeight = FontWeight.SemiBold),
                            color = OpenCodeTheme.colors.text,
                            modifier = Modifier.weight(1f),
                        )
                        OpenCodeIconButton(
                            symbol = SFSymbol.Xmark,
                            contentDescription = stringResource(R.string.settings_config_close),
                            onClick = onDismiss,
                            style = OpenCodeIconButtonStyle.Standard,
                        )
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(OpenCodeSpacing.s12),
                        content = content,
                    )
                }
            }
        }
    }
}

@Composable
internal fun KeyValueListEditor(
    title: String,
    keyPlaceholder: String,
    valuePlaceholder: String,
    addLabel: String,
    items: List<ServerConfigFeature.KeyValueDraft>,
    maskValues: Boolean,
    onChange: (List<ServerConfigFeature.KeyValueDraft>) -> Unit,
) {
    val colors = OpenCodeTheme.colors
    var revealAll by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = SettingsText.summary.copy(fontWeight = FontWeight.Medium),
                color = colors.secondaryText,
                modifier = Modifier.weight(1f),
            )
            if (maskValues && items.isNotEmpty()) {
                OpenCodeIconButton(
                    symbol = if (revealAll) SFSymbol.EyeSlash else SFSymbol.Eye,
                    contentDescription = stringResource(R.string.settings_config_toggle_visibility),
                    onClick = { revealAll = !revealAll },
                    style = OpenCodeIconButtonStyle.Standard,
                )
            }
            TextButton(onClick = { onChange(items + ServerConfigFeature.KeyValueDraft()) }) {
                Text(addLabel, style = SettingsText.summary.copy(fontWeight = FontWeight.Medium))
            }
        }
        items.forEachIndexed { index, pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OpenCodeTextField(
                    value = pair.key,
                    onValueChange = { k ->
                        val updated = items.toMutableList().apply { set(index, pair.copy(key = k)) }
                        onChange(updated)
                    },
                    placeholder = keyPlaceholder,
                    singleLine = true,
                    modifier = Modifier.weight(0.45f),
                )
                OpenCodeTextField(
                    value = pair.value,
                    onValueChange = { v ->
                        val updated = items.toMutableList().apply { set(index, pair.copy(value = v)) }
                        onChange(updated)
                    },
                    placeholder = valuePlaceholder,
                    singleLine = true,
                    visualTransformation = if (maskValues && !revealAll) {
                        PasswordVisualTransformation()
                    } else {
                        VisualTransformation.None
                    },
                    modifier = Modifier.weight(0.55f),
                )
                OpenCodeIconButton(
                    symbol = SFSymbol.Trash,
                    contentDescription = stringResource(R.string.settings_config_remove_entry),
                    onClick = {
                        val updated = items.toMutableList().apply { removeAt(index) }
                        onChange(updated)
                    },
                    tint = colors.destructive,
                    style = OpenCodeIconButtonStyle.Standard,
                )
            }
        }
    }
}

@Composable
internal fun PopupButtonRow(
    primaryLabel: String,
    secondaryLabel: String,
    isBusy: Boolean,
    enabled: Boolean = true,
    onPrimary: () -> Unit,
    onSecondary: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OpenCodeSecondaryButton(
            text = secondaryLabel,
            onClick = onSecondary,
            enabled = !isBusy,
            modifier = Modifier.weight(1f),
        )
        OpenCodePrimaryButton(
            onClick = onPrimary,
            enabled = enabled && !isBusy,
            modifier = Modifier.weight(1f),
        ) {
            if (isBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = Color.White,
                )
            } else {
                Text(primaryLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun PopupInlineError(message: String?) {
    if (message.isNullOrBlank()) return
    val sanitized = sanitizeUserError(message, stringResource(R.string.settings_mcp_status_failed))
    val shape = RoundedCornerShape(OpenCodeRadius.control)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(OpenCodeTheme.colors.destructive.copy(alpha = 0.1f))
            .openCodeHairline(shape)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OpenCodeIcon(
            symbol = SFSymbol.ExclamationmarkCircleFill,
            contentDescription = null,
            size = 16.dp,
            tint = OpenCodeTheme.colors.destructive,
        )
        Text(
            text = sanitized,
            style = SettingsText.summary,
            color = OpenCodeTheme.colors.destructive,
        )
    }
}

@Composable
internal fun ServerConfigDeleteConfirmDialog(
    target: ServerConfigFeature.DeleteTarget?,
    send: (ServerConfigFeature.Action) -> Unit,
) {
    target ?: return
    val (title, body, confirmText) = when (target) {
        is ServerConfigFeature.DeleteTarget.Mcp -> Triple(
            stringResource(R.string.settings_mcp_delete_title, target.name),
            stringResource(R.string.settings_mcp_delete_message),
            stringResource(R.string.settings_config_delete),
        )
        is ServerConfigFeature.DeleteTarget.Agent -> Triple(
            stringResource(R.string.settings_agents_delete_title, target.name),
            stringResource(R.string.settings_agents_delete_message),
            stringResource(R.string.settings_config_delete),
        )
        is ServerConfigFeature.DeleteTarget.Provider -> Triple(
            stringResource(R.string.settings_providers_disconnect_title, target.name),
            stringResource(R.string.settings_providers_disconnect_message, target.name),
            stringResource(R.string.settings_providers_disconnect),
        )
    }
    OpenCodeAlertDialog(
        onDismissRequest = { send(ServerConfigFeature.Action.DeleteDismissed) },
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = {
            TextButton(onClick = { send(ServerConfigFeature.Action.DeleteConfirmed) }) {
                Text(confirmText, color = OpenCodeTheme.colors.destructive)
            }
        },
        dismissButton = {
            TextButton(onClick = { send(ServerConfigFeature.Action.DeleteDismissed) }) {
                Text(stringResource(ai.opencode.core.R.string.common_cancel))
            }
        },
    )
}

@Composable
internal fun ConfigActionChip(
    label: String,
    tint: Color = OpenCodeTheme.colors.text,
    symbol: SFSymbol? = null,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(OpenCodeRadius.control)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(OpenCodeTheme.colors.inlineCodeFill)
            .openCodeHairline(shape)
            .clickable(onClick = onClick)
            .heightIn(min = 36.dp)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (symbol != null) {
            OpenCodeIcon(symbol = symbol, contentDescription = null, size = 14.dp, tint = tint)
        }
        Text(
            text = label,
            style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
            color = tint,
            maxLines = 1,
        )
    }
}
