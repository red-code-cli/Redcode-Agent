package ai.opencode.core.auth

import ai.opencode.core.dependencies.DependencyKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class AuthUser(
    val uid: String,
    val email: String,
    val displayName: String,
    val isEmailVerified: Boolean,
    val isGoogleUser: Boolean,
    val photoUrl: String? = null,
)

class AuthRecentLoginRequiredException(cause: Throwable? = null) :
    Exception("Recent login required", cause)

sealed interface AuthState {
    data object Loading : AuthState
    data object SignedOut : AuthState
    data class NeedsEmailVerification(val user: AuthUser) : AuthState
    data class Authenticated(val user: AuthUser) : AuthState
}

/**
 * Auth & account lifecycle client installed by `:app` (`FirebaseAuthClient`).
 * Lives in `:core` so `:feature:settings`, `:server`, and `:app` stay acyclic.
 */
interface AuthClient {
    val state: StateFlow<AuthState>

    val currentUser: AuthUser?
        get() = when (val s = state.value) {
            is AuthState.Authenticated -> s.user
            is AuthState.NeedsEmailVerification -> s.user
            else -> null
        }

    val currentUid: String?
        get() = (state.value as? AuthState.Authenticated)?.user?.uid

    suspend fun signInWithEmail(email: String, password: String): Result<AuthUser>
    suspend fun signUpWithEmail(name: String, email: String, password: String): Result<AuthUser>
    suspend fun signInWithGoogle(activityContext: Any): Result<AuthUser>
    suspend fun sendPasswordReset(email: String): Result<Unit>
    suspend fun resendVerificationEmail(): Result<Unit>
    suspend fun reloadAndCheckEmailVerified(): Result<Boolean>
    suspend fun getIdToken(forceRefresh: Boolean = false): String?
    suspend fun signOut(): Result<Unit>
    suspend fun deleteAccount(): Result<Unit>
    suspend fun reauthenticateAndDeleteAccount(
        password: String? = null,
        activityContext: Any? = null,
    ): Result<Unit> = deleteAccount()
    suspend fun updateDisplayName(name: String): Result<AuthUser> =
        Result.success((currentUser ?: AuthUser("test-uid", "test@redcode.local", name, true, false)).copy(displayName = name))
    suspend fun applyAuthActionCode(oobCode: String): Result<Unit> = Result.success(Unit)
    suspend fun verifyPasswordResetCode(oobCode: String): Result<String> = Result.success("")
    suspend fun confirmPasswordReset(oobCode: String, newPassword: String): Result<Unit> = Result.success(Unit)

    companion object Key : DependencyKey<AuthClient> {
        private val testUser = AuthUser(
            uid = "test-uid",
            email = "test@redcode.local",
            displayName = "Test User",
            isEmailVerified = true,
            isGoogleUser = false,
            photoUrl = null,
        )
        private val testState = MutableStateFlow<AuthState>(AuthState.Authenticated(testUser))

        override val liveValue: AuthClient
            get() = error("AuthClient liveValue must be installed in AppDependencies")

        override val testValue: AuthClient = object : AuthClient {
            override val state: StateFlow<AuthState> = testState
            override suspend fun signInWithEmail(email: String, password: String): Result<AuthUser> = Result.success(testUser)
            override suspend fun signUpWithEmail(name: String, email: String, password: String): Result<AuthUser> = Result.success(testUser)
            override suspend fun signInWithGoogle(activityContext: Any): Result<AuthUser> = Result.success(testUser)
            override suspend fun sendPasswordReset(email: String): Result<Unit> = Result.success(Unit)
            override suspend fun resendVerificationEmail(): Result<Unit> = Result.success(Unit)
            override suspend fun reloadAndCheckEmailVerified(): Result<Boolean> = Result.success(true)
            override suspend fun getIdToken(forceRefresh: Boolean): String? = "test-id-token"
            override suspend fun signOut(): Result<Unit> = Result.success(Unit)
            override suspend fun deleteAccount(): Result<Unit> = Result.success(Unit)
        }
    }
}
