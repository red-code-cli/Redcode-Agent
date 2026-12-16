package ai.opencode.app.update

import ai.opencode.app.R
import ai.opencode.core.motion.MotionPhase
import ai.opencode.core.motion.MotionRole
import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeSpacing
import ai.opencode.core.ui.OpenCodeSurfaces
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.openCodeHairline
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    val accent = MaterialTheme.colorScheme.primary
    val onAccent = MaterialTheme.colorScheme.onPrimary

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
    val cardShape = RoundedCornerShape(24.dp)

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
                .widthIn(max = 380.dp)
                .graphicsLayer {
                    alpha = entranceAlpha.value
                    scaleX = entranceScale.value
                    scaleY = entranceScale.value
                }
                .openCodeHairline(cardShape),
            shape = cardShape,
            color = OpenCodeSurfaces.color,
            shadowElevation = OpenCodeSurfaces.popoverShadow,
            tonalElevation = 0.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 22.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                UpdateHeaderGlyph(
                    accent = accent,
                    ringColor = colors.secondaryText.copy(alpha = 0.28f),
                )

                Spacer(Modifier.height(16.dp))

                Text(
                    text = stringResource(
                        if (isMandatory) R.string.update_dialog_title_mandatory else R.string.update_dialog_title,
                    ),
                    style = OpenCodeTextStyles.title2.copy(
                        fontWeight = FontWeight.Bold,
                        fontSize = 22.sp,
                        lineHeight = 28.sp,
                    ),
                    color = colors.strongText,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { heading() },
                )

                Spacer(Modifier.height(10.dp))

                Text(
                    text = stringResource(R.string.update_dialog_subtitle),
                    style = OpenCodeTextStyles.body.copy(
                        fontSize = 14.5.sp,
                        lineHeight = 21.sp,
                    ),
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )

                Spacer(Modifier.height(20.dp))

                val whatsNewShape = RoundedCornerShape(16.dp)
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = whatsNewShape,
                    color = colors.canvas,
                    border = BorderStroke(OpenCodeSurfaces.hairline, colors.border),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 15.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.update_dialog_whats_new_title),
                            style = OpenCodeTextStyles.subheadline.copy(
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 15.sp,
                            ),
                            color = colors.strongText,
                        )
                        val highlights = listOf(
                            stringResource(R.string.update_dialog_whats_new_bullet_1),
                            stringResource(R.string.update_dialog_whats_new_bullet_2),
                            stringResource(R.string.update_dialog_whats_new_bullet_3),
                        )
                        highlights.forEach { bullet ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Canvas(modifier = Modifier.size(7.dp)) {
                                    drawCircle(color = accent)
                                }
                                Text(
                                    text = bullet,
                                    style = OpenCodeTextStyles.subheadline.copy(fontSize = 14.sp),
                                    color = colors.secondaryText,
                                )
                            }
                        }
                    }
                }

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
                    Column {
                        Spacer(Modifier.height(14.dp))
                        UpdateProgressSection(
                            state = state,
                            animatedProgress = animatedProgress,
                        )
                    }
                }

                Spacer(Modifier.height(20.dp))

                UpdateDialogActions(
                    state = state,
                    isMandatory = isMandatory,
                    accent = accent,
                    onAccent = onAccent,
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
private fun UpdateHeaderGlyph(
    accent: Color,
    ringColor: Color,
) {
    Canvas(modifier = Modifier.size(64.dp)) {
        val strokePx = 2.6.dp.toPx()
        val inset = strokePx * 1.4f
        val diameter = size.minDimension - inset * 2f

        // Circular ring with an upper-right gap where the accent badge dot sits.
        drawArc(
            color = ringColor,
            startAngle = -22f,
            sweepAngle = 314f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = androidx.compose.ui.geometry.Size(diameter, diameter),
            style = Stroke(width = strokePx, cap = StrokeCap.Round),
        )

        // Upper-right notification dot along the ring perimeter (~ -45 degrees).
        val r = diameter / 2f
        val cx = size.width / 2f
        val cy = size.height / 2f
        val angleRad = Math.toRadians(-45.0)
        val dotCenter = Offset(
            x = cx + (r * kotlin.math.cos(angleRad)).toFloat(),
            y = cy + (r * kotlin.math.sin(angleRad)).toFloat(),
        )
        drawCircle(
            color = accent,
            radius = 4.5.dp.toPx(),
            center = dotCenter,
        )

        // Centered upward arrow matching the reference glyph.
        val arrowHalfHeight = size.minDimension * 0.17f
        val arrowHeadWidth = size.minDimension * 0.14f
        val arrowStroke = 3.dp.toPx()
        drawLine(
            color = accent,
            start = Offset(cx, cy + arrowHalfHeight),
            end = Offset(cx, cy - arrowHalfHeight),
            strokeWidth = arrowStroke,
            cap = StrokeCap.Round,
        )
        val headPath = Path().apply {
            moveTo(cx - arrowHeadWidth, cy - arrowHalfHeight + arrowHeadWidth * 0.9f)
            lineTo(cx, cy - arrowHalfHeight)
            lineTo(cx + arrowHeadWidth, cy - arrowHalfHeight + arrowHeadWidth * 0.9f)
        }
        drawPath(
            path = headPath,
            color = accent,
            style = Stroke(width = arrowStroke, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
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
        shape = RoundedCornerShape(14.dp),
        color = colors.canvas,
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
                    Spacer(Modifier.width(OpenCodeSpacing.s8))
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
    accent: Color,
    onAccent: Color,
    onUpdateNow: () -> Unit,
    onLater: () -> Unit,
    onCancelDownload: () -> Unit,
    onRetry: () -> Unit,
    onAllowInstall: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (state.phase) {
            UpdatePhase.Downloading -> {
                if (!isMandatory) {
                    DialogSecondaryButton(
                        text = stringResource(R.string.update_dialog_action_cancel),
                        onClick = onCancelDownload,
                        modifier = Modifier.weight(1f),
                    )
                }
                DialogPrimaryButton(
                    text = stringResource(R.string.update_dialog_status_downloading),
                    accent = accent,
                    onAccent = onAccent,
                    onClick = {},
                    enabled = false,
                    modifier = Modifier.weight(1f),
                )
            }
            UpdatePhase.Verifying, UpdatePhase.Installing -> {
                DialogPrimaryButton(
                    text = stringResource(
                        if (state.phase == UpdatePhase.Verifying) R.string.update_dialog_status_verifying else R.string.update_dialog_status_installing,
                    ),
                    accent = accent,
                    onAccent = onAccent,
                    onClick = {},
                    enabled = false,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            UpdatePhase.PermissionRequired -> {
                if (!isMandatory) {
                    DialogSecondaryButton(
                        text = stringResource(R.string.update_dialog_action_later),
                        onClick = onLater,
                        modifier = Modifier.weight(1f),
                    )
                }
                DialogPrimaryButton(
                    text = stringResource(R.string.update_dialog_action_allow_install),
                    accent = accent,
                    onAccent = onAccent,
                    onClick = onAllowInstall,
                    modifier = Modifier.weight(1f),
                )
            }
            UpdatePhase.Failed -> {
                if (!isMandatory) {
                    DialogSecondaryButton(
                        text = stringResource(R.string.update_dialog_action_later),
                        onClick = onLater,
                        modifier = Modifier.weight(1f),
                    )
                }
                DialogPrimaryButton(
                    text = stringResource(R.string.update_dialog_action_retry),
                    accent = accent,
                    onAccent = onAccent,
                    onClick = onRetry,
                    modifier = Modifier.weight(1f),
                )
            }
            UpdatePhase.ReadyToInstall -> {
                if (!isMandatory) {
                    DialogSecondaryButton(
                        text = stringResource(R.string.update_dialog_action_later),
                        onClick = onLater,
                        modifier = Modifier.weight(1f),
                    )
                }
                DialogPrimaryButton(
                    text = stringResource(R.string.update_dialog_action_install_now),
                    accent = accent,
                    onAccent = onAccent,
                    onClick = onUpdateNow,
                    modifier = Modifier.weight(1f),
                )
            }
            UpdatePhase.Idle, UpdatePhase.Checking, UpdatePhase.Available -> {
                if (!isMandatory) {
                    DialogSecondaryButton(
                        text = stringResource(R.string.update_dialog_action_later),
                        onClick = onLater,
                        modifier = Modifier.weight(1f),
                    )
                }
                DialogPrimaryButton(
                    text = stringResource(R.string.update_dialog_action_update_now),
                    accent = accent,
                    onAccent = onAccent,
                    onClick = onUpdateNow,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun DialogSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.height(48.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = OpenCodeSurfaces.commandFill,
            contentColor = colors.strongText,
        ),
        border = BorderStroke(OpenCodeSurfaces.hairline, colors.border),
        contentPadding = PaddingValues(horizontal = 12.dp),
    ) {
        Text(
            text = text,
            style = OpenCodeTextStyles.callout.copy(fontWeight = FontWeight.Medium, fontSize = 15.sp),
            maxLines = 1,
        )
    }
}

@Composable
private fun DialogPrimaryButton(
    text: String,
    accent: Color,
    onAccent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(48.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = accent,
            contentColor = onAccent,
            disabledContainerColor = accent.copy(alpha = 0.5f),
            disabledContentColor = onAccent.copy(alpha = 0.7f),
        ),
        contentPadding = PaddingValues(horizontal = 12.dp),
    ) {
        Text(
            text = text,
            style = OpenCodeTextStyles.callout.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp),
            maxLines = 1,
        )
    }
}
