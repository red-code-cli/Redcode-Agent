package ai.opencode.app.auth

import ai.opencode.core.auth.AuthClient
import ai.opencode.core.auth.AuthState
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import ai.opencode.core.store.cancellable
import android.util.Patterns
import kotlinx.coroutines.delay

enum class AuthScreen {
    Welcome,
    Login,
    Signup,
    ForgotPassword,
    EmailVerification,
    SetNewPassword,
    ActionComplete,
    LinkExpired,
}

class AuthFeature : Reducer<AuthFeature.State, AuthFeature.Action> {

    private object CooldownTimerId

    data class State(
        val screen: AuthScreen = AuthScreen.Welcome,
        val name: String = "",
        val email: String = "",
        val password: String = "",
        val newPassword: String = "",
        val oobCode: String = "",
        val passwordVisible: Boolean = false,
        val nameError: String? = null,
        val emailError: String? = null,
        val passwordError: String? = null,
        val bannerError: String? = null,
        val bannerInfo: String? = null,
        val actionTitle: String? = null,
        val actionMessage: String? = null,
        val resetEmailSent: Boolean = false,
        val resendCooldownSeconds: Int = 0,
        val isBusy: Boolean = false,
        val isGoogleBusy: Boolean = false,
    ) {
        val anyBusy: Boolean get() = isBusy || isGoogleBusy
        val isHandlingExternalAction: Boolean
            get() = screen == AuthScreen.SetNewPassword ||
                screen == AuthScreen.ActionComplete ||
                screen == AuthScreen.LinkExpired
    }

    sealed interface Action {
        data class SyncAuthState(val authState: AuthState) : Action
        data class Navigate(val screen: AuthScreen) : Action
        data class NameChanged(val value: String) : Action
        data class EmailChanged(val value: String) : Action
        data class PasswordChanged(val value: String) : Action
        data class NewPasswordChanged(val value: String) : Action
        data object TogglePasswordVisibility : Action
        data class GoogleContinueTapped(val activityContext: Any) : Action
        data object LoginSubmitted : Action
        data object SignupSubmitted : Action
        data object ForgotPasswordSubmitted : Action
        data object CheckVerifiedTapped : Action
        data object ResendVerificationTapped : Action
        data object CooldownTick : Action
        data object SignOutFromVerificationTapped : Action
        data class HandleAuthActionLink(val mode: String, val oobCode: String) : Action
        data object ConfirmNewPasswordSubmitted : Action
        data object ActionCompleteDismissed : Action
        data class AuthFinished(
            val errorMessage: String? = null,
            val infoMessage: String? = null,
            val nextScreen: AuthScreen? = null,
            val actionTitle: String? = null,
            val actionMessage: String? = null,
            val oobCode: String? = null,
            val startCooldown: Boolean = false,
        ) : Action
    }

    override fun reduce(state: State, action: Action): Reduced<State, Action> = when (action) {
        is Action.SyncAuthState -> {
            if (state.isHandlingExternalAction) {
                Reduced(state)
            } else {
                when (action.authState) {
                    is AuthState.NeedsEmailVerification -> Reduced(
                        state.copy(
                            screen = AuthScreen.EmailVerification,
                            email = action.authState.user.email.ifBlank { state.email },
                            isBusy = false,
                            isGoogleBusy = false,
                        ),
                    )
                    AuthState.SignedOut -> {
                        val nextScreen = if (state.screen == AuthScreen.EmailVerification) AuthScreen.Welcome else state.screen
                        Reduced(state.copy(screen = nextScreen))
                    }
                    else -> Reduced(state)
                }
            }
        }

        is Action.Navigate -> {
            if (state.anyBusy) return Reduced(state)
            Reduced(
                state.copy(
                    screen = action.screen,
                    nameError = null,
                    emailError = null,
                    passwordError = null,
                    bannerError = null,
                    bannerInfo = null,
                    actionTitle = null,
                    actionMessage = null,
                    resetEmailSent = false,
                ),
            )
        }

        is Action.NameChanged -> Reduced(state.copy(name = action.value, nameError = null, bannerError = null))
        is Action.EmailChanged -> Reduced(state.copy(email = action.value, emailError = null, bannerError = null))
        is Action.PasswordChanged -> Reduced(state.copy(password = action.value, passwordError = null, bannerError = null))
        is Action.NewPasswordChanged -> Reduced(state.copy(newPassword = action.value, passwordError = null, bannerError = null))
        Action.TogglePasswordVisibility -> Reduced(state.copy(passwordVisible = !state.passwordVisible))

        is Action.GoogleContinueTapped -> {
            if (state.anyBusy) return Reduced(state)
            Reduced(
                state.copy(isGoogleBusy = true, bannerError = null, bannerInfo = null),
                Effect.run { send ->
                    dependency(HapticsClient).play(Haptic.tap)
                    val res = dependency(AuthClient).signInWithGoogle(action.activityContext)
                    res.fold(
                        onSuccess = {
                            dependency(HapticsClient).play(Haptic.success)
                            send(Action.AuthFinished())
                        },
                        onFailure = { err ->
                            val mapped = AuthErrorMapper.mapGoogle(err)
                            if (mapped.isSilentCancel) {
                                send(Action.AuthFinished())
                            } else {
                                dependency(HapticsClient).play(Haptic.error)
                                send(Action.AuthFinished(errorMessage = mapped.message))
                            }
                        },
                    )
                },
            )
        }

        Action.LoginSubmitted -> {
            if (state.anyBusy) return Reduced(state)
            val emailErr = validateEmail(state.email)
            val passErr = validatePassword(state.password)
            if (emailErr != null || passErr != null) {
                return Reduced(state.copy(emailError = emailErr, passwordError = passErr))
            }
            val email = state.email.trim()
            val password = state.password
            Reduced(
                state.copy(isBusy = true, bannerError = null, bannerInfo = null),
                Effect.run { send ->
                    dependency(HapticsClient).play(Haptic.tap)
                    val res = dependency(AuthClient).signInWithEmail(email, password)
                    res.fold(
                        onSuccess = { user ->
                            dependency(HapticsClient).play(Haptic.success)
                            val next = if (!user.isEmailVerified && !user.isGoogleUser) {
                                AuthScreen.EmailVerification
                            } else {
                                null
                            }
                            send(Action.AuthFinished(nextScreen = next))
                        },
                        onFailure = { err ->
                            dependency(HapticsClient).play(Haptic.error)
                            send(Action.AuthFinished(errorMessage = AuthErrorMapper.map(err).message))
                        },
                    )
                },
            )
        }

        Action.SignupSubmitted -> {
            if (state.anyBusy) return Reduced(state)
            val nameErr = if (state.name.trim().isEmpty()) "Enter your name." else null
            val emailErr = validateEmail(state.email)
            val passErr = validatePassword(state.password)
            if (nameErr != null || emailErr != null || passErr != null) {
                return Reduced(state.copy(nameError = nameErr, emailError = emailErr, passwordError = passErr))
            }
            val name = state.name.trim()
            val email = state.email.trim()
            val password = state.password
            Reduced(
                state.copy(isBusy = true, bannerError = null, bannerInfo = null),
                Effect.run { send ->
                    dependency(HapticsClient).play(Haptic.tap)
                    val res = dependency(AuthClient).signUpWithEmail(name, email, password)
                    res.fold(
                        onSuccess = { user ->
                            dependency(HapticsClient).play(Haptic.success)
                            val next = if (!user.isEmailVerified) AuthScreen.EmailVerification else null
                            send(
                                Action.AuthFinished(
                                    infoMessage = if (!user.isEmailVerified) "Verification email sent. Check your inbox." else null,
                                    nextScreen = next,
                                    startCooldown = !user.isEmailVerified,
                                ),
                            )
                        },
                        onFailure = { err ->
                            dependency(HapticsClient).play(Haptic.error)
                            send(Action.AuthFinished(errorMessage = AuthErrorMapper.map(err).message))
                        },
                    )
                },
            )
        }

        Action.ForgotPasswordSubmitted -> {
            if (state.anyBusy) return Reduced(state)
            val emailErr = validateEmail(state.email)
            if (emailErr != null) {
                return Reduced(state.copy(emailError = emailErr))
            }
            val email = state.email.trim()
            Reduced(
                state.copy(isBusy = true, bannerError = null, bannerInfo = null),
                Effect.run { send ->
                    dependency(HapticsClient).play(Haptic.tap)
                    val res = dependency(AuthClient).sendPasswordReset(email)
                    res.fold(
                        onSuccess = {
                            dependency(HapticsClient).play(Haptic.success)
                            send(Action.AuthFinished(infoMessage = "Reset link sent. Check your inbox."))
                        },
                        onFailure = { err ->
                            dependency(HapticsClient).play(Haptic.error)
                            send(Action.AuthFinished(errorMessage = AuthErrorMapper.map(err).message))
                        },
                    )
                },
            )
        }

        Action.CheckVerifiedTapped -> {
            if (state.anyBusy) return Reduced(state)
            Reduced(
                state.copy(isBusy = true, bannerError = null, bannerInfo = null),
                Effect.run { send ->
                    val res = dependency(AuthClient).reloadAndCheckEmailVerified()
                    res.fold(
                        onSuccess = { verified ->
                            if (verified) {
                                dependency(HapticsClient).play(Haptic.success)
                                send(Action.AuthFinished())
                            } else {
                                dependency(HapticsClient).play(Haptic.warning)
                                send(Action.AuthFinished(errorMessage = "Your email is not verified yet. Check your inbox."))
                            }
                        },
                        onFailure = { err ->
                            dependency(HapticsClient).play(Haptic.error)
                            send(Action.AuthFinished(errorMessage = AuthErrorMapper.map(err).message))
                        },
                    )
                },
            )
        }

        Action.ResendVerificationTapped -> {
            if (state.anyBusy || state.resendCooldownSeconds > 0) return Reduced(state)
            Reduced(
                state.copy(isBusy = true, bannerError = null, bannerInfo = null),
                Effect.run { send ->
                    val res = dependency(AuthClient).resendVerificationEmail()
                    res.fold(
                        onSuccess = {
                            dependency(HapticsClient).play(Haptic.success)
                            send(
                                Action.AuthFinished(
                                    infoMessage = "Email sent. Check your inbox.",
                                    startCooldown = true,
                                ),
                            )
                        },
                        onFailure = { err ->
                            dependency(HapticsClient).play(Haptic.error)
                            send(Action.AuthFinished(errorMessage = AuthErrorMapper.map(err).message))
                        },
                    )
                },
            )
        }

        Action.CooldownTick -> {
            val next = (state.resendCooldownSeconds - 1).coerceAtLeast(0)
            Reduced(state.copy(resendCooldownSeconds = next))
        }

        Action.SignOutFromVerificationTapped -> {
            if (state.anyBusy) return Reduced(state)
            Reduced(
                state.copy(isBusy = true, bannerError = null, bannerInfo = null, resendCooldownSeconds = 0),
                Effect.merge(
                    Effect.cancel(CooldownTimerId),
                    Effect.run { send ->
                        dependency(AuthClient).signOut()
                        send(Action.AuthFinished(nextScreen = AuthScreen.Welcome))
                    },
                ),
            )
        }

        is Action.HandleAuthActionLink -> {
            val mode = action.mode.trim()
            val code = action.oobCode.trim()
            if (code.isEmpty()) {
                return Reduced(state.copy(screen = AuthScreen.LinkExpired, bannerError = null, bannerInfo = null))
            }
            when (mode) {
                "verifyEmail" -> Reduced(
                    state.copy(isBusy = true, bannerError = null, bannerInfo = null),
                    Effect.run { send ->
                        val auth = dependency(AuthClient)
                        val res = auth.applyAuthActionCode(code)
                        res.fold(
                            onSuccess = {
                                dependency(HapticsClient).play(Haptic.success)
                                val authedNow = auth.state.value is AuthState.Authenticated
                                if (authedNow) {
                                    send(Action.AuthFinished(nextScreen = AuthScreen.Welcome))
                                } else {
                                    send(
                                        Action.AuthFinished(
                                            nextScreen = AuthScreen.ActionComplete,
                                            actionTitle = "Email verified",
                                            actionMessage = "Your email address is verified. Log in to continue.",
                                        ),
                                    )
                                }
                            },
                            onFailure = { err ->
                                dependency(HapticsClient).play(Haptic.error)
                                send(
                                    Action.AuthFinished(
                                        nextScreen = AuthScreen.LinkExpired,
                                        errorMessage = AuthErrorMapper.map(err).message,
                                    ),
                                )
                            },
                        )
                    },
                )
                "recoverEmail" -> Reduced(
                    state.copy(isBusy = true, bannerError = null, bannerInfo = null),
                    Effect.run { send ->
                        val res = dependency(AuthClient).applyAuthActionCode(code)
                        res.fold(
                            onSuccess = {
                                dependency(HapticsClient).play(Haptic.success)
                                send(
                                    Action.AuthFinished(
                                        nextScreen = AuthScreen.ActionComplete,
                                        actionTitle = "Email address restored",
                                        actionMessage = "Your previous sign-in email has been restored.",
                                    ),
                                )
                            },
                            onFailure = { err ->
                                dependency(HapticsClient).play(Haptic.error)
                                send(
                                    Action.AuthFinished(
                                        nextScreen = AuthScreen.LinkExpired,
                                        errorMessage = AuthErrorMapper.map(err).message,
                                    ),
                                )
                            },
                        )
                    },
                )
                "resetPassword" -> Reduced(
                    state.copy(isBusy = true, bannerError = null, bannerInfo = null),
                    Effect.run { send ->
                        val res = dependency(AuthClient).verifyPasswordResetCode(code)
                        res.fold(
                            onSuccess = {
                                send(
                                    Action.AuthFinished(
                                        nextScreen = AuthScreen.SetNewPassword,
                                        oobCode = code,
                                    ),
                                )
                            },
                            onFailure = { err ->
                                dependency(HapticsClient).play(Haptic.error)
                                send(
                                    Action.AuthFinished(
                                        nextScreen = AuthScreen.LinkExpired,
                                        errorMessage = AuthErrorMapper.map(err).message,
                                    ),
                                )
                            },
                        )
                    },
                )
                else -> Reduced(state.copy(screen = AuthScreen.LinkExpired, bannerError = null, bannerInfo = null))
            }
        }

        Action.ConfirmNewPasswordSubmitted -> {
            if (state.anyBusy) return Reduced(state)
            val passErr = validatePassword(state.newPassword)
            if (passErr != null) {
                return Reduced(state.copy(passwordError = passErr))
            }
            val code = state.oobCode
            val password = state.newPassword
            Reduced(
                state.copy(isBusy = true, bannerError = null, bannerInfo = null),
                Effect.run { send ->
                    dependency(HapticsClient).play(Haptic.tap)
                    val res = dependency(AuthClient).confirmPasswordReset(code, password)
                    res.fold(
                        onSuccess = {
                            dependency(HapticsClient).play(Haptic.success)
                            send(
                                Action.AuthFinished(
                                    nextScreen = AuthScreen.ActionComplete,
                                    actionTitle = "Password updated",
                                    actionMessage = "Your password has been updated. Log in to continue.",
                                ),
                            )
                        },
                        onFailure = { err ->
                            dependency(HapticsClient).play(Haptic.error)
                            val mapped = AuthErrorMapper.map(err)
                            send(
                                Action.AuthFinished(
                                    nextScreen = if (mapped.isExpiredLink) AuthScreen.LinkExpired else null,
                                    errorMessage = mapped.message,
                                ),
                            )
                        },
                    )
                },
            )
        }

        Action.ActionCompleteDismissed -> Reduced(
            state.copy(
                screen = AuthScreen.Login,
                newPassword = "",
                oobCode = "",
                bannerError = null,
                bannerInfo = null,
                actionTitle = null,
                actionMessage = null,
            ),
        )

        is Action.AuthFinished -> {
            val nextState = state.copy(
                isBusy = false,
                isGoogleBusy = false,
                bannerError = action.errorMessage,
                bannerInfo = action.infoMessage,
                resetEmailSent = action.infoMessage != null && state.screen == AuthScreen.ForgotPassword,
                screen = action.nextScreen ?: state.screen,
                actionTitle = action.actionTitle ?: state.actionTitle,
                actionMessage = action.actionMessage ?: state.actionMessage,
                oobCode = action.oobCode ?: state.oobCode,
                resendCooldownSeconds = if (action.startCooldown) RESEND_COOLDOWN_SECONDS else state.resendCooldownSeconds,
            )
            if (action.startCooldown) {
                Reduced(
                    nextState,
                    Effect.run { send ->
                        repeat(RESEND_COOLDOWN_SECONDS) {
                            delay(1_000L)
                            send(Action.CooldownTick)
                        }
                    }.cancellable(CooldownTimerId, cancelInFlight = true),
                )
            } else {
                Reduced(nextState)
            }
        }
    }

    private fun validateEmail(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "Enter your email address."
        val isEmail = runCatching { Patterns.EMAIL_ADDRESS?.matcher(trimmed)?.matches() }.getOrNull()
            ?: EMAIL_FALLBACK_REGEX.matches(trimmed)
        return if (isEmail) null else "Enter a valid email address."
    }

    private fun validatePassword(raw: String): String? {
        if (raw.length < 8) return "Password must be at least 8 characters."
        return null
    }

    companion object {
        const val RESEND_COOLDOWN_SECONDS = 60
        private val EMAIL_FALLBACK_REGEX = Regex("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
    }
}
