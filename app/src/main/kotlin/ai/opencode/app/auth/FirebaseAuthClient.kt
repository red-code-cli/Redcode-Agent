package ai.opencode.app.auth

import ai.opencode.app.R
import ai.opencode.app.connectors.UniversalConnectorManager
import ai.opencode.app.runtime.LocalRuntimeClient
import ai.opencode.app.runtime.UserDataPaths
import ai.opencode.core.auth.AuthClient
import ai.opencode.core.auth.AuthRecentLoginRequiredException
import ai.opencode.core.auth.AuthState
import ai.opencode.core.auth.AuthUser
import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.server.connectors.ConnectorMarketplaceClient
import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.ActionCodeSettings
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthRecentLoginRequiredException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.UserProfileChangeRequest
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

class FirebaseAuthClient(
    private val contextProvider: () -> Context = { dependency(AppContext) },
) : AuthClient {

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
            photoUrl = photoUrl?.toString()?.takeIf { it.isNotBlank() },
        )
    }

    private fun buildActionCodeSettings(ctx: Context): ActionCodeSettings =
        ActionCodeSettings.newBuilder()
            .setUrl(ACTION_LINK_URL)
            .setHandleCodeInApp(true)
            .setAndroidPackageName(ctx.packageName, false, null)
            .setLinkDomain(HOSTING_DOMAIN)
            .build()

    override suspend fun signInWithEmail(email: String, password: String): Result<AuthUser> = withContext(Dispatchers.IO) {
        runCatching {
            val firebaseAuth = auth ?: error("FirebaseAuth unavailable")
            val result = firebaseAuth.signInWithEmailAndPassword(email.trim(), password).await()
            val user = result.user ?: error("No user returned")
            runCatching { user.reload().await() }
            val mapped = user.toAuthUser()
            _state.value = mapUserState(user)
            if (mapped.isEmailVerified) {
                ensureFirestoreProfile(mapped, isNew = false)
            }
            mapped
        }.onFailure { err ->
            AppLog.app.error { "email sign-in failed: ${err.javaClass.simpleName}: ${err.message}" }
        }
    }

    override suspend fun signUpWithEmail(name: String, email: String, password: String): Result<AuthUser> = withContext(Dispatchers.IO) {
        runCatching {
            val ctx = contextProvider()
            val firebaseAuth = auth ?: error("FirebaseAuth unavailable")
            val cleanName = name.trim()
            val cleanEmail = email.trim()
            val result = firebaseAuth.createUserWithEmailAndPassword(cleanEmail, password).await()
            val user = result.user ?: error("No user returned")
            if (cleanName.isNotEmpty()) {
                val profileUpdate = UserProfileChangeRequest.Builder()
                    .setDisplayName(cleanName)
                    .build()
                user.updateProfile(profileUpdate).await()
            }
            runCatching { user.sendEmailVerification(buildActionCodeSettings(ctx)).await() }
                .onFailure { err -> AppLog.app.error { "sendEmailVerification failed: ${err.javaClass.simpleName}: ${err.message}" } }
            val mapped = user.toAuthUser().copy(displayName = cleanName.ifBlank { cleanEmail.substringBefore('@') })
            ensureFirestoreProfile(mapped, isNew = true)
            _state.value = mapUserState(user)
            mapped
        }.onFailure { err ->
            AppLog.app.error { "email sign-up failed: ${err.javaClass.simpleName}: ${err.message}" }
        }
    }

    override suspend fun signInWithGoogle(activityContext: Any): Result<AuthUser> = withContext(Dispatchers.Main) {
        runCatching {
            val ctx = activityContext as? Context ?: contextProvider()
            val idToken = requestGoogleIdToken(ctx)
            val firebaseCred = GoogleAuthProvider.getCredential(idToken, null)
            val firebaseAuth = auth ?: error("FirebaseAuth unavailable")
            val authResult = withContext(Dispatchers.IO) {
                firebaseAuth.signInWithCredential(firebaseCred).await()
            }
            val user = authResult.user ?: error("No Firebase user returned")
            val isNewUser = authResult.additionalUserInfo?.isNewUser == true
            val mapped = user.toAuthUser().copy(isGoogleUser = true, isEmailVerified = true)
            withContext(Dispatchers.IO) {
                ensureFirestoreProfile(mapped, isNew = isNewUser)
            }
            _state.value = AuthState.Authenticated(mapped)
            mapped
        }.onFailure { err ->
            AppLog.app.error { "google sign-in failed: ${err.javaClass.simpleName}: ${err.message}" }
        }
    }

    private suspend fun requestGoogleIdToken(ctx: Context): String {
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
        return GoogleIdTokenCredential.createFrom(credential.data).idToken
    }

    override suspend fun sendPasswordReset(email: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val ctx = contextProvider()
            val firebaseAuth = auth ?: error("FirebaseAuth unavailable")
            firebaseAuth.sendPasswordResetEmail(email.trim(), buildActionCodeSettings(ctx)).await()
            Unit
        }.onFailure { err ->
            AppLog.app.error { "password reset failed: ${err.javaClass.simpleName}: ${err.message}" }
        }
    }

    override suspend fun resendVerificationEmail(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val ctx = contextProvider()
            val user = auth?.currentUser ?: error("Not signed in")
            user.sendEmailVerification(buildActionCodeSettings(ctx)).await()
            Unit
        }.onFailure { err ->
            AppLog.app.error { "resend verification failed: ${err.javaClass.simpleName}: ${err.message}" }
        }
    }

    override suspend fun reloadAndCheckEmailVerified(): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            val user = auth?.currentUser ?: return@runCatching false
            user.reload().await()
            val refreshed = auth?.currentUser
            val verified = refreshed != null && (refreshed.isEmailVerified || refreshed.toAuthUser().isGoogleUser)
            if (refreshed != null) {
                _state.value = mapUserState(refreshed)
                if (verified) {
                    ensureFirestoreProfile(refreshed.toAuthUser(), isNew = false)
                }
            }
            verified
        }
    }

    override suspend fun applyAuthActionCode(oobCode: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val firebaseAuth = auth ?: error("FirebaseAuth unavailable")
            firebaseAuth.applyActionCode(oobCode).await()
            val current = firebaseAuth.currentUser
            if (current != null) {
                runCatching { current.reload().await() }
                val refreshed = firebaseAuth.currentUser
                if (refreshed != null) {
                    _state.value = mapUserState(refreshed)
                    if (refreshed.isEmailVerified) {
                        ensureFirestoreProfile(refreshed.toAuthUser(), isNew = false)
                    }
                }
            }
            Unit
        }.onFailure { err ->
            AppLog.app.error { "applyActionCode failed: ${err.javaClass.simpleName}: ${err.message}" }
        }
    }

    override suspend fun verifyPasswordResetCode(oobCode: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val firebaseAuth = auth ?: error("FirebaseAuth unavailable")
            firebaseAuth.verifyPasswordResetCode(oobCode).await()
        }.onFailure { err ->
            AppLog.app.error { "verifyPasswordResetCode failed: ${err.javaClass.simpleName}: ${err.message}" }
        }
    }

    override suspend fun confirmPasswordReset(oobCode: String, newPassword: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val firebaseAuth = auth ?: error("FirebaseAuth unavailable")
            firebaseAuth.confirmPasswordReset(oobCode, newPassword).await()
            Unit
        }.onFailure { err ->
            AppLog.app.error { "confirmPasswordReset failed: ${err.javaClass.simpleName}: ${err.message}" }
        }
    }

    override suspend fun getIdToken(forceRefresh: Boolean): String? = withContext(Dispatchers.IO) {
        runCatching {
            auth?.currentUser?.getIdToken(forceRefresh)?.await()?.token
        }.getOrNull()
    }

    override suspend fun updateDisplayName(name: String): Result<AuthUser> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanName = name.trim()
            val user = auth?.currentUser ?: error("Not signed in")
            val update = UserProfileChangeRequest.Builder()
                .setDisplayName(cleanName)
                .build()
            user.updateProfile(update).await()
            runCatching { user.reload().await() }
            val refreshed = (auth?.currentUser ?: user).toAuthUser().copy(displayName = cleanName)
            ensureFirestoreProfile(refreshed, isNew = false)
            _state.value = mapUserState(auth?.currentUser ?: user)
            refreshed
        }.onFailure { err ->
            AppLog.app.error { "updateDisplayName failed: ${err.javaClass.simpleName}: ${err.message}" }
        }
    }

    override suspend fun signOut(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            runCatching { dependency(LocalRuntimeClient).stopServer() }
            runCatching { dependency(LocalRuntimeClient).setActiveUser(null) }
            runCatching {
                (dependency(ConnectorMarketplaceClient) as? UniversalConnectorManager)?.setActiveUser(null, null)
            }
            runCatching {
                CredentialManager.create(contextProvider()).clearCredentialState(ClearCredentialStateRequest())
            }
            auth?.signOut()
            _state.value = AuthState.SignedOut
            Unit
        }
    }

    override suspend fun deleteAccount(): Result<Unit> = reauthenticateAndDeleteAccount(password = null, activityContext = null)

    override suspend fun reauthenticateAndDeleteAccount(
        password: String?,
        activityContext: Any?,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val user = auth?.currentUser ?: error("Not signed in")
            val uid = user.uid
            val isGoogle = user.providerData.any { it.providerId == GoogleAuthProvider.PROVIDER_ID }

            if (!password.isNullOrEmpty() && !user.email.isNullOrBlank()) {
                val cred = EmailAuthProvider.getCredential(user.email!!, password)
                user.reauthenticate(cred).await()
            } else if (isGoogle && activityContext != null) {
                val idToken = withContext(Dispatchers.Main) {
                    val ctx = activityContext as? Context ?: contextProvider()
                    requestGoogleIdToken(ctx)
                }
                val cred = GoogleAuthProvider.getCredential(idToken, null)
                user.reauthenticate(cred).await()
            }

            // Delete remote user documents while still authenticated; preserve local workspace until user.delete succeeds.
            deleteFirestoreUserTree(uid)
            deleteOptionalRealtimeAndStorageUserData(uid)

            try {
                user.delete().await()
            } catch (recent: FirebaseAuthRecentLoginRequiredException) {
                throw AuthRecentLoginRequiredException(recent)
            }

            runCatching { dependency(LocalRuntimeClient).stopServer() }
            runCatching {
                (dependency(ConnectorMarketplaceClient) as? UniversalConnectorManager)?.purgeUserConnectorsAndTokens(uid)
            }
            UserDataPaths.deleteUserData(contextProvider().filesDir, uid)
            runCatching { dependency(LocalRuntimeClient).setActiveUser(null) }
            if (isGoogle) {
                runCatching {
                    CredentialManager.create(contextProvider()).clearCredentialState(ClearCredentialStateRequest())
                }
            }
            _state.value = AuthState.SignedOut
            Result.success(Unit)
        } catch (err: Throwable) {
            AppLog.app.error { "delete account failed: ${err.javaClass.simpleName}: ${err.message}" }
            Result.failure(err)
        }
    }

    private suspend fun ensureFirestoreProfile(user: AuthUser, isNew: Boolean) {
        val db = firestore ?: return
        runCatching {
            val docRef = db.collection("users").document(user.uid)
            val profileData = mutableMapOf<String, Any>(
                "email" to user.email,
                "name" to user.displayName,
            )
            if (isNew) {
                profileData["createdAt"] = FieldValue.serverTimestamp()
            }
            docRef.set(
                profileData + mapOf("profile" to profileData),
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

    private fun deleteOptionalRealtimeAndStorageUserData(uid: String) {
        runCatching {
            val dbCls = Class.forName("com.google.firebase.database.FirebaseDatabase")
            val instance = dbCls.getMethod("getInstance").invoke(null)
            val rootRef = dbCls.getMethod("getReference", String::class.java).invoke(instance, "users/$uid")
            rootRef.javaClass.getMethod("removeValue").invoke(rootRef)
        }
        runCatching {
            val stCls = Class.forName("com.google.firebase.storage.FirebaseStorage")
            val instance = stCls.getMethod("getInstance").invoke(null)
            val ref = stCls.getMethod("getReference", String::class.java).invoke(instance, "users/$uid")
            ref.javaClass.getMethod("delete").invoke(ref)
        }
    }

    private fun resolveWebClientId(ctx: Context): String? {
        val googleResId = ctx.resources.getIdentifier("default_web_client_id", "string", ctx.packageName)
        if (googleResId != 0) {
            val value = runCatching { ctx.getString(googleResId) }.getOrNull()?.trim()
            if (!value.isNullOrEmpty()) return value
        }
        val fallback = runCatching { ctx.getString(R.string.redcode_web_client_id) }.getOrNull()?.trim()
        return fallback?.takeIf { it.isNotEmpty() }
    }

    companion object {
        const val HOSTING_DOMAIN = "redcode-9410e.web.app"
        const val ACTION_LINK_URL = "https://$HOSTING_DOMAIN/auth/action"
    }
}
