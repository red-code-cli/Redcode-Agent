package ai.opencode.app.connectors

import ai.opencode.core.log.AppLog
import ai.opencode.core.scene.ActiveScene
import ai.opencode.server.connectors.ConnectorAuthType
import ai.opencode.server.connectors.ConnectorCredentialRecord
import ai.opencode.server.connectors.ConnectorMetadata
import ai.opencode.server.connectors.ConnectorOAuthSpec
import android.content.Context
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class ResolvedOAuthEndpoints(
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val revocationEndpoint: String = "",
    val registrationEndpoint: String = "",
    val scopesSupported: List<String> = emptyList(),
)

interface OAuthBrowserLauncher {
    suspend fun openUrl(url: String)
}

class AndroidOAuthBrowserLauncher(
    private val contextProvider: () -> Context,
) : OAuthBrowserLauncher {
    override suspend fun openUrl(url: String) {
        withContext(Dispatchers.Main) {
            val context = contextProvider()
            val activity = ActiveScene.activity(null)
            val uri = url.toUri()
            val customTabs = CustomTabsIntent.Builder()
                .setShowTitle(true)
                .build()
            if (activity != null) {
                runCatching { customTabs.launchUrl(activity, uri) }
                    .onFailure {
                        activity.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, uri))
                    }
            } else {
                customTabs.intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { customTabs.launchUrl(context, uri) }
                    .onFailure {
                        context.startActivity(
                            android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
            }
        }
    }
}

class UniversalOAuthManager(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val browserLauncher: OAuthBrowserLauncher,
    private val timeoutMillis: Long = 180_000L,
    private val allowInsecureHttpForTests: Boolean = false,
    private val appAuthLauncher: (suspend (AppAuthLaunchRequest) -> AppAuthResult)? = null,
    private val cloudFunctionBaseUrlProvider: () -> String = { "" },
    private val firebaseIdTokenProvider: suspend () -> String? = { null },
) {
    private val random = SecureRandom()
    private val json = Json { ignoreUnknownKeys = true }
    private val pendingStates = ConcurrentHashMap<String, CompletableDeferred<Map<String, String>>>()

    suspend fun authenticate(
        connector: ConnectorMetadata,
        customClientId: String = "",
        customEndpointUrl: String = "",
        loginHint: String? = null,
    ): Result<ConnectorCredentialRecord> = withContext(Dispatchers.IO) {
        runCatching {
            val spec = connector.oauthSpec
                ?: error("${connector.displayName} does not define an OAuth configuration")

            val resolvedEndpoints = resolveEndpoints(connector, spec, customEndpointUrl)
            if (resolvedEndpoints.authorizationEndpoint.isBlank() || resolvedEndpoints.tokenEndpoint.isBlank()) {
                error("Could not discover OAuth endpoints for ${connector.displayName}")
            }
            validateHttps(resolvedEndpoints.authorizationEndpoint)
            validateHttps(resolvedEndpoints.tokenEndpoint)

            val configuredRedirect = spec.redirectUri.trim()
            val useAppAuth = appAuthLauncher != null &&
                configuredRedirect.isNotEmpty() &&
                !configuredRedirect.startsWith("http://127.0.0.1") &&
                !configuredRedirect.startsWith("http://localhost")

            if (useAppAuth) {
                authenticateWithAppAuth(
                    connector = connector,
                    spec = spec,
                    endpoints = resolvedEndpoints,
                    customClientId = customClientId,
                    customEndpointUrl = customEndpointUrl,
                    redirectUri = configuredRedirect,
                    loginHint = loginHint,
                )
            } else {
                authenticateWithLoopback(
                    connector = connector,
                    spec = spec,
                    endpoints = resolvedEndpoints,
                    customClientId = customClientId,
                    customEndpointUrl = customEndpointUrl,
                    loginHint = loginHint,
                )
            }
        }
    }

    private suspend fun authenticateWithAppAuth(
        connector: ConnectorMetadata,
        spec: ConnectorOAuthSpec,
        endpoints: ResolvedOAuthEndpoints,
        customClientId: String,
        customEndpointUrl: String,
        redirectUri: String,
        loginHint: String?,
    ): ConnectorCredentialRecord {
        val clientId = resolveClientId(
            connector = connector,
            spec = spec,
            endpoints = endpoints,
            customClientId = customClientId,
            redirectUri = redirectUri,
        )
        val stateToken = randomUrlSafeString(24)
        val codeVerifier = randomUrlSafeString(48)
        val scopes = (spec.scopes.ifEmpty { endpoints.scopesSupported }).distinct()
        val hint = if (spec.supportsLoginHint) loginHint?.trim()?.takeIf { it.isNotEmpty() } else null

        val result = appAuthLauncher!!.invoke(
            AppAuthLaunchRequest(
                authEndpoint = endpoints.authorizationEndpoint,
                tokenEndpoint = endpoints.tokenEndpoint,
                clientId = clientId,
                redirectUri = redirectUri,
                scopes = scopes,
                state = stateToken,
                codeVerifier = codeVerifier,
                loginHint = hint,
                extraParams = spec.extraAuthorizeParams,
            ),
        )
        if (result.state.isNotEmpty() && result.state != stateToken) {
            throw SecurityException("OAuth CSRF state validation failed")
        }
        return finishTokenExchange(
            connector = connector,
            spec = spec,
            endpoints = endpoints,
            clientId = clientId,
            code = result.code,
            redirectUri = redirectUri,
            codeVerifier = if (spec.pkceRequired) codeVerifier else null,
            customEndpointUrl = customEndpointUrl,
        )
    }

    private suspend fun authenticateWithLoopback(
        connector: ConnectorMetadata,
        spec: ConnectorOAuthSpec,
        endpoints: ResolvedOAuthEndpoints,
        customClientId: String,
        customEndpointUrl: String,
        loginHint: String?,
    ): ConnectorCredentialRecord {
        val callbackServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val loopbackPort = callbackServer.localPort
        val redirectUri = "http://127.0.0.1:$loopbackPort/oauth/callback"

        try {
            val clientId = resolveClientId(
                connector = connector,
                spec = spec,
                endpoints = endpoints,
                customClientId = customClientId,
                redirectUri = redirectUri,
            )

            val stateToken = randomUrlSafeString(24)
            val codeVerifier = randomUrlSafeString(48)
            val codeChallenge = sha256Base64Url(codeVerifier)

            val deferredCallback = CompletableDeferred<Map<String, String>>()
            pendingStates[stateToken] = deferredCallback

            val loopbackAcceptJob = Thread {
                runCatching {
                    callbackServer.soTimeout = timeoutMillis.toInt()
                    callbackServer.accept().use { socket ->
                        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                        val requestLine = reader.readLine().orEmpty()
                        val pathAndQuery = requestLine.split(" ").getOrNull(1).orEmpty()
                        val params = parseQueryParams(pathAndQuery.substringAfter("?", ""))
                        val ok = !params["code"].isNullOrBlank() && params["state"] == stateToken
                        val html = if (ok) {
                            """<html><body style="font-family:sans-serif;text-align:center;padding:48px;"><h2>Connected to Redcode</h2><p>Authorization verified. You can return to the Redcode app now.</p></body></html>"""
                        } else {
                            """<html><body style="font-family:sans-serif;text-align:center;padding:48px;"><h2>Authorization Error</h2><p>Invalid or cancelled authorization response.</p></body></html>"""
                        }
                        val respBytes = html.toByteArray(StandardCharsets.UTF_8)
                        val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${respBytes.size}\r\nConnection: close\r\n\r\n"
                        socket.getOutputStream().apply {
                            write(headers.toByteArray(StandardCharsets.US_ASCII))
                            write(respBytes)
                            flush()
                        }
                        if (params["state"] == stateToken || params.containsKey("error")) {
                            deferredCallback.complete(params)
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val hint = if (spec.supportsLoginHint) loginHint?.trim()?.takeIf { it.isNotEmpty() } else null
            val authUrl = buildAuthorizeUrl(
                base = endpoints.authorizationEndpoint,
                clientId = clientId,
                redirectUri = redirectUri,
                state = stateToken,
                codeChallenge = codeChallenge,
                spec = spec,
                scopes = (spec.scopes.ifEmpty { endpoints.scopesSupported }).distinct(),
                loginHint = hint,
            )

            browserLauncher.openUrl(authUrl)

            val callbackParams = try {
                withTimeout(timeoutMillis) { deferredCallback.await() }
            } finally {
                pendingStates.remove(stateToken)
                runCatching { loopbackAcceptJob.interrupt() }
            }

            val oauthError = callbackParams["error"]
            if (!oauthError.isNullOrBlank()) {
                if (oauthError.equals("access_denied", ignoreCase = true)) {
                    throw OAuthCancelledException()
                }
                val desc = callbackParams["error_description"].orEmpty()
                error("OAuth authorization declined ($oauthError): $desc".trim())
            }

            val returnedState = callbackParams["state"].orEmpty()
            if (returnedState != stateToken) {
                throw SecurityException("OAuth CSRF state validation failed")
            }

            val authCode = callbackParams["code"].orEmpty()
            if (authCode.isBlank()) {
                error("OAuth callback did not contain an authorization code")
            }

            return finishTokenExchange(
                connector = connector,
                spec = spec,
                endpoints = endpoints,
                clientId = clientId,
                code = authCode,
                redirectUri = redirectUri,
                codeVerifier = if (spec.pkceRequired) codeVerifier else null,
                customEndpointUrl = customEndpointUrl,
            )
        } finally {
            runCatching { callbackServer.close() }
        }
    }

    private suspend fun finishTokenExchange(
        connector: ConnectorMetadata,
        spec: ConnectorOAuthSpec,
        endpoints: ResolvedOAuthEndpoints,
        clientId: String,
        code: String,
        redirectUri: String,
        codeVerifier: String?,
        customEndpointUrl: String,
    ): ConnectorCredentialRecord {
        val authType = if (spec.supportsDcr) ConnectorAuthType.OAuth21PkceDcr else ConnectorAuthType.OAuth2Pkce
        val baseFnUrl = cloudFunctionBaseUrlProvider().trim().trimEnd('/')
        if (spec.requiresSecretExchange && baseFnUrl.isNotEmpty()) {
            return exchangeCodeViaCloudFunction(
                connectorId = connector.id,
                authType = authType,
                cloudFnBaseUrl = baseFnUrl,
                tokenEndpoint = endpoints.tokenEndpoint,
                revocationEndpoint = endpoints.revocationEndpoint,
                clientId = clientId,
                code = code,
                redirectUri = redirectUri,
                codeVerifier = codeVerifier,
                customEndpointUrl = customEndpointUrl,
            )
        }
        return exchangeCodeForToken(
            connectorId = connector.id,
            authType = authType,
            tokenEndpoint = endpoints.tokenEndpoint,
            revocationEndpoint = endpoints.revocationEndpoint,
            clientId = clientId,
            code = code,
            redirectUri = redirectUri,
            codeVerifier = codeVerifier,
            customEndpointUrl = customEndpointUrl,
        )
    }

    fun handleRedirectUri(uriString: String): Boolean {
        val parsed = runCatching { URI(uriString) }.getOrNull() ?: return false
        val params = parseQueryParams(parsed.rawQuery.orEmpty())
        val state = params["state"] ?: return false
        val deferred = pendingStates[state] ?: return false
        deferred.complete(params)
        return true
    }

    suspend fun refreshTokenIfNeeded(
        credential: ConnectorCredentialRecord,
        nowMillis: Long = System.currentTimeMillis(),
    ): Result<ConnectorCredentialRecord> = withContext(Dispatchers.IO) {
        runCatching {
            val needsRefresh = credential.expiresAtMillis > 0L && credential.expiresAtMillis - nowMillis < 120_000L
            if (!needsRefresh) return@runCatching credential
            if (credential.refreshToken.isBlank() || credential.tokenEndpoint.isBlank()) {
                return@runCatching credential
            }
            if (credential.requiresSecretExchange && credential.cloudFunctionBaseUrl.isNotBlank()) {
                return@runCatching refreshViaCloudFunction(credential)
            }
            validateHttps(credential.tokenEndpoint)
            val formBuilder = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", credential.refreshToken)
            if (credential.customClientId.isNotBlank()) {
                formBuilder.add("client_id", credential.customClientId)
            }
            val request = Request.Builder()
                .url(credential.tokenEndpoint)
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .post(formBuilder.build())
                .build()
            httpClient.newCall(request).execute().use { response ->
                val raw = response.body.string()
                if (!response.isSuccessful) {
                    throw IOException("Token refresh failed with HTTP ${response.code}")
                }
                val obj = json.parseToJsonElement(raw).jsonObject
                val newAccess = obj.str("access_token") ?: throw IOException("Refresh response missing access_token")
                val newRefresh = obj.str("refresh_token") ?: credential.refreshToken
                val expiresIn = obj["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600L
                credential.copy(
                    accessToken = newAccess,
                    refreshToken = newRefresh,
                    expiresAtMillis = System.currentTimeMillis() + expiresIn * 1000L,
                )
            }
        }
    }

    suspend fun revokeToken(credential: ConnectorCredentialRecord): Boolean = withContext(Dispatchers.IO) {
        val revokeUrl = credential.revocationEndpoint.trim()
        val tokenToRevoke = credential.refreshToken.ifBlank { credential.accessToken }.trim()
        if (revokeUrl.isEmpty() || tokenToRevoke.isEmpty()) return@withContext false
        runCatching {
            validateHttps(revokeUrl)
            val form = FormBody.Builder()
                .add("token", tokenToRevoke)
                .apply {
                    if (credential.customClientId.isNotBlank()) add("client_id", credential.customClientId)
                }
                .build()
            val req = Request.Builder()
                .url(revokeUrl)
                .header("User-Agent", USER_AGENT)
                .post(form)
                .build()
            httpClient.newCall(req).execute().use { it.isSuccessful || it.code == 200 }
        }.onFailure { err ->
            AppLog.network.info { "oauth revocation note for ${credential.connectorId}: ${err.javaClass.simpleName}" }
        }.getOrDefault(false)
    }

    internal fun resolveEndpoints(
        connector: ConnectorMetadata,
        spec: ConnectorOAuthSpec,
        customEndpointUrl: String,
    ): ResolvedOAuthEndpoints {
        if (spec.authorizationEndpoint.isNotBlank() && spec.tokenEndpoint.isNotBlank()) {
            return ResolvedOAuthEndpoints(
                authorizationEndpoint = spec.authorizationEndpoint,
                tokenEndpoint = spec.tokenEndpoint,
                revocationEndpoint = spec.revocationEndpoint,
                registrationEndpoint = spec.registrationEndpoint,
                scopesSupported = spec.scopes,
            )
        }

        val discoveryCandidates = buildList {
            if (customEndpointUrl.startsWith("https://") || (allowInsecureHttpForTests && customEndpointUrl.startsWith("http://"))) {
                val base = baseOrigin(customEndpointUrl)
                add("$base/.well-known/oauth-authorization-server")
                add("$base/.well-known/oauth-protected-resource")
            }
            val mcpRemote = connector.mcpSpec?.remoteUrl.orEmpty()
            if (mcpRemote.isNotBlank()) {
                val base = baseOrigin(mcpRemote)
                add("$base/.well-known/oauth-authorization-server")
                add("$base/.well-known/oauth-protected-resource")
            }
            if (spec.wellKnownMetadataUrl.isNotBlank()) {
                add(spec.wellKnownMetadataUrl)
            }
        }.distinct()

        for (metaUrl in discoveryCandidates) {
            val fetched = runCatching { fetchJson(metaUrl) }.getOrNull() ?: continue
            val authServers = (fetched["authorization_servers"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                .orEmpty()
            if (authServers.isNotEmpty()) {
                val authOrigin = authServers.first().trimEnd('/')
                val nested = runCatching { fetchJson("$authOrigin/.well-known/oauth-authorization-server") }.getOrNull()
                if (nested != null) {
                    parseAuthServerJson(nested)?.let { return it }
                }
            }
            parseAuthServerJson(fetched)?.let { return it }
        }

        return ResolvedOAuthEndpoints(
            authorizationEndpoint = spec.authorizationEndpoint,
            tokenEndpoint = spec.tokenEndpoint,
            revocationEndpoint = spec.revocationEndpoint,
            registrationEndpoint = spec.registrationEndpoint,
            scopesSupported = spec.scopes,
        )
    }

    private fun parseAuthServerJson(obj: JsonObject): ResolvedOAuthEndpoints? {
        val auth = obj.str("authorization_endpoint") ?: return null
        val token = obj.str("token_endpoint") ?: return null
        val revoke = obj.str("revocation_endpoint").orEmpty()
        val reg = obj.str("registration_endpoint").orEmpty()
        val scopes = (obj["scopes_supported"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            .orEmpty()
        return ResolvedOAuthEndpoints(
            authorizationEndpoint = auth,
            tokenEndpoint = token,
            revocationEndpoint = revoke,
            registrationEndpoint = reg,
            scopesSupported = scopes,
        )
    }

    private fun resolveClientId(
        connector: ConnectorMetadata,
        spec: ConnectorOAuthSpec,
        endpoints: ResolvedOAuthEndpoints,
        customClientId: String,
        redirectUri: String,
    ): String {
        val supplied = customClientId.trim().ifEmpty { spec.bundledClientId.trim() }
        if (supplied.isNotEmpty()) return supplied

        if (endpoints.registrationEndpoint.isNotBlank()) {
            validateHttps(endpoints.registrationEndpoint)
            return registerDynamicClient(endpoints.registrationEndpoint, redirectUri)
        }

        error("OAuth client not configured for ${connector.displayName}")
    }

    internal fun registerDynamicClient(registrationEndpoint: String, redirectUri: String): String {
        val bodyObj = buildJsonObject {
            put("client_name", "Redcode Android")
            put("redirect_uris", buildJsonArray { add(JsonPrimitive(redirectUri)) })
            put("grant_types", buildJsonArray {
                add(JsonPrimitive("authorization_code"))
                add(JsonPrimitive("refresh_token"))
            })
            put("response_types", buildJsonArray { add(JsonPrimitive("code")) })
            put("token_endpoint_auth_method", "none")
        }
        val req = Request.Builder()
            .url(registrationEndpoint)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .post(json.encodeToString(JsonObject.serializer(), bodyObj).toRequestBody("application/json".toMediaType()))
            .build()
        httpClient.newCall(req).execute().use { response ->
            val raw = response.body.string()
            if (!response.isSuccessful) {
                throw IOException("Dynamic Client Registration failed (HTTP ${response.code})")
            }
            val parsed = json.parseToJsonElement(raw).jsonObject
            return parsed.str("client_id") ?: throw IOException("DCR response missing client_id")
        }
    }

    private suspend fun exchangeCodeViaCloudFunction(
        connectorId: String,
        authType: ConnectorAuthType,
        cloudFnBaseUrl: String,
        tokenEndpoint: String,
        revocationEndpoint: String,
        clientId: String,
        code: String,
        redirectUri: String,
        codeVerifier: String?,
        customEndpointUrl: String,
    ): ConnectorCredentialRecord {
        val endpoint = "$cloudFnBaseUrl/exchangeOAuthToken"
        validateHttps(endpoint)
        val idToken = firebaseIdTokenProvider() ?: error("Firebase ID token required")
        val bodyObj = buildJsonObject {
            put("providerId", connectorId)
            put("code", code)
            put("redirectUri", redirectUri)
            put("clientId", clientId)
            if (!codeVerifier.isNullOrBlank()) put("codeVerifier", codeVerifier)
        }
        val req = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $idToken")
            .header("User-Agent", USER_AGENT)
            .post(json.encodeToString(JsonObject.serializer(), bodyObj).toRequestBody("application/json".toMediaType()))
            .build()
        httpClient.newCall(req).execute().use { response ->
            val raw = response.body.string()
            if (!response.isSuccessful) {
                throw IOException("Backend token exchange failed (HTTP ${response.code})")
            }
            val obj = json.parseToJsonElement(raw).jsonObject
            val accessToken = obj.str("access_token") ?: throw IOException("Missing access_token")
            val refreshToken = obj.str("refresh_token").orEmpty()
            val tokenType = obj.str("token_type") ?: "Bearer"
            val expiresIn = obj["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600L
            val scopeList = obj.str("scope")?.split(" ", ",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            return ConnectorCredentialRecord(
                connectorId = connectorId,
                authType = authType,
                accessToken = accessToken,
                refreshToken = refreshToken,
                customClientId = clientId,
                customEndpointUrl = customEndpointUrl,
                tokenType = tokenType,
                expiresAtMillis = if (expiresIn > 0L) System.currentTimeMillis() + expiresIn * 1000L else 0L,
                grantedScopes = scopeList,
                revocationEndpoint = revocationEndpoint,
                tokenEndpoint = tokenEndpoint,
                requiresSecretExchange = true,
                cloudFunctionBaseUrl = cloudFnBaseUrl,
            )
        }
    }

    private suspend fun refreshViaCloudFunction(credential: ConnectorCredentialRecord): ConnectorCredentialRecord {
        val endpoint = "${credential.cloudFunctionBaseUrl.trimEnd('/')}/refreshOAuthToken"
        validateHttps(endpoint)
        val idToken = firebaseIdTokenProvider() ?: error("Firebase ID token required")
        val bodyObj = buildJsonObject {
            put("providerId", credential.connectorId)
            put("refreshToken", credential.refreshToken)
            put("clientId", credential.customClientId)
        }
        val req = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $idToken")
            .header("User-Agent", USER_AGENT)
            .post(json.encodeToString(JsonObject.serializer(), bodyObj).toRequestBody("application/json".toMediaType()))
            .build()
        httpClient.newCall(req).execute().use { response ->
            val raw = response.body.string()
            if (!response.isSuccessful) {
                throw IOException("Backend refresh failed (HTTP ${response.code})")
            }
            val obj = json.parseToJsonElement(raw).jsonObject
            val newAccess = obj.str("access_token") ?: throw IOException("Refresh response missing access_token")
            val newRefresh = obj.str("refresh_token") ?: credential.refreshToken
            val expiresIn = obj["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600L
            return credential.copy(
                accessToken = newAccess,
                refreshToken = newRefresh,
                expiresAtMillis = System.currentTimeMillis() + expiresIn * 1000L,
            )
        }
    }

    private fun exchangeCodeForToken(
        connectorId: String,
        authType: ConnectorAuthType,
        tokenEndpoint: String,
        revocationEndpoint: String,
        clientId: String,
        code: String,
        redirectUri: String,
        codeVerifier: String?,
        customEndpointUrl: String,
    ): ConnectorCredentialRecord {
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", redirectUri)
            .add("client_id", clientId)
        if (!codeVerifier.isNullOrBlank()) {
            form.add("code_verifier", codeVerifier)
        }
        val req = Request.Builder()
            .url(tokenEndpoint)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .post(form.build())
            .build()
        httpClient.newCall(req).execute().use { response ->
            val raw = response.body.string()
            if (!response.isSuccessful) {
                throw IOException("OAuth token exchange failed (HTTP ${response.code})")
            }
            val obj = json.parseToJsonElement(raw).jsonObject
            val accessToken = obj.str("access_token") ?: throw IOException("Token response missing access_token")
            val refreshToken = obj.str("refresh_token").orEmpty()
            val tokenType = obj.str("token_type") ?: "Bearer"
            val expiresIn = obj["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600L
            val scopeList = obj.str("scope")?.split(" ", ",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

            return ConnectorCredentialRecord(
                connectorId = connectorId,
                authType = authType,
                accessToken = accessToken,
                refreshToken = refreshToken,
                customClientId = clientId,
                customEndpointUrl = customEndpointUrl,
                tokenType = tokenType,
                expiresAtMillis = System.currentTimeMillis() + expiresIn * 1000L,
                grantedScopes = scopeList,
                revocationEndpoint = revocationEndpoint,
                tokenEndpoint = tokenEndpoint,
            )
        }
    }

    private fun fetchJson(url: String): JsonObject {
        validateHttps(url)
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        httpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Metadata HTTP ${response.code}")
            return json.parseToJsonElement(response.body.string()).jsonObject
        }
    }

    internal fun buildAuthorizeUrl(
        base: String,
        clientId: String,
        redirectUri: String,
        state: String,
        codeChallenge: String,
        spec: ConnectorOAuthSpec,
        scopes: List<String>,
        loginHint: String? = null,
    ): String {
        val params = LinkedHashMap<String, String>()
        params["response_type"] = "code"
        params["client_id"] = clientId
        params["redirect_uri"] = redirectUri
        params["state"] = state
        if (scopes.isNotEmpty()) {
            params["scope"] = scopes.joinToString(" ")
        }
        if (spec.pkceRequired) {
            params["code_challenge"] = codeChallenge
            params["code_challenge_method"] = "S256"
        }
        if (!loginHint.isNullOrBlank()) {
            params["login_hint"] = loginHint
        }
        for ((k, v) in spec.extraAuthorizeParams) {
            params[k] = v
        }
        val sep = if (base.contains("?")) "&" else "?"
        val encoded = params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, StandardCharsets.UTF_8.name())}=${URLEncoder.encode(v, StandardCharsets.UTF_8.name())}"
        }
        return "$base$sep$encoded"
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in query.split("&")) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8.name())
            val v = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8.name())
            result[k] = v
        }
        return result
    }

    private fun randomUrlSafeString(byteLen: Int): String {
        val bytes = ByteArray(byteLen)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    internal fun sha256Base64Url(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    private fun baseOrigin(url: String): String {
        val u = URI(url)
        val port = if (u.port != -1) ":${u.port}" else ""
        return "${u.scheme}://${u.host}$port"
    }

    private fun validateHttps(url: String) {
        if (url.startsWith("https://", ignoreCase = true)) return
        if (allowInsecureHttpForTests && url.startsWith("http://", ignoreCase = true)) return
        throw IOException("Blocked insecure OAuth URL (HTTPS required): $url")
    }

    private fun JsonObject.str(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }

    companion object {
        private const val USER_AGENT = "Redcode-Android-OAuth/1.0"

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
