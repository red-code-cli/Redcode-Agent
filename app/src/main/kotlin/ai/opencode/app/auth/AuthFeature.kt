package ai.opencode.app.auth

import ai.opencode.core.auth.AuthClient
import ai.opencode.core.auth.AuthState
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.haptics.Haptic
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.Effect
import ai.opencode.core.store.Reduced
import ai.opencode.core.store.Reducer
import android.util.Patterns

enum class AuthScreen {
    Welcome,
    Login,
    Signup,
    ForgotPassword,
    EmailVerification,
}

class AuthFeature : Reducer<AuthFeature.State, AuthFeature.Action> {

    data class State(
        val screen: AuthScreen = AuthScreen.Welcome,
        val name: String = "",
        val email: String = "",
        val password: String = "",
        val passwordVisible: Boolean = false,
        val nameError: String? = null,
        val emailError: String? = null,
        val passwordError: String? = null,
        val bannerError: String? = null,
        val bannerInfo: String? = null,
        val resetEmailSent: Boolean = false,
        val isBusy: Boolean = false,
        val isGoogleBusy: Boolean = false,
    ) {
        val anyBusy: Boolean get() = isBusy || isGoogleBusy
    }

    sealed interface Action {
        data class SyncAuthState(val authState: AuthState) : Action
        data class Navigate(val screen: AuthScreen) : Action
        data class NameChanged(val value: String) : Action
        data class EmailChanged(val value: String) : Action
        data class PasswordChanged(val value: String) : Action
        data object TogglePasswordVisibility : Action
        data class GoogleContinueTapped(val activityContext: Any) : Action
        data object LoginSubmitted : Action
        data object SignupSubmitted : Action
        data object ForgotPasswordSubmitted : Action
        data object CheckVerifiedTapped : Action
        data object ResendVerificationTapped : Action
        data object SignOutFromVerificationTapped : Action
        data class AuthFinished(val errorMessage: String? = null, val infoMessage: String? = null, val nextScreen: AuthScreen? = null) : Action
    }

    override fun reduce(state: State, action: Action): Reduced<State, Action> = when (action) {
        is Action.SyncAuthState -> {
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
                    resetEmailSent = false,
                ),
            )
        }

        is Action.NameChanged -> Reduced(state.copy(name = action.value, nameError = null, bannerError = null))
        is Action.EmailChanged -> Reduced(state.copy(email = action.value, emailError = null, bannerError = null))
        is Action.PasswordChanged -> Reduced(state.copy(password = action.value, passwordError = null, bannerError = null))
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
                            val mapped = AuthErrorMapper.map(err)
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
                            val next = if (!user.isEmailVerified) AuthScreen.EmailVerification else null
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
            val nameErr = if (state.name.trim().isEmpty()) "Apna naam daalein" else null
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
                                    infoMessage = if (!user.isEmailVerified) "Verification mail bhej diya gaya hai." else null,
                                    nextScreen = next,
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
                            send(Action.AuthFinished(infoMessage = "Password reset link aapke email par bhej diya gaya hai."))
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
                                send(Action.AuthFinished(errorMessage = "Abhi email verify nahi hua hai. Apna inbox ya spam check karein."))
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
            if (state.anyBusy) return Reduced(state)
            Reduced(
                state.copy(isBusy = true, bannerError = null, bannerInfo = null),
                Effect.run { send ->
                    val res = dependency(AuthClient).resendVerificationEmail()
                    res.fold(
                        onSuccess = {
                            dependency(HapticsClient).play(Haptic.success)
                            send(Action.AuthFinished(infoMessage = "Verification email dobara bhej diya gaya hai."))
                        },
                        onFailure = { err ->
                            dependency(HapticsClient).play(Haptic.error)
                            send(Action.AuthFinished(errorMessage = AuthErrorMapper.map(err).message))
                        },
                    )
                },
            )
        }

        Action.SignOutFromVerificationTapped -> {
            if (state.anyBusy) return Reduced(state)
            Reduced(
                state.copy(isBusy = true, bannerError = null, bannerInfo = null),
                Effect.run { send ->
                    dependency(AuthClient).signOut()
                    send(Action.AuthFinished(nextScreen = AuthScreen.Welcome))
                },
            )
        }

        is Action.AuthFinished -> Reduced(
            state.copy(
                isBusy = false,
                isGoogleBusy = false,
                bannerError = action.errorMessage,
                bannerInfo = action.infoMessage,
                resetEmailSent = action.infoMessage != null && state.screen == AuthScreen.ForgotPassword,
                screen = action.nextScreen ?: state.screen,
            ),
        )
    }

    private fun validateEmail(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "Apna email daalein"
        val isEmail = runCatching { Patterns.EMAIL_ADDRESS?.matcher(trimmed)?.matches() }.getOrNull()
            ?: EMAIL_FALLBACK_REGEX.matches(trimmed)
        return if (isEmail) null else "Sahi email address daalein"
    }

    private fun validatePassword(raw: String): String? {
        if (raw.length < 8) return "Password kam se kam 8 characters ka hona chahiye"
        return null
    }

    companion object {
        private val EMAIL_FALLBACK_REGEX = Regex("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
    }
}
