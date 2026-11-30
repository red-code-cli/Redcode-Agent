package ai.opencode.app.update

import ai.opencode.app.R
import ai.opencode.core.motion.MotionPhase
import ai.opencode.core.motion.MotionRole
import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodePrimaryButton
import ai.opencode.core.ui.OpenCodeSecondaryButton
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeSpacing
import ai.opencode.core.ui.OpenCodeSurfaces
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.opencode.core.ui.openCodeHairline
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
fun UpdateDialogHost(
    state: UpdateState,
    onUpdateNow: () -> Unit,
    onLater: () -> Unit,
    onCancelDownload: () -> Unit,
    onRetry: () -> Unit,
    onAllowInstall: () -> Unit,
) {
    val release = state.availableRelease
    if (!state.isDialogVisible || release == null) return

    val isMandatory = state.isMandatory
    val reduceMotion = rememberReduceMotion()
    val colors = OpenCodeTheme.colors

    val entranceAlpha = remember { Animatable(if (reduceMotion) 0f else 0.7f) }
    val entranceScale = remember { Animatable(if (reduceMotion) 1f else 0.95f) }
    LaunchedEffect(release.cacheKey) {
        entranceAlpha.animateTo(1f, MotionRole.PanelOpen.animation(MotionPhase.Enter, reduceMotion))
    }
    LaunchedEffect(release.cacheKey, reduceMotion) {
        if (!reduceMotion) {
            entranceScale.animateTo(1f, MotionRole.PanelOpen.animation(MotionPhase.Enter, false))
        } else {
            entranceScale.snapTo(1f)
        }
    }

    val animatedProgress by animateFloatAsState(
        targetValue = (state.progress ?: 0f).coerceIn(0f, 1f),
        animationSpec = MotionRole.Layout.animation(MotionPhase.Enter, reduceMotion),
        label = "update_download_progress",
    )

    val canDismiss = !isMandatory && state.phase != UpdatePhase.Installing && state.phase != UpdatePhase.Verifying
    Dialog(
        onDismissRequest = {
            if (canDismiss) onLater()
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = canDismiss,
            dismissOnClickOutside = canDismiss,
        ),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = OpenCodeSpacing.s20)
                .widthIn(max = 420.dp)
                .graphicsLayer {
                    alpha = entranceAlpha.value
                    scaleX = entranceScale.value
                    scaleY = entranceScale.value
                }
                .openCodeHairline(OpenCodeSurfaces.dialogShape),
            shape = OpenCodeSurfaces.dialogShape,
            color = OpenCodeSurfaces.color,
            shadowElevation = OpenCodeSurfaces.popoverShadow,
            tonalElevation = 0.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(OpenCodeSpacing.s20),
                verticalArrangement = Arrangement.spacedBy(OpenCodeSpacing.s14),
            ) {
                // Header: Redcode App Icon + Title + Mandatory / Optional Badge
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(OpenCodeSpacing.s12),
                ) {
                    Surface(
                        modifier = Modifier.size(48.dp),
                        shape = OpenCodeShape.card,
                        color = OpenCodeSurfaces.commandFill,
                        border = BorderStroke(OpenCodeSurfaces.hairline, colors.border),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Image(
                                painter = painterResource(R.drawable.opencode_app_mark),
                                contentDescription = stringResource(R.string.app_name),
                                modifier = Modifier.size(30.dp),
                            )
                        }
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Surface(
                            shape = OpenCodeShape.capsule,
                            color = if (isMandatory) colors.destructive.copy(alpha = 0.14f) else MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                        ) {
                            Text(
                                text = stringResource(
                                    if (isMandatory) R.string.update_dialog_badge_mandatory else R.string.update_dialog_badge_optional,
                                ),
                                style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold),
                                color = if (isMandatory) colors.destructive else MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                        Text(
                            text = stringResource(
                                if (isMandatory) R.string.update_dialog_title_mandatory else R.string.update_dialog_title,
                            ),
                            style = OpenCodeTextStyles.headline,
                            color = colors.strongText,
                            modifier = Modifier.semantics { heading() },
                        )
                    }
                }

                // Version Comparison + Size
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = OpenCodeShape.control,
                    color = OpenCodeSurfaces.commandFill,
                    border = BorderStroke(OpenCodeSurfaces.hairline, colors.border),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = OpenCodeSpacing.s12, vertical = OpenCodeSpacing.s10),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = "${stringResource(R.string.update_dialog_current_version_label)} ${state.currentVersionName.ifBlank { "?" }}",
                                    style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.monospace),
                                    color = colors.secondaryText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                OpenCodeIcon(
                                    symbol = SFSymbol.ArrowRight,
                                    contentDescription = null,
                                    size = 14.dp,
                                    tint = colors.secondaryText,
                                )
                                Text(
                                    text = release.versionName,
                                    style = OpenCodeTextStyles.caption1.copy(
                                        fontFamily = OpenCodeFonts.monospace,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    color = colors.strongText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }

                            val formattedSize = remember(release.assetSizeBytes) {
                                AppVersionComparator.formatBytes(release.assetSizeBytes)
                            }
                            if (formattedSize.isNotEmpty()) {
                                Text(
                                    text = stringResource(R.string.update_dialog_size_label, formattedSize),
                                    style = OpenCodeTextStyles.caption1,
                                    color = colors.secondaryText,
                                )
                            }
                        }

                        OpenCodeIcon(
                            symbol = SFSymbol.ArrowDownCircleFill,
                            contentDescription = null,
                            size = 22.dp,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                // What's New / Release Notes
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.update_dialog_whats_new_title),
                        style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.strongText,
                    )
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp, max = 168.dp),
                        shape = OpenCodeShape.control,
                        color = colors.canvas,
                        border = BorderStroke(OpenCodeSurfaces.hairline, colors.border),
                    ) {
                        val notesScroll = rememberScrollState()
                        val notesText = release.releaseNotes.ifBlank {
                            stringResource(R.string.update_dialog_whats_new_fallback)
                        }
                        Text(
                            text = notesText,
                            style = OpenCodeTextStyles.footnote,
                            color = colors.text,
                            modifier = Modifier
                                .verticalScroll(notesScroll)
                                .padding(OpenCodeSpacing.s12),
                        )
                    }
                }

                // Download / Verification / Permission / Failure Progress Section
                val showsProgressCard = state.phase == UpdatePhase.Downloading ||
                    state.phase == UpdatePhase.Verifying ||
                    state.phase == UpdatePhase.ReadyToInstall ||
                    state.phase == UpdatePhase.Installing ||
                    state.phase == UpdatePhase.PermissionRequired ||
                    state.phase == UpdatePhase.Failed

                AnimatedVisibility(
                    visible = showsProgressCard,
                    enter = fadeIn(MotionRole.Swap.animation(MotionPhase.Enter, reduceMotion)) +
                        expandVertically(MotionRole.Layout.animation(MotionPhase.Enter, reduceMotion)),
                    exit = fadeOut(MotionRole.Swap.animation(MotionPhase.Exit, reduceMotion)) +
                        shrinkVertically(MotionRole.Layout.animation(MotionPhase.Exit, reduceMotion)),
                ) {
                    UpdateProgressSection(
                        state = state,
                        animatedProgress = animatedProgress,
                    )
                }

                Text(
                    text = stringResource(R.string.update_dialog_data_safe_note),
                    style = OpenCodeTextStyles.caption1,
                    color = colors.secondaryText,
                )

                // Action Buttons
                UpdateDialogActions(
                    state = state,
                    isMandatory = isMandatory,
                    onUpdateNow = onUpdateNow,
                    onLater = onLater,
                    onCancelDownload = onCancelDownload,
                    onRetry = onRetry,
                    onAllowInstall = onAllowInstall,
                )
            }
        }
    }
}

@Composable
private fun UpdateProgressSection(
    state: UpdateState,
    animatedProgress: Float,
) {
    val colors = OpenCodeTheme.colors
    val label = when (state.phase) {
        UpdatePhase.Downloading -> stringResource(R.string.update_dialog_status_downloading)
        UpdatePhase.Verifying -> stringResource(R.string.update_dialog_status_verifying)
        UpdatePhase.ReadyToInstall -> stringResource(R.string.update_dialog_status_ready)
        UpdatePhase.Installing -> stringResource(R.string.update_dialog_status_installing)
        UpdatePhase.PermissionRequired -> stringResource(R.string.update_dialog_status_permission)
        UpdatePhase.Failed -> state.errorMessage ?: stringResource(R.string.update_dialog_status_failed)
        UpdatePhase.Idle, UpdatePhase.Checking, UpdatePhase.Available -> ""
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = OpenCodeShape.control,
        color = OpenCodeSurfaces.commandFill,
        border = BorderStroke(
            OpenCodeSurfaces.hairline,
            if (state.phase == UpdatePhase.Failed) colors.destructive.copy(alpha = 0.5f) else colors.border,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(OpenCodeSpacing.s12),
            verticalArrangement = Arrangement.spacedBy(OpenCodeSpacing.s8),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = label,
                    style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                    color = if (state.phase == UpdatePhase.Failed) colors.destructive else colors.strongText,
                    modifier = Modifier.weight(1f),
                )

                if (state.phase == UpdatePhase.Downloading && state.progress != null) {
                    val pct = (state.progress.coerceIn(0f, 1f) * 100f).toInt()
                    Spacer(Modifier.size(OpenCodeSpacing.s8))
                    Text(
                        text = "$pct%",
                        style = OpenCodeTextStyles.caption1.copy(
                            fontFamily = OpenCodeFonts.monospace,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = colors.strongText,
                    )
                }
            }

            when (state.phase) {
                UpdatePhase.Downloading -> {
                    if (state.progress != null) {
                        LinearProgressIndicator(
                            progress = { animatedProgress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(OpenCodeShape.capsule),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = colors.inlineCodeFill,
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(OpenCodeShape.capsule),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = colors.inlineCodeFill,
                        )
                    }
                    val downloadedLabel = AppVersionComparator.formatBytes(state.downloadedBytes)
                    val totalLabel = AppVersionComparator.formatBytes(state.totalBytes)
                    if (downloadedLabel.isNotEmpty()) {
                        val sizeLine = if (totalLabel.isNotEmpty()) "$downloadedLabel / $totalLabel" else downloadedLabel
                        Text(
                            text = sizeLine,
                            style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.monospace),
                            color = colors.secondaryText,
                        )
                    }
                }
                UpdatePhase.Verifying, UpdatePhase.Installing -> {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(OpenCodeShape.capsule),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = colors.inlineCodeFill,
                    )
                }
                else -> Unit
            }
        }
    }
}

@Composable
private fun UpdateDialogActions(
    state: UpdateState,
    isMandatory: Boolean,
    onUpdateNow: () -> Unit,
    onLater: () -> Unit,
    onCancelDownload: () -> Unit,
    onRetry: () -> Unit,
    onAllowInstall: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(OpenCodeSpacing.s10),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (state.phase) {
            UpdatePhase.Downloading -> {
                if (!isMandatory) {
                    OpenCodeSecondaryButton(
                        text = stringResource(R.string.update_dialog_action_cancel),
                        onClick = onCancelDownload,
                        modifier = Modifier.weight(1f),
                    )
                }
                OpenCodePrimaryButton(
                    text = stringResource(R.string.update_dialog_status_downloading),
                    onClick = {},
                    enabled = false,
                    modifier = Modifier.weight(1f),
                )
            }
            UpdatePhase.Verifying, UpdatePhase.Installing -> {
                OpenCodePrimaryButton(
                    text = stringResource(
                        if (state.phase == UpdatePhase.Verifying) R.string.update_dialog_status_verifying else R.string.update_dialog_status_installing,
                    ),
                    onClick = {},
                    enabled = false,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            UpdatePhase.PermissionRequired -> {
                if (!isMandatory) {
                    OpenCodeSecondaryButton(
                        text = stringResource(R.string.update_dialog_action_later),
                        onClick = onLater,
                        modifier = Modifier.weight(1f),
                    )
                }
                OpenCodePrimaryButton(
                    text = stringResource(R.string.update_dialog_action_allow_install),
                    onClick = onAllowInstall,
                    modifier = Modifier.weight(1f),
                )
            }
            UpdatePhase.Failed -> {
                if (!isMandatory) {
                    OpenCodeSecondaryButton(
                        text = stringResource(R.string.update_dialog_action_later),
                        onClick = onLater,
                        modifier = Modifier.weight(1f),
                    )
                }
                OpenCodePrimaryButton(
                    text = stringResource(R.string.update_dialog_action_retry),
                    onClick = onRetry,
                    modifier = Modifier.weight(1f),
                )
            }
            UpdatePhase.ReadyToInstall -> {
                if (!isMandatory) {
                    OpenCodeSecondaryButton(
                        text = stringResource(R.string.update_dialog_action_later),
                        onClick = onLater,
                        modifier = Modifier.weight(1f),
                    )
                }
                OpenCodePrimaryButton(
                    text = stringResource(R.string.update_dialog_action_install_now),
                    onClick = onUpdateNow,
                    modifier = Modifier.weight(1f),
                )
            }
            UpdatePhase.Idle, UpdatePhase.Checking, UpdatePhase.Available -> {
                if (!isMandatory) {
                    OpenCodeSecondaryButton(
                        text = stringResource(R.string.update_dialog_action_later),
                        onClick = onLater,
                        modifier = Modifier.weight(1f),
                    )
                }
                OpenCodePrimaryButton(
                    text = stringResource(R.string.update_dialog_action_update_now),
                    onClick = onUpdateNow,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
