package ai.opencode.app.connectors

import ai.opencode.server.connectors.ConnectorAuthType
import ai.opencode.server.connectors.ConnectorCredentialRecord
import ai.opencode.server.connectors.ConnectorMcpTransport
import ai.opencode.server.connectors.ConnectorMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit

data class ConnectorVerifyResult(
    val accountLabel: String,
    val discoveredTools: List<String>,
)

class ConnectorVerificationClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val allowInsecureHttpForTests: Boolean = false,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun verifyConnection(
        connector: ConnectorMetadata,
        credential: ConnectorCredentialRecord,
    ): Result<ConnectorVerifyResult> = withContext(Dispatchers.IO) {
        runCatching {
            val spec = connector.mcpSpec
                ?: error("${connector.displayName} is not yet configurable (${connector.unsupportedRequirements ?: "missing MCP spec"})")

            if (credential.authType != ConnectorAuthType.NoneRequired &&
                credential.accessToken.isBlank() &&
                spec.transport == ConnectorMcpTransport.LocalBridge
            ) {
                error("Enter a valid ${credential.authType.label} for ${connector.displayName}")
            }

            // 1. If a remote MCP URL is directly targeted without separate REST verificationUrl, run live MCP initialize + tools/list.
            val customEndpoint = credential.customEndpointUrl.trim()
            val remoteUrl = customEndpoint.ifBlank { spec.remoteUrl.trim() }
            if (spec.verificationUrl.isBlank() && remoteUrl.isNotBlank()) {
                val resolvedRemote = resolvePlaceholderUrl(remoteUrl, credential)
                validateUrl(resolvedRemote)
                val tools = probeRemoteMcpTools(resolvedRemote, spec.authHeaderName, spec.tokenPrefix, credential.accessToken)
                return@runCatching ConnectorVerifyResult(
                    accountLabel = credential.accountLabel.ifBlank { connector.displayName },
                    discoveredTools = tools.ifEmpty { connector.supportedTools.map { it.name } },
                )
            }

            // 2. Otherwise verify directly against the official provider identity/health HTTP API.
            val verifyUrl = resolveVerificationUrl(connector.id, spec.verificationUrl, credential)
            if (verifyUrl.isBlank()) {
                return@runCatching ConnectorVerifyResult(
                    accountLabel = credential.accountLabel.ifBlank { connector.displayName },
                    discoveredTools = connector.supportedTools.map { it.name },
                )
            }
            validateUrl(verifyUrl)

            val requestBuilder = Request.Builder()
                .url(verifyUrl)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")

            for ((k, v) in spec.verificationHeaders) {
                requestBuilder.header(k, v)
            }
            applyCredentialHeaders(connector.id, spec.authHeaderName, spec.tokenPrefix, credential, requestBuilder)

            val method = spec.verificationMethod.uppercase()
            if (method == "POST") {
                val postJson = defaultVerificationBody(connector.id)
                requestBuilder.post(postJson.toRequestBody("application/json".toMediaType()))
            } else {
                requestBuilder.get()
            }

            httpClient.newCall(requestBuilder.build()).execute().use { response ->
                val rawBody = runCatching { response.body.string() }.getOrDefault("")
                if (!response.isSuccessful) {
                    val sanitizedDetail = sanitizeSecret(rawBody.take(180), credential)
                    when (response.code) {
                        401, 403 -> throw SecurityException(
                            "Authentication rejected by ${connector.displayName} (HTTP ${response.code}). Check your token or scopes.",
                        )
                        else -> throw IOException(
                            "${connector.displayName} verification failed (HTTP ${response.code}): $sanitizedDetail".trim(),
                        )
                    }
                }
                val label = extractAccountLabel(rawBody, credential.accountLabel.ifBlank { connector.displayName })
                val remoteTools = if (spec.transport == ConnectorMcpTransport.RemoteHttp && remoteUrl.isNotBlank()) {
                    runCatching {
                        val resolvedRemote = resolvePlaceholderUrl(remoteUrl, credential)
                        if (isValidUrl(resolvedRemote)) {
                            probeRemoteMcpTools(resolvedRemote, spec.authHeaderName, spec.tokenPrefix, credential.accessToken)
                        } else emptyList()
                    }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                ConnectorVerifyResult(
                    accountLabel = label,
                    discoveredTools = remoteTools.ifEmpty { connector.supportedTools.map { it.name } },
                )
            }
        }
    }

    private fun probeRemoteMcpTools(
        remoteUrl: String,
        authHeaderName: String,
        tokenPrefix: String,
        accessToken: String,
    ): List<String> {
        val initPayload = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{},"clientInfo":{"name":"Redcode","version":"1.0"}}}"""
        val initReq = Request.Builder()
            .url(remoteUrl)
            .header("Accept", "application/json, text/event-stream")
            .header("User-Agent", USER_AGENT)
            .apply {
                if (accessToken.isNotBlank() && authHeaderName.isNotBlank()) {
                    val v = if (tokenPrefix.isNotBlank()) "$tokenPrefix $accessToken" else accessToken
                    header(authHeaderName, v)
                }
            }
            .post(initPayload.toRequestBody("application/json".toMediaType()))
            .build()

        var sessionId: String? = null
        httpClient.newCall(initReq).execute().use { resp ->
            if (resp.code == 401 || resp.code == 403) {
                throw SecurityException("Remote MCP server rejected credentials (HTTP ${resp.code})")
            }
            if (!resp.isSuccessful) {
                throw IOException("Remote MCP handshake failed (HTTP ${resp.code})")
            }
            sessionId = resp.header("Mcp-Session-Id")
        }

        val listPayload = """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}"""
        val listReq = Request.Builder()
            .url(remoteUrl)
            .header("Accept", "application/json, text/event-stream")
            .header("User-Agent", USER_AGENT)
            .apply {
                if (!sessionId.isNullOrBlank()) header("Mcp-Session-Id", sessionId!!)
                if (accessToken.isNotBlank() && authHeaderName.isNotBlank()) {
                    val v = if (tokenPrefix.isNotBlank()) "$tokenPrefix $accessToken" else accessToken
                    header(authHeaderName, v)
                }
            }
            .post(listPayload.toRequestBody("application/json".toMediaType()))
            .build()

        return runCatching {
            httpClient.newCall(listReq).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val text = resp.body.string()
                val obj = json.parseToJsonElement(text).jsonObject
                val tools = obj["result"]?.jsonObject?.get("tools") as? JsonArray ?: return@use emptyList()
                tools.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull }
            }
        }.getOrDefault(emptyList())
    }

    private fun resolveVerificationUrl(
        connectorId: String,
        template: String,
        credential: ConnectorCredentialRecord,
    ): String {
        val custom = credential.customEndpointUrl.trim()
        if (custom.isNotBlank() && (template.contains("{host}") || template.contains("{instance}") || template.contains("{cluster}") || template == "https://jfrog.com")) {
            return custom
        }
        var url = resolvePlaceholderUrl(template, credential)
        val secondary = credential.secondarySecret.trim()
        val cleanDomain = secondary.removePrefix("https://").removePrefix("http://").trimEnd('/')
        if (url.contains("{subdomain}") || url.contains("{domain}") || url.contains("{site}") || url.contains("{shop}") || url.contains("{host}") || url.contains("{instance}") || url.contains("{cluster}")) {
            if (cleanDomain.isBlank()) {
                error("Enter the instance/domain value for this connector before connecting")
            }
            url = url
                .replace("{subdomain}", cleanDomain)
                .replace("{domain}", cleanDomain)
                .replace("{site}", cleanDomain)
                .replace("{shop}", cleanDomain)
                .replace("{host}", cleanDomain)
                .replace("{instance}", cleanDomain)
                .replace("{cluster}", cleanDomain)
        }
        if (connectorId == "mailchimp" && url.contains("{dc}")) {
            val dc = credential.accessToken.substringAfterLast("-", "").trim()
            if (dc.isBlank()) error("Mailchimp API keys include the datacenter suffix (e.g. key-us21)")
            url = url.replace("{dc}", dc)
        }
        if (url.contains("{realmId}")) {
            if (secondary.isBlank()) error("Enter your QuickBooks Company Realm ID")
            url = url.replace("{realmId}", secondary)
        }
        return url
    }

    private fun resolvePlaceholderUrl(template: String, credential: ConnectorCredentialRecord): String {
        val encoded = URLEncoder.encode(credential.accessToken.trim(), StandardCharsets.UTF_8.name())
        return template
            .replace("{token}", encoded)
            .replace("{secret}", encoded)
    }

    private fun applyCredentialHeaders(
        connectorId: String,
        authHeaderName: String,
        tokenPrefix: String,
        credential: ConnectorCredentialRecord,
        builder: Request.Builder,
    ) {
        val token = credential.accessToken.trim()
        val secondary = credential.secondarySecret.trim()
        if (connectorId == "telegram" || connectorId == "pabbly_connect" || connectorId == "ifttt" || authHeaderName.isBlank()) {
            return
        }
        if (connectorId == "datadog") {
            builder.header("DD-API-KEY", token)
            if (secondary.isNotBlank()) builder.header("DD-APPLICATION-KEY", secondary)
            return
        }
        if (tokenPrefix.equals("Basic", ignoreCase = true)) {
            val rawPair = if (secondary.isNotBlank()) "$secondary:$token" else "$token:"
            val encoded = Base64.getEncoder().encodeToString(rawPair.toByteArray(StandardCharsets.UTF_8))
            builder.header(authHeaderName, "Basic $encoded")
            return
        }
        val value = if (tokenPrefix.isNotBlank()) "$tokenPrefix $token" else token
        builder.header(authHeaderName, value)
        if (connectorId == "twitch" && secondary.isNotBlank()) {
            builder.header("Client-Id", secondary)
        }
    }

    private fun defaultVerificationBody(connectorId: String): String = when (connectorId) {
        "linear" -> """{"query":"{ viewer { id name email } }"}"""
        "monday" -> """{"query":"{ me { id name email } }"}"""
        "railway" -> """{"query":"{ me { id name email } }"}"""
        "weights_and_biases" -> """{"query":"{ viewer { username email } }"}"""
        "new_relic" -> """{"query":"{ actor { user { name email } } }"}"""
        "sourcegraph" -> """{"query":"{ currentUser { username } }"}"""
        "perplexity" -> """{"model":"sonar","messages":[{"role":"user","content":"ping"}],"max_tokens":1}"""
        else -> """{}"""
    }

    private fun extractAccountLabel(rawBody: String, fallback: String): String {
        val parsed = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull() ?: return fallback
        val direct = listOf("email", "login", "username", "name", "user", "team")
            .firstNotNullOfOrNull { parsed[it]?.jsonPrimitive?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
        if (direct != null) return direct
        val data = parsed["data"] as? JsonObject
        val nestedViewer = (data?.get("viewer") as? JsonObject) ?: (data?.get("me") as? JsonObject) ?: (data?.get("currentUser") as? JsonObject)
        if (nestedViewer != null) {
            listOf("email", "name", "username")
                .firstNotNullOfOrNull { nestedViewer[it]?.jsonPrimitive?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
                ?.let { return it }
        }
        return fallback
    }

    private fun sanitizeSecret(message: String, credential: ConnectorCredentialRecord): String {
        var out = message
        listOf(credential.accessToken, credential.refreshToken, credential.secondarySecret)
            .filter { it.length >= 6 }
            .forEach { secret -> out = out.replace(secret, "***") }
        return out
    }

    private fun isValidUrl(url: String): Boolean {
        if (url.startsWith("https://", ignoreCase = true)) return true
        return allowInsecureHttpForTests && url.startsWith("http://", ignoreCase = true)
    }

    private fun validateUrl(url: String) {
        if (!isValidUrl(url)) {
            throw IOException("Blocked non-HTTPS connector endpoint: $url")
        }
    }

    companion object {
        private const val USER_AGENT = "Redcode-Android-Connector-Verifier/1.0"

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .build()
    }
}
