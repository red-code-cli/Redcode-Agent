package ai.opencode.app.runtime

import ai.opencode.app.R
import ai.opencode.core.motion.MotionPhase
import ai.opencode.core.motion.MotionRole
import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.ui.OpenCodePrimaryButton
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeSpacing
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/**
 * Minimal first-launch splash extraction view: app mark, one progress bar, and
 * "App taiyar ho raha hai.." — zero technical paths, versions, or terminal logs.
 */
@Composable
fun RuntimeSetupView(
    state: LocalRuntimeState,
    hasStorageAccess: Boolean = true,
    onRequestPermissions: () -> Unit = {},
    onRetry: () -> Unit,
    onUseRemoteServer: () -> Unit = {},
) {
    val colors = OpenCodeTheme.colors
    val reduceMotion = rememberReduceMotion()
    val animatedProgress by animateFloatAsState(
        targetValue = (state.progress ?: 0f).coerceIn(0f, 1f),
        animationSpec = MotionRole.Layout.animation(MotionPhase.Enter, reduceMotion),
        label = "splash_extract_progress",
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas)
            .safeDrawingPadding()
            .padding(horizontal = OpenCodeSpacing.screenHorizontal),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 320.dp)
                .fillMaxWidth()
                .testTag("runtime-progress-card"),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(OpenCodeSpacing.s16),
        ) {
            Image(
                painter = painterResource(R.drawable.opencode_app_mark),
                contentDescription = stringResource(R.string.app_name),
                modifier = Modifier.size(56.dp),
            )

            Spacer(modifier = Modifier.height(OpenCodeSpacing.s8))

            if (state.phase != LocalRuntimePhase.Failed) {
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

                Text(
                    text = stringResource(R.string.runtime_preparing_title),
                    style = OpenCodeTextStyles.subheadline,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )
            }

            AnimatedVisibility(
                visible = state.phase == LocalRuntimePhase.Failed,
                enter = fadeIn(MotionRole.Swap.animation(MotionPhase.Enter, reduceMotion)),
                exit = fadeOut(MotionRole.Swap.animation(MotionPhase.Exit, reduceMotion)),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(OpenCodeSpacing.s12),
                ) {
                    Text(
                        text = stringResource(R.string.runtime_preparing_error),
                        style = OpenCodeTextStyles.subheadline,
                        color = colors.secondaryText,
                        textAlign = TextAlign.Center,
                    )
                    OpenCodePrimaryButton(
                        text = stringResource(R.string.runtime_preparing_retry),
                        onClick = onRetry,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
