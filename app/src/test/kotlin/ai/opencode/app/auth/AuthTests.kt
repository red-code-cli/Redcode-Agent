package ai.opencode.app.auth

import ai.opencode.core.auth.AuthClient
import ai.opencode.core.auth.AuthState
import ai.opencode.core.auth.AuthUser
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.firebase.auth.FirebaseAuthInvalidUserException
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AuthTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun errorMapperReturnsFriendlyEnglishMessagesWithoutRawFirebaseErrors() {
        val net = AuthErrorMapper.map(FirebaseNetworkException("raw network stack"))
        assertEquals("Check your internet connection.", net.message)

        val invalidCred = AuthErrorMapper.map(FirebaseAuthInvalidCredentialsException("ERROR_WRONG_PASSWORD", "raw firebase msg"))
        assertEquals("Incorrect email or password.", invalidCred.message)

        val noUser = AuthErrorMapper.map(FirebaseAuthInvalidUserException("ERROR_USER_NOT_FOUND", "raw msg"))
        assertEquals("No account found with this email.", noUser.message)

        val collision = AuthErrorMapper.map(FirebaseAuthUserCollisionException("ERROR_EMAIL_ALREADY_IN_USE", "raw firebase msg"))
        assertEquals("This email is already registered.", collision.message)

        val googleErr = AuthErrorMapper.mapGoogle(IllegalStateException("raw credential error"))
        assertEquals("Google sign-in failed. Please try again.", googleErr.message)
    }

    @Test
    fun signupValidatesInputsAndTransitionsToEmailVerification() = runTest {
        val authFlow = MutableStateFlow<AuthState>(AuthState.SignedOut)
        val unverifiedUser = AuthUser(
            uid = "uid-1",
            email = "alex@example.com",
            displayName = "Alex",
            isEmailVerified = false,
            isGoogleUser = false,
        )
        val fakeAuth = object : AuthClient {
            override val state: StateFlow<AuthState> = authFlow
            override suspend fun signInWithEmail(email: String, password: String) = Result.success(unverifiedUser)
            override suspend fun signUpWithEmail(name: String, email: String, password: String): Result<AuthUser> {
                authFlow.value = AuthState.NeedsEmailVerification(unverifiedUser)
                return Result.success(unverifiedUser)
            }
            override suspend fun signInWithGoogle(activityContext: Any) = Result.success(unverifiedUser)
            override suspend fun sendPasswordReset(email: String) = Result.success(Unit)
            override suspend fun resendVerificationEmail() = Result.success(Unit)
            override suspend fun reloadAndCheckEmailVerified() = Result.success(true)
            override suspend fun getIdToken(forceRefresh: Boolean) = "tok"
            override suspend fun signOut(): Result<Unit> {
                authFlow.value = AuthState.SignedOut
                return Result.success(Unit)
            }
            override suspend fun deleteAccount() = Result.success(Unit)
        }

        val store = TestStore(
            AuthFeature.State(screen = AuthScreen.Signup),
            AuthFeature(),
            this,
        ) {
            this[AuthClient] = fakeAuth
            this[HapticsClient] = HapticsClient(play = {})
        }

        // Inline validation blocks short password (<8 chars)
        store.send(AuthFeature.Action.NameChanged("Alex")) { it.copy(name = "Alex") }
        store.send(AuthFeature.Action.EmailChanged("alex@example.com")) { it.copy(email = "alex@example.com") }
        store.send(AuthFeature.Action.PasswordChanged("short")) { it.copy(password = "short") }
        store.send(AuthFeature.Action.SignupSubmitted) {
            it.copy(passwordError = "Password must be at least 8 characters.")
        }

        store.send(AuthFeature.Action.PasswordChanged("strongpass123")) {
            it.copy(password = "strongpass123", passwordError = null)
        }
        store.send(AuthFeature.Action.SignupSubmitted) { it.copy(isBusy = true) }
        store.receive(
            AuthFeature.Action.AuthFinished(
                infoMessage = "Verification email sent. Check your inbox.",
                nextScreen = AuthScreen.EmailVerification,
                startCooldown = true,
            ),
        ) {
            it.copy(
                isBusy = false,
                bannerInfo = "Verification email sent. Check your inbox.",
                screen = AuthScreen.EmailVerification,
                resendCooldownSeconds = AuthFeature.RESEND_COOLDOWN_SECONDS,
            )
        }
        assertTrue(authFlow.value is AuthState.NeedsEmailVerification)

        // Switching accounts cancels the cooldown ticker cleanly.
        store.send(AuthFeature.Action.SignOutFromVerificationTapped) {
            it.copy(isBusy = true, bannerInfo = null, resendCooldownSeconds = 0)
        }
        store.receive(AuthFeature.Action.AuthFinished(nextScreen = AuthScreen.Welcome)) {
            it.copy(isBusy = false, screen = AuthScreen.Welcome)
        }
    }

    @Test
    fun authActionLinkHandlesVerificationAndExpiredResetCode() = runTest {
        val authFlow = MutableStateFlow<AuthState>(AuthState.SignedOut)
        val fakeAuth = object : AuthClient {
            override val state: StateFlow<AuthState> = authFlow
            override suspend fun signInWithEmail(email: String, password: String) = error("unused")
            override suspend fun signUpWithEmail(name: String, email: String, password: String) = error("unused")
            override suspend fun signInWithGoogle(activityContext: Any) = error("unused")
            override suspend fun sendPasswordReset(email: String) = Result.success(Unit)
            override suspend fun resendVerificationEmail() = Result.success(Unit)
            override suspend fun reloadAndCheckEmailVerified() = Result.success(true)
            override suspend fun getIdToken(forceRefresh: Boolean) = null
            override suspend fun signOut() = Result.success(Unit)
            override suspend fun deleteAccount() = Result.success(Unit)
            override suspend fun applyAuthActionCode(oobCode: String) = Result.success(Unit)
            override suspend fun verifyPasswordResetCode(oobCode: String): Result<String> =
                Result.failure(com.google.firebase.auth.FirebaseAuthActionCodeException("ERROR_EXPIRED_ACTION_CODE", "expired"))
        }

        val store = TestStore(
            AuthFeature.State(),
            AuthFeature(),
            this,
        ) {
            this[AuthClient] = fakeAuth
            this[HapticsClient] = HapticsClient(play = {})
        }

        store.send(AuthFeature.Action.HandleAuthActionLink("verifyEmail", "oob-123")) {
            it.copy(isBusy = true)
        }
        store.receive(
            AuthFeature.Action.AuthFinished(
                nextScreen = AuthScreen.ActionComplete,
                actionTitle = "Email verified",
                actionMessage = "Your email address is verified. Log in to continue.",
            ),
        ) {
            it.copy(
                isBusy = false,
                screen = AuthScreen.ActionComplete,
                actionTitle = "Email verified",
                actionMessage = "Your email address is verified. Log in to continue.",
            )
        }

        store.send(AuthFeature.Action.HandleAuthActionLink("resetPassword", "bad-code")) {
            it.copy(isBusy = true)
        }
        store.receive(
            AuthFeature.Action.AuthFinished(
                nextScreen = AuthScreen.LinkExpired,
                errorMessage = "This link has expired.",
            ),
        ) {
            it.copy(
                isBusy = false,
                screen = AuthScreen.LinkExpired,
                bannerError = "This link has expired.",
            )
        }
    }
}
