package ai.opencode.app.auth

import ai.opencode.app.R
import ai.opencode.core.auth.AuthClient
import ai.opencode.core.auth.AuthState
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.motion.MotionPhase
import ai.opencode.core.motion.MotionRole
import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.observe
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeIconButton
import ai.opencode.core.ui.OpenCodeIconButtonStyle
import ai.opencode.core.ui.OpenCodePrimaryButton
import ai.opencode.core.ui.OpenCodeSecondaryButton
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeSurfaces
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@Composable
fun AuthGateView(
    store: StoreOf<AuthFeature.State, AuthFeature.Action>,
    authState: AuthState,
) {
    val state by store.observe { it }
    val colors = OpenCodeTheme.colors
    val reduceMotion = rememberReduceMotion()
    val context = LocalContext.current
    val authClient = remember { dependency(AuthClient) }

    LaunchedEffect(authState) {
        store.send(AuthFeature.Action.SyncAuthState(authState))
    }

    // Automatically poll verification while the Verify Email card is visible (every 3.5s, up to 5 min).
    LaunchedEffect(state.screen) {
        if (state.screen != AuthScreen.EmailVerification) return@LaunchedEffect
        val maxPolls = 85
        for (i in 0 until maxPolls) {
            delay(3_500L)
            val res = authClient.reloadAndCheckEmailVerified()
            if (res.getOrNull() == true) break
        }
    }

    // Back press never bypasses the auth gate.
    BackHandler(enabled = true) {
        when (state.screen) {
            AuthScreen.Login, AuthScreen.Signup -> store.send(AuthFeature.Action.Navigate(AuthScreen.Welcome))
            AuthScreen.ForgotPassword -> store.send(AuthFeature.Action.Navigate(AuthScreen.Login))
            AuthScreen.SetNewPassword, AuthScreen.ActionComplete, AuthScreen.LinkExpired ->
                store.send(AuthFeature.Action.ActionCompleteDismissed)
            AuthScreen.Welcome, AuthScreen.EmailVerification -> Unit
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas)
            .safeDrawingPadding()
            .imePadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AnimatedContent(
                targetState = state.screen,
                transitionSpec = {
                    fadeIn(MotionRole.Swap.animation(MotionPhase.Enter, reduceMotion)) togetherWith
                        fadeOut(MotionRole.Swap.animation(MotionPhase.Exit, reduceMotion))
                },
                label = "auth_screen",
            ) { screen ->
                AuthCardContainer {
                    when (screen) {
                        AuthScreen.Welcome -> WelcomeAuthCard(
                            state = state,
                            onGoogleClick = { store.send(AuthFeature.Action.GoogleContinueTapped(context)) },
                            onEmailClick = { store.send(AuthFeature.Action.Navigate(AuthScreen.Login)) },
                        )
                        AuthScreen.Login -> LoginCard(state, store)
                        AuthScreen.Signup -> SignupCard(state, store)
                        AuthScreen.ForgotPassword -> ForgotPasswordCard(state, store)
                        AuthScreen.EmailVerification -> EmailVerificationCard(state, store)
                        AuthScreen.SetNewPassword -> SetNewPasswordCard(state, store)
                        AuthScreen.ActionComplete -> ActionCompleteCard(state, store)
                        AuthScreen.LinkExpired -> LinkExpiredCard(state, store)
                    }
                }
            }
        }
    }
}

@Composable
private fun AuthCardContainer(content: @Composable ColumnScope.() -> Unit) {
    val colors = OpenCodeTheme.colors
    Surface(
        color = OpenCodeSurfaces.color,
        shape = OpenCodeShape.card,
        border = BorderStroke(1.dp, colors.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            content = content,
        )
    }
}

@Composable
private fun AuthHeader(title: String, subtitle: String? = null) {
    val colors = OpenCodeTheme.colors
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Image(
            painter = painterResource(R.drawable.opencode_app_mark),
            contentDescription = stringResource(R.string.app_name),
            modifier = Modifier.size(48.dp),
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = title,
            style = OpenCodeTextStyles.title1.copy(fontWeight = FontWeight.SemiBold),
            color = colors.strongText,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = OpenCodeTextStyles.body,
                color = colors.secondaryText,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun InlineCardMessage(error: String?, info: String?) {
    val colors = OpenCodeTheme.colors
    val text = error ?: info ?: return
    val isError = error != null
    val bgColor = if (isError) colors.destructive.copy(alpha = 0.10f) else colors.inlineCodeFill
    val borderColor = if (isError) colors.destructive.copy(alpha = 0.35f) else colors.border
    Surface(
        color = bgColor,
        shape = OpenCodeShape.control,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = OpenCodeTextStyles.footnote,
            color = if (isError) colors.destructive else colors.text,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun WelcomeAuthCard(
    state: AuthFeature.State,
    onGoogleClick: () -> Unit,
    onEmailClick: () -> Unit,
) {
    AuthHeader(
        title = stringResource(R.string.auth_welcome_title),
        subtitle = stringResource(R.string.auth_welcome_subtitle),
    )
    Spacer(Modifier.height(4.dp))
    InlineCardMessage(state.bannerError, state.bannerInfo)

    OpenCodePrimaryButton(
        onClick = onGoogleClick,
        enabled = !state.anyBusy,
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (state.isGoogleBusy) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
            )
        } else {
            Text(stringResource(R.string.auth_continue_google))
        }
    }

    OpenCodeSecondaryButton(
        text = stringResource(R.string.auth_continue_email),
        onClick = onEmailClick,
        enabled = !state.anyBusy,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun LoginCard(
    state: AuthFeature.State,
    store: StoreOf<AuthFeature.State, AuthFeature.Action>,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    AuthHeader(title = stringResource(R.string.auth_login_title))
    InlineCardMessage(state.bannerError, state.bannerInfo)

    OpenCodeTextField(
        value = state.email,
        onValueChange = { store.send(AuthFeature.Action.EmailChanged(it)) },
        label = stringResource(R.string.auth_field_email),
        placeholder = stringResource(R.string.auth_field_email_placeholder),
        enabled = !state.anyBusy,
        isError = state.emailError != null,
        supportingText = state.emailError,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
        modifier = Modifier.fillMaxWidth(),
    )

    PasswordField(
        value = state.password,
        label = stringResource(R.string.auth_field_password),
        visible = state.passwordVisible,
        enabled = !state.anyBusy,
        error = state.passwordError,
        onValueChange = { store.send(AuthFeature.Action.PasswordChanged(it)) },
        onToggleVisible = { store.send(AuthFeature.Action.TogglePasswordVisibility) },
        onDone = {
            keyboard?.hide()
            store.send(AuthFeature.Action.LoginSubmitted)
        },
    )

    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Text(
            text = stringResource(R.string.auth_forgot_password_link),
            style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .clickable(enabled = !state.anyBusy) {
                    store.send(AuthFeature.Action.Navigate(AuthScreen.ForgotPassword))
                }
                .padding(vertical = 4.dp),
        )
    }

    LoadingPrimaryButton(
        text = stringResource(R.string.auth_login_button),
        loading = state.isBusy,
        enabled = !state.anyBusy,
        onClick = {
            keyboard?.hide()
            store.send(AuthFeature.Action.LoginSubmitted)
        },
    )

    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        TextButton(
            enabled = !state.anyBusy,
            onClick = { store.send(AuthFeature.Action.Navigate(AuthScreen.Signup)) },
        ) {
            Text(stringResource(R.string.auth_create_account_link))
        }
    }
}

@Composable
private fun SignupCard(
    state: AuthFeature.State,
    store: StoreOf<AuthFeature.State, AuthFeature.Action>,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    AuthHeader(title = stringResource(R.string.auth_signup_title))
    InlineCardMessage(state.bannerError, state.bannerInfo)

    OpenCodeTextField(
        value = state.name,
        onValueChange = { store.send(AuthFeature.Action.NameChanged(it)) },
        label = stringResource(R.string.auth_field_name),
        placeholder = stringResource(R.string.auth_field_name_placeholder),
        enabled = !state.anyBusy,
        isError = state.nameError != null,
        supportingText = state.nameError,
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Words,
            imeAction = ImeAction.Next,
        ),
        modifier = Modifier.fillMaxWidth(),
    )

    OpenCodeTextField(
        value = state.email,
        onValueChange = { store.send(AuthFeature.Action.EmailChanged(it)) },
        label = stringResource(R.string.auth_field_email),
        placeholder = stringResource(R.string.auth_field_email_placeholder),
        enabled = !state.anyBusy,
        isError = state.emailError != null,
        supportingText = state.emailError,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
        modifier = Modifier.fillMaxWidth(),
    )

    PasswordField(
        value = state.password,
        label = stringResource(R.string.auth_field_password),
        visible = state.passwordVisible,
        enabled = !state.anyBusy,
        error = state.passwordError,
        onValueChange = { store.send(AuthFeature.Action.PasswordChanged(it)) },
        onToggleVisible = { store.send(AuthFeature.Action.TogglePasswordVisibility) },
        onDone = {
            keyboard?.hide()
            store.send(AuthFeature.Action.SignupSubmitted)
        },
    )

    LoadingPrimaryButton(
        text = stringResource(R.string.auth_signup_button),
        loading = state.isBusy,
        enabled = !state.anyBusy,
        onClick = {
            keyboard?.hide()
            store.send(AuthFeature.Action.SignupSubmitted)
        },
    )

    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        TextButton(
            enabled = !state.anyBusy,
            onClick = { store.send(AuthFeature.Action.Navigate(AuthScreen.Login)) },
        ) {
            Text(stringResource(R.string.auth_already_have_account_link))
        }
    }
}

@Composable
private fun ForgotPasswordCard(
    state: AuthFeature.State,
    store: StoreOf<AuthFeature.State, AuthFeature.Action>,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    AuthHeader(
        title = stringResource(R.string.auth_forgot_title),
        subtitle = stringResource(R.string.auth_forgot_subtitle),
    )
    InlineCardMessage(state.bannerError, state.bannerInfo)

    OpenCodeTextField(
        value = state.email,
        onValueChange = { store.send(AuthFeature.Action.EmailChanged(it)) },
        label = stringResource(R.string.auth_field_email),
        placeholder = stringResource(R.string.auth_field_email_placeholder),
        enabled = !state.anyBusy,
        isError = state.emailError != null,
        supportingText = state.emailError,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = {
            keyboard?.hide()
            store.send(AuthFeature.Action.ForgotPasswordSubmitted)
        }),
        modifier = Modifier.fillMaxWidth(),
    )

    LoadingPrimaryButton(
        text = stringResource(R.string.auth_forgot_button),
        loading = state.isBusy,
        enabled = !state.anyBusy,
        onClick = {
            keyboard?.hide()
            store.send(AuthFeature.Action.ForgotPasswordSubmitted)
        },
    )

    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        TextButton(
            enabled = !state.anyBusy,
            onClick = { store.send(AuthFeature.Action.Navigate(AuthScreen.Login)) },
        ) {
            Text(stringResource(R.string.auth_back_to_login))
        }
    }
}

@Composable
private fun EmailVerificationCard(
    state: AuthFeature.State,
    store: StoreOf<AuthFeature.State, AuthFeature.Action>,
) {
    AuthHeader(
        title = stringResource(R.string.auth_verify_title),
        subtitle = stringResource(R.string.auth_verify_subtitle, state.email),
    )
    InlineCardMessage(state.bannerError, state.bannerInfo)

    val resendLabel = if (state.resendCooldownSeconds > 0) {
        stringResource(R.string.auth_verify_resend_cooldown, state.resendCooldownSeconds)
    } else {
        stringResource(R.string.auth_verify_resend_button)
    }

    LoadingPrimaryButton(
        text = resendLabel,
        loading = state.isBusy,
        enabled = !state.anyBusy && state.resendCooldownSeconds == 0,
        onClick = { store.send(AuthFeature.Action.ResendVerificationTapped) },
    )

    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        TextButton(
            enabled = !state.anyBusy,
            onClick = { store.send(AuthFeature.Action.SignOutFromVerificationTapped) },
        ) {
            Text(stringResource(R.string.auth_use_other_account))
        }
    }
}

@Composable
private fun SetNewPasswordCard(
    state: AuthFeature.State,
    store: StoreOf<AuthFeature.State, AuthFeature.Action>,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    AuthHeader(
        title = stringResource(R.string.auth_new_password_title),
        subtitle = stringResource(R.string.auth_new_password_subtitle),
    )
    InlineCardMessage(state.bannerError, state.bannerInfo)

    PasswordField(
        value = state.newPassword,
        label = stringResource(R.string.auth_new_password_label),
        visible = state.passwordVisible,
        enabled = !state.anyBusy,
        error = state.passwordError,
        onValueChange = { store.send(AuthFeature.Action.NewPasswordChanged(it)) },
        onToggleVisible = { store.send(AuthFeature.Action.TogglePasswordVisibility) },
        onDone = {
            keyboard?.hide()
            store.send(AuthFeature.Action.ConfirmNewPasswordSubmitted)
        },
    )

    LoadingPrimaryButton(
        text = stringResource(R.string.auth_new_password_button),
        loading = state.isBusy,
        enabled = !state.anyBusy,
        onClick = {
            keyboard?.hide()
            store.send(AuthFeature.Action.ConfirmNewPasswordSubmitted)
        },
    )

    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        TextButton(
            enabled = !state.anyBusy,
            onClick = { store.send(AuthFeature.Action.ActionCompleteDismissed) },
        ) {
            Text(stringResource(R.string.auth_back_to_login))
        }
    }
}

@Composable
private fun ActionCompleteCard(
    state: AuthFeature.State,
    store: StoreOf<AuthFeature.State, AuthFeature.Action>,
) {
    AuthHeader(
        title = state.actionTitle ?: stringResource(R.string.auth_email_verified_title),
        subtitle = state.actionMessage ?: stringResource(R.string.auth_email_verified_message),
    )
    OpenCodePrimaryButton(
        onClick = { store.send(AuthFeature.Action.ActionCompleteDismissed) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.auth_login_button))
    }
}

@Composable
private fun LinkExpiredCard(
    state: AuthFeature.State,
    store: StoreOf<AuthFeature.State, AuthFeature.Action>,
) {
    AuthHeader(
        title = stringResource(R.string.auth_link_expired_title),
        subtitle = stringResource(R.string.auth_link_expired_message),
    )
    InlineCardMessage(state.bannerError, null)
    OpenCodePrimaryButton(
        onClick = { store.send(AuthFeature.Action.Navigate(AuthScreen.Welcome)) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.auth_link_expired_button))
    }
}

@Composable
private fun PasswordField(
    value: String,
    label: String,
    visible: Boolean,
    enabled: Boolean,
    error: String?,
    onValueChange: (String) -> Unit,
    onToggleVisible: () -> Unit,
    onDone: () -> Unit,
) {
    OpenCodeTextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        placeholder = stringResource(R.string.auth_field_password_placeholder),
        enabled = enabled,
        isError = error != null,
        supportingText = error,
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        trailingIcon = {
            OpenCodeIconButton(
                symbol = if (visible) SFSymbol.EyeSlash else SFSymbol.Eye,
                contentDescription = stringResource(if (visible) R.string.auth_hide_password else R.string.auth_show_password),
                onClick = onToggleVisible,
                style = OpenCodeIconButtonStyle.Standard,
            )
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun LoadingPrimaryButton(
    text: String,
    loading: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    OpenCodePrimaryButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
            )
        } else {
            Text(text, style = MaterialTheme.typography.labelLarge)
        }
    }
}
