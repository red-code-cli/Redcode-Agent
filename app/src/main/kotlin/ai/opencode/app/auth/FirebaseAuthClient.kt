package ai.opencode.app.auth

import ai.opencode.app.connectors.UniversalConnectorManager
import ai.opencode.app.runtime.LocalRuntimeClient
import ai.opencode.app.runtime.UserDataPaths
import ai.opencode.core.auth.AuthClient
import ai.opencode.core.auth.AuthState
import ai.opencode.core.auth.AuthUser
import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.server.connectors.ConnectorMarketplaceClient
import android.content.Context
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.UserProfileChangeRequest
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

class FirebaseAuthClient(
    private val contextProvider: () -> Context = { dependency(AppContext) },
) : AuthClient {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val auth: FirebaseAuth?
        get() = runCatching {
            val ctx = contextProvider()
            if (FirebaseApp.getApps(ctx).isEmpty()) {
                FirebaseApp.initializeApp(ctx)
            }
            FirebaseAuth.getInstance()
        }.getOrNull()

    private val firestore: FirebaseFirestore?
        get() = runCatching { FirebaseFirestore.getInstance() }.getOrNull()

    private val _state = MutableStateFlow(initialAuthState())
    override val state: StateFlow<AuthState> = _state.asStateFlow()

    init {
        runCatching {
            auth?.addAuthStateListener { firebaseAuth ->
                val mapped = mapUserState(firebaseAuth.currentUser)
                _state.value = mapped
            }
        }
    }

    private fun initialAuthState(): AuthState =
        runCatching { mapUserState(auth?.currentUser) }.getOrDefault(AuthState.SignedOut)

    private fun mapUserState(user: FirebaseUser?): AuthState {
        if (user == null) return AuthState.SignedOut
        val authUser = user.toAuthUser()
        return if (authUser.isGoogleUser || authUser.isEmailVerified) {
            AuthState.Authenticated(authUser)
        } else {
            AuthState.NeedsEmailVerification(authUser)
        }
    }

    private fun FirebaseUser.toAuthUser(): AuthUser {
        val isGoogle = providerData.any { it.providerId == GoogleAuthProvider.PROVIDER_ID }
        return AuthUser(
            uid = uid,
            email = email.orEmpty(),
            displayName = displayName.orEmpty().ifBlank { email?.substringBefore('@').orEmpty() },
            isEmailVerified = isEmailVerified || isGoogle,
            isGoogleUser = isGoogle,
        )
    }

    override suspend fun signInWithEmail(email: String, password: String): Result<AuthUser> = withContext(Dispatchers.IO) {
        runCatching {
            val firebaseAuth = auth ?: error("FirebaseAuth unavailable")
            val result = firebaseAuth.signInWithEmailAndPassword(email.trim(), password).await()
            val user = result.user ?: error("No user returned")
            user.reload().await()
            val mapped = user.toAuthUser()
            _state.value = mapUserState(user)
            if (mapped.isEmailVerified) {
                ensureFirestoreProfile(mapped)
            }
            mapped
        }.onFailure { err ->
            AppLog.app.error { "email sign-in failed: ${err.javaClass.simpleName}" }
        }
    }

    override suspend fun signUpWithEmail(name: String, email: String, password: String): Result<AuthUser> = withContext(Dispatchers.IO) {
        runCatching {
            val firebaseAuth = auth ?: error("FirebaseAuth unavailable")
            val cleanName = name.trim()
            val cleanEmail = email.trim()
            val result = firebaseAuth.createUserWithEmailAndPassword(cleanEmail, password).await()
            val user = result.user ?: error("No user returned")
            if (cleanName.isNotEmpty()) {
                val profileUpdate = UserProfileChangeRequest.Builder()
                    .setDisplayName(cleanName)
                    .build()
                runCatching { user.updateProfile(profileUpdate).await() }
            }
            runCatching { user.sendEmailVerification().await() }
            val mapped = user.toAuthUser().copy(displayName = cleanName.ifBlank { cleanEmail.substringBefore('@') })
            ensureFirestoreProfile(mapped)
            _state.value = mapUserState(user)
            mapped
        }.onFailure { err ->
            AppLog.app.error { "email sign-up failed: ${err.javaClass.simpleName}" }
        }
    }

    override suspend fun signInWithGoogle(activityContext: Any): Result<AuthUser> = withContext(Dispatchers.Main) {
        runCatching {
            val ctx = activityContext as? Context ?: contextProvider()
            val webClientId = resolveWebClientId(ctx)
                ?: throw IllegalStateException(AuthErrorMapper.MISSING_WEB_CLIENT_ID)

            val googleIdOption = GetGoogleIdOption.Builder()
                .setFilterByAuthorizedAccounts(false)
                .setServerClientId(webClientId)
                .setAutoSelectEnabled(false)
                .build()

            val request = GetCredentialRequest.Builder()
                .addCredentialOption(googleIdOption)
                .build()

            val credentialManager = CredentialManager.create(ctx)
            val response = credentialManager.getCredential(ctx, request)
            val credential = response.credential
            if (credential !is CustomCredential ||
                credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                error("Unexpected Google credential type")
            }
            val googleCred = GoogleIdTokenCredential.createFrom(credential.data)
            val firebaseCred = GoogleAuthProvider.getCredential(googleCred.idToken, null)
            val firebaseAuth = auth ?: error("FirebaseAuth unavailable")
            val authResult = withContext(Dispatchers.IO) {
                firebaseAuth.signInWithCredential(firebaseCred).await()
            }
            val user = authResult.user ?: error("No Firebase user returned")
            val mapped = user.toAuthUser()
            withContext(Dispatchers.IO) {
                ensureFirestoreProfile(mapped)
            }
            _state.value = AuthState.Authenticated(mapped)
            mapped
        }.onFailure { err ->
            AppLog.app.error { "google sign-in failed: ${err.javaClass.simpleName}" }
        }
    }

    override suspend fun sendPasswordReset(email: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val firebaseAuth = auth ?: error("FirebaseAuth unavailable")
            firebaseAuth.sendPasswordResetEmail(email.trim()).await()
            Unit
        }.onFailure { err ->
            AppLog.app.error { "password reset failed: ${err.javaClass.simpleName}" }
        }
    }

    override suspend fun resendVerificationEmail(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val user = auth?.currentUser ?: error("Not signed in")
            user.sendEmailVerification().await()
            Unit
        }.onFailure { err ->
            AppLog.app.error { "resend verification failed: ${err.javaClass.simpleName}" }
        }
    }

    override suspend fun reloadAndCheckEmailVerified(): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val user = auth?.currentUser ?: return@runCatching false
            user.reload().await()
            val refreshed = auth?.currentUser
            val verified = refreshed?.isEmailVerified == true
            if (refreshed != null) {
                _state.value = mapUserState(refreshed)
                if (verified) {
                    ensureFirestoreProfile(refreshed.toAuthUser())
                }
            }
            verified
        }
    }

    override suspend fun getIdToken(forceRefresh: Boolean): String? = withContext(Dispatchers.IO) {
        runCatching {
            auth?.currentUser?.getIdToken(forceRefresh)?.await()?.token
        }.getOrNull()
    }

    override suspend fun signOut(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            runCatching { dependency(LocalRuntimeClient).stopServer() }
            runCatching { dependency(LocalRuntimeClient).setActiveUser(null) }
            runCatching {
                (dependency(ConnectorMarketplaceClient) as? UniversalConnectorManager)?.setActiveUser(null, null)
            }
            auth?.signOut()
            _state.value = AuthState.SignedOut
            Unit
        }
    }

    override suspend fun deleteAccount(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val user = auth?.currentUser ?: error("Not signed in")
            val uid = user.uid
            runCatching { dependency(LocalRuntimeClient).stopServer() }
            runCatching {
                (dependency(ConnectorMarketplaceClient) as? UniversalConnectorManager)?.purgeUserConnectorsAndTokens(uid)
            }
            deleteFirestoreUserTree(uid)
            UserDataPaths.deleteUserData(contextProvider().filesDir, uid)
            runCatching { dependency(LocalRuntimeClient).setActiveUser(null) }
            user.delete().await()
            _state.value = AuthState.SignedOut
            Unit
        }.onFailure { err ->
            AppLog.app.error { "delete account failed: ${err.javaClass.simpleName}" }
        }
    }

    private suspend fun ensureFirestoreProfile(user: AuthUser) {
        val db = firestore ?: return
        runCatching {
            val docRef = db.collection("users").document(user.uid)
            val profileData = mapOf(
                "email" to user.email,
                "name" to user.displayName,
                "createdAt" to FieldValue.serverTimestamp(),
            )
            docRef.set(
                mapOf(
                    "email" to user.email,
                    "name" to user.displayName,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "profile" to profileData,
                ),
                SetOptions.merge(),
            ).await()
            docRef.collection("profile").document("info")
                .set(profileData, SetOptions.merge())
                .await()
        }.onFailure { err ->
            AppLog.app.info { "firestore profile sync skipped: ${err.javaClass.simpleName}" }
        }
    }

    private suspend fun deleteFirestoreUserTree(uid: String) {
        val db = firestore ?: return
        runCatching {
            val userDoc = db.collection("users").document(uid)
            val connectors = userDoc.collection("connectors").get().await()
            for (doc in connectors.documents) {
                doc.reference.delete().await()
            }
            val profiles = userDoc.collection("profile").get().await()
            for (doc in profiles.documents) {
                doc.reference.delete().await()
            }
            userDoc.delete().await()
        }
    }

    private fun resolveWebClientId(ctx: Context): String? {
        val resId = ctx.resources.getIdentifier("default_web_client_id", "string", ctx.packageName)
        if (resId != 0) {
            val value = runCatching { ctx.getString(resId) }.getOrNull()?.trim()
            if (!value.isNullOrEmpty()) return value
        }
        return null
    }
}
