package ai.opencode.app.connectors

import ai.opencode.core.log.AppLog
import ai.opencode.core.scene.ActiveScene
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import java.util.concurrent.ConcurrentHashMap

class OAuthCancelledException : Exception("OAuth cancelled by user")

data class AppAuthLaunchRequest(
    val authEndpoint: String,
    val tokenEndpoint: String,
    val clientId: String,
    val redirectUri: String,
    val scopes: List<String>,
    val state: String,
    val codeVerifier: String,
    val loginHint: String?,
    val extraParams: Map<String, String>,
)

data class AppAuthResult(
    val code: String,
    val state: String,
)

/**
 * Transparent host Activity that launches Chrome Custom Tabs via AppAuth-Android and delivers
 * the authorization code (or silent cancel) back to [UniversalOAuthManager].
 */
class OAuthAuthActivity : ComponentActivity() {
    private lateinit var authService: AuthorizationService
    private var requestId: String = ""

    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val deferred = pendingRequests.remove(requestId)
        if (deferred == null) {
            finish()
            return@registerForActivityResult
        }
        val response = data?.let { AuthorizationResponse.fromIntent(it) }
        val exception = data?.let { AuthorizationException.fromIntent(it) }
        when {
            response?.authorizationCode != null -> {
                deferred.complete(
                    Result.success(
                        AppAuthResult(
                            code = response.authorizationCode!!,
                            state = response.state.orEmpty(),
                        ),
                    ),
                )
            }
            exception?.code == AuthorizationException.GeneralErrors.USER_CANCELED_AUTH_FLOW.code ||
                result.resultCode == RESULT_CANCELED && exception == null -> {
                deferred.complete(Result.failure(OAuthCancelledException()))
            }
            exception != null -> {
                AppLog.network.info { "appauth error code=${exception.code}" }
                deferred.complete(Result.failure(IllegalStateException(exception.errorDescription ?: "OAuth failed")))
            }
            else -> deferred.complete(Result.failure(OAuthCancelledException()))
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        authService = AuthorizationService(this)
        requestId = intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty()
        val req = pendingPayloads.remove(requestId)
        if (req == null) {
            pendingRequests.remove(requestId)?.complete(Result.failure(OAuthCancelledException()))
            finish()
            return
        }

        val config = AuthorizationServiceConfiguration(
            Uri.parse(req.authEndpoint),
            Uri.parse(req.tokenEndpoint),
        )
        val builder = AuthorizationRequest.Builder(
            config,
            req.clientId,
            ResponseTypeValues.CODE,
            Uri.parse(req.redirectUri),
        )
            .setState(req.state)
            .setCodeVerifier(req.codeVerifier)

        if (req.scopes.isNotEmpty()) {
            builder.setScopes(req.scopes)
        }
        if (!req.loginHint.isNullOrBlank()) {
            builder.setLoginHint(req.loginHint)
        }
        if (req.extraParams.isNotEmpty()) {
            builder.setAdditionalParameters(req.extraParams)
        }

        val authRequest = builder.build()
        val customTabs = CustomTabsIntent.Builder()
            .setShowTitle(true)
            .build()
        val authIntent = authService.getAuthorizationRequestIntent(authRequest, customTabs)
        runCatching {
            launcher.launch(authIntent)
        }.onFailure { err ->
            pendingRequests.remove(requestId)?.complete(Result.failure(err))
            finish()
        }
    }

    override fun onDestroy() {
        runCatching { authService.dispose() }
        if (isFinishing && requestId.isNotEmpty()) {
            pendingRequests.remove(requestId)?.complete(Result.failure(OAuthCancelledException()))
        }
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_REQUEST_ID = "redcode_oauth_request_id"
        private val pendingRequests = ConcurrentHashMap<String, CompletableDeferred<Result<AppAuthResult>>>()
        private val pendingPayloads = ConcurrentHashMap<String, AppAuthLaunchRequest>()

        suspend fun authorize(context: Context, request: AppAuthLaunchRequest): AppAuthResult {
            val id = java.util.UUID.randomUUID().toString()
            val deferred = CompletableDeferred<Result<AppAuthResult>>()
            pendingRequests[id] = deferred
            pendingPayloads[id] = request

            withContext(Dispatchers.Main) {
                val hostActivity = ActiveScene.activity(null)
                val intent = Intent(hostActivity ?: context, OAuthAuthActivity::class.java).apply {
                    putExtra(EXTRA_REQUEST_ID, id)
                    if (hostActivity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                (hostActivity ?: context).startActivity(intent)
            }

            return deferred.await().getOrThrow()
        }
    }
}
