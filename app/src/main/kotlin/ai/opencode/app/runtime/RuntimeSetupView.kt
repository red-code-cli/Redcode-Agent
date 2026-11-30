package ai.opencode.app.runtime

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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun RuntimeSetupView(
    state: LocalRuntimeState,
    hasStorageAccess: Boolean,
    onRequestPermissions: () -> Unit,
    onRetry: () -> Unit,
    onUseRemoteServer: () -> Unit,
) {
    val colors = OpenCodeTheme.colors
    val reduceMotion = rememberReduceMotion()
    val terminalListState = rememberLazyListState()
    var terminalExpanded by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(state.terminalLines.size, terminalExpanded) {
        if (terminalExpanded && state.terminalLines.isNotEmpty()) {
            terminalListState.scrollToItem(state.terminalLines.lastIndex)
        }
    }

    val animatedProgress by animateFloatAsState(
        targetValue = (state.progress ?: 0f).coerceIn(0f, 1f),
        animationSpec = MotionRole.Layout.animation(MotionPhase.Enter, reduceMotion),
        label = "setup_progress",
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas)
            .safeDrawingPadding()
            .padding(horizontal = OpenCodeSpacing.screenHorizontal, vertical = OpenCodeSpacing.s16),
        verticalArrangement = Arrangement.spacedBy(OpenCodeSpacing.s12),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(OpenCodeSpacing.s12),
        ) {
            Image(
                painter = painterResource(R.drawable.opencode_app_mark),
                contentDescription = null,
                modifier = Modifier.size(32.dp),
            )
            Text(
                text = stringResource(R.string.runtime_setup_title),
                style = OpenCodeTextStyles.headline,
                color = colors.strongText,
                modifier = Modifier.semantics { heading() },
            )
        }

        // Top Card: Clean Progress Card (fixed independent of terminal expansion)
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("runtime-progress-card"),
            shape = OpenCodeShape.card,
            color = OpenCodeSurfaces.color,
            border = BorderStroke(OpenCodeSurfaces.hairline, colors.border),
        ) {
            Column(
                modifier = Modifier.padding(OpenCodeSpacing.s16),
                verticalArrangement = Arrangement.spacedBy(OpenCodeSpacing.s12),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(OpenCodeSpacing.s10),
                ) {
                    PhaseStatusBadge(phase = state.phase)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = state.stepTitle.ifBlank { "Preparing your environment" },
                            style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.Medium),
                            color = colors.strongText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = state.detail.ifBlank { "Checking device compatibility" },
                            style = OpenCodeTextStyles.caption1,
                            color = if (state.phase == LocalRuntimePhase.Failed) colors.destructive else colors.secondaryText,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    state.progress?.let { raw ->
                        val pct = (raw.coerceIn(0f, 1f) * 100).toInt()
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

                if (state.progress != null) {
                    LinearProgressIndicator(
                        progress = { animatedProgress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(OpenCodeShape.capsule),
                        color = if (state.phase == LocalRuntimePhase.Failed) colors.destructive else MaterialTheme.colorScheme.primary,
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

                if (!hasStorageAccess && state.phase != LocalRuntimePhase.Running) {
                    OpenCodeSecondaryButton(
                        onClick = onRequestPermissions,
                    ) {
                        Text(stringResource(R.string.runtime_setup_storage_grant), style = OpenCodeTextStyles.caption1)
                    }
                }

                AnimatedVisibility(
                    visible = state.phase == LocalRuntimePhase.Failed,
                    enter = fadeIn(MotionRole.Swap.animation(MotionPhase.Enter, reduceMotion)),
                    exit = fadeOut(MotionRole.Swap.animation(MotionPhase.Exit, reduceMotion)),
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(OpenCodeSpacing.s8),
                    ) {
                        state.errorMessage?.let { err ->
                            Text(
                                text = err,
                                style = OpenCodeTextStyles.caption1,
                                color = colors.destructive,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(OpenCodeSpacing.s8),
                        ) {
                            OpenCodePrimaryButton(
                                onClick = onRetry,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.runtime_setup_retry))
                            }
                            OpenCodeSecondaryButton(
                                onClick = onUseRemoteServer,
                            ) {
                                Text(stringResource(R.string.runtime_setup_use_remote), style = OpenCodeTextStyles.caption1)
                            }
                        }
                    }
                }
            }
        }

        // Bottom Card: Tap-to-Expand / Collapse Output Card
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            val compactHeight = minOf(128.dp, maxHeight)
            val targetHeight by animateDpAsState(
                targetValue = if (terminalExpanded) maxHeight else compactHeight,
                animationSpec = MotionRole.PanelOpen.animation(
                    phase = if (terminalExpanded) MotionPhase.Enter else MotionPhase.Exit,
                    reduceMotion = reduceMotion,
                ),
                label = "terminal_card_height",
            )

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(targetHeight)
                    .clip(OpenCodeShape.card)
                    .clickable(role = Role.Button) { terminalExpanded = !terminalExpanded }
                    .testTag("runtime-output-card"),
                shape = OpenCodeShape.card,
                color = OpenCodeSurfaces.commandFill,
                border = BorderStroke(OpenCodeSurfaces.hairline, colors.border),
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = OpenCodeSpacing.s12, vertical = OpenCodeSpacing.s10),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.runtime_setup_output_header),
                            style = OpenCodeTextStyles.caption1.copy(
                                fontFamily = OpenCodeFonts.monospace,
                                fontWeight = FontWeight.Medium,
                            ),
                            color = colors.strongText,
                        )
                        OpenCodeIcon(
                            symbol = if (terminalExpanded) SFSymbol.ChevronUp else SFSymbol.ChevronDown,
                            contentDescription = null,
                            size = 16.dp,
                            tint = colors.tertiaryText,
                        )
                    }
                    HorizontalDivider(thickness = OpenCodeSurfaces.hairline, color = colors.rowDivider)

                    if (!terminalExpanded) {
                        val previewLines = state.terminalLines.takeLast(3)
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(OpenCodeSpacing.s12),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            if (previewLines.isEmpty()) {
                                TerminalLineText(
                                    line = "Waiting for output...",
                                    isDimmed = true,
                                )
                            } else {
                                previewLines.forEach { line ->
                                    TerminalLineText(line = line, maxLines = 1)
                                }
                            }
                        }
                    } else {
                        if (state.terminalLines.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(OpenCodeSpacing.s12),
                            ) {
                                TerminalLineText(
                                    line = "Waiting for output...",
                                    isDimmed = true,
                                )
                            }
                        } else {
                            LazyColumn(
                                state = terminalListState,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(OpenCodeSpacing.s12),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                itemsIndexed(
                                    items = state.terminalLines,
                                    key = { index, line -> "$index:${line.hashCode()}" },
                                ) { _, line ->
                                    TerminalLineText(line = line)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TerminalLineText(
    line: String,
    isDimmed: Boolean = false,
    maxLines: Int = Int.MAX_VALUE,
) {
    val colors = OpenCodeTheme.colors
    val isError = line.startsWith("ERROR", ignoreCase = true) ||
        line.contains("failed", ignoreCase = true) ||
        line.contains("mismatch", ignoreCase = true)
    Text(
        text = line,
        style = OpenCodeTextStyles.caption1.copy(
            fontFamily = OpenCodeFonts.monospace,
            fontSize = 11.5.sp,
            lineHeight = 16.sp,
        ),
        color = when {
            isError -> colors.destructive
            isDimmed -> colors.tertiaryText
            else -> colors.text
        },
        maxLines = maxLines,
        overflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
    )
}

@Composable
private fun PhaseStatusBadge(phase: LocalRuntimePhase) {
    val colors = OpenCodeTheme.colors
    when (phase) {
        LocalRuntimePhase.Failed -> Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(colors.destructive.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Text("!", style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Bold), color = colors.destructive)
        }
        LocalRuntimePhase.Running -> Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Text("✓", style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Bold), color = MaterialTheme.colorScheme.primary)
        }
        else -> CircularProgressIndicator(
            modifier = Modifier.size(22.dp),
            strokeWidth = 2.2.dp,
            color = MaterialTheme.colorScheme.primary,
            trackColor = colors.inlineCodeFill,
        )
    }
}
