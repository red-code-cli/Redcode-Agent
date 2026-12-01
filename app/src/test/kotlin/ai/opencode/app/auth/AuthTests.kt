package ai.opencode.app.auth

import ai.opencode.core.auth.AuthClient
import ai.opencode.core.auth.AuthState
import ai.opencode.core.auth.AuthUser
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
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
    fun errorMapperReturnsFriendlyHinglishMessagesWithoutRawFirebaseErrors() {
        val net = AuthErrorMapper.map(FirebaseNetworkException("raw network stack"))
        assertEquals("Internet check karein", net.message)

        val invalidCred = AuthErrorMapper.map(FirebaseAuthInvalidCredentialsException("ERROR_WRONG_PASSWORD", "raw firebase msg"))
        assertEquals("Email ya password galat hai", invalidCred.message)

        val collision = AuthErrorMapper.map(FirebaseAuthUserCollisionException("ERROR_EMAIL_ALREADY_IN_USE", "raw firebase msg"))
        assertEquals("Ye email pehle se registered hai", collision.message)
    }

    @Test
    fun signupValidatesInputsAndTransitionsToEmailVerification() = runTest {
        val authFlow = MutableStateFlow<AuthState>(AuthState.SignedOut)
        val unverifiedUser = AuthUser(
            uid = "uid-1",
            email = "aap@example.com",
            displayName = "Aarav",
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
            override suspend fun signOut() = Result.success(Unit)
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
        store.send(AuthFeature.Action.NameChanged("Aarav")) { it.copy(name = "Aarav") }
        store.send(AuthFeature.Action.EmailChanged("aap@example.com")) { it.copy(email = "aap@example.com") }
        store.send(AuthFeature.Action.PasswordChanged("short")) { it.copy(password = "short") }
        store.send(AuthFeature.Action.SignupSubmitted) {
            it.copy(passwordError = "Password kam se kam 8 characters ka hona chahiye")
        }

        store.send(AuthFeature.Action.PasswordChanged("strongpass123")) {
            it.copy(password = "strongpass123", passwordError = null)
        }
        store.send(AuthFeature.Action.SignupSubmitted) { it.copy(isBusy = true) }
        store.receive(
            AuthFeature.Action.AuthFinished(
                infoMessage = "Verification mail bhej diya gaya hai.",
                nextScreen = AuthScreen.EmailVerification,
            ),
        ) {
            it.copy(
                isBusy = false,
                bannerInfo = "Verification mail bhej diya gaya hai.",
                screen = AuthScreen.EmailVerification,
            )
        }
        assertTrue(authFlow.value is AuthState.NeedsEmailVerification)
    }
}
