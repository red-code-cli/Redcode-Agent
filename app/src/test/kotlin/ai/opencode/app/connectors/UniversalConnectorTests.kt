package ai.opencode.app.connectors

import ai.opencode.core.sharing.SharedStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.connectors.ConnectorAuthType
import ai.opencode.server.connectors.ConnectorCatalog
import ai.opencode.server.connectors.ConnectorCategory
import ai.opencode.server.connectors.ConnectorConnectInput
import ai.opencode.server.connectors.ConnectorConnectionStatus
import ai.opencode.server.connectors.ConnectorCredentialRecord
import ai.opencode.server.connectors.ConnectorKeys
import ai.opencode.server.connectors.ConnectorSupportStatus
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64

class UniversalConnectorTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun catalogCoversAllTwelveCategoriesAndDeduplicatesYouTube() {
        assertEquals(12, ConnectorCategory.entries.size)
        for (category in ConnectorCategory.entries) {
            val entries = ConnectorCatalog.forCategory(category)
            assertTrue("Category ${category.code} (${category.title}) must not be empty", entries.isNotEmpty())
        }

        val allIds = ConnectorCatalog.all.map { it.id }
        assertEquals("Connector IDs must be strictly deduplicated", allIds.size, allIds.toSet().size)

        val uniqueMcpKeys = ConnectorCatalog.all.map { it.uniqueMcpKey }
        assertEquals("MCP server keys must be unique", uniqueMcpKeys.size, uniqueMcpKeys.toSet().size)

        val youtubeMatches = ConnectorCatalog.all.filter { it.id == "youtube" || it.displayName.equals("YouTube", ignoreCase = true) }
        assertEquals("YouTube must be stored once internally", 1, youtubeMatches.size)
        val youtube = youtubeMatches.single()
        assertTrue(ConnectorCategory.GoogleEcosystem in youtube.allCategories)
        assertTrue(ConnectorCategory.SocialMedia in youtube.allCategories)
        assertTrue(youtube in ConnectorCatalog.forCategory(ConnectorCategory.GoogleEcosystem))
        assertTrue(youtube in ConnectorCatalog.forCategory(ConnectorCategory.SocialMedia))

        val unsupported = ConnectorCatalog.all.filter { it.supportStatus != ConnectorSupportStatus.Available }
        assertTrue(unsupported.isNotEmpty())
        assertTrue(unsupported.all { !it.unsupportedRequirements.isNullOrBlank() })
    }

    @Test
    fun configManagerWritesAtomicallyWithBackupPreservesExistingAndHidesSecrets() {
        val tempRoot = Files.createTempDirectory("redcode-mcp-cfg").toFile()
        try {
            val configDir = File(tempRoot, "ubuntu-rootfs/root/.config/opencode").apply { mkdirs() }
            val existingFile = File(configDir, "opencode.jsonc")
            existingFile.writeText(
                """
                {
                  // Existing user settings & existing MCP entry
                  "theme": "opencode",
                  "mcp": {
                    "custom_local_tool": {
                      "type": "local",
                      "command": ["echo", "ok"],
                      "enabled": true
                    }
                  }
                }
                """.trimIndent(),
            )

            val manager = OpenCodeMcpConfigManager(runtimeBaseDirProvider = { tempRoot })
            val github = ConnectorCatalog.findById("github")!!
            val secretToken = "ghp_super_secret_token_do_not_leak"
            val result = manager.upsertConnector(
                connector = github,
                credential = ConnectorCredentialRecord(
                    connectorId = github.id,
                    authType = ConnectorAuthType.PersonalAccessToken,
                    accessToken = secretToken,
                ),
                financialWritesConfirmed = false,
            )
            assertTrue(result.isSuccess)
            assertTrue(manager.hasBackup())

            val writtenText = manager.writeTargetConfigFile().readText()
            assertFalse("Raw token must never appear in opencode.json", writtenText.contains(secretToken))
            assertTrue("Must reference env var placeholder", writtenText.contains("{env:REDCODE_MCP_GITHUB_TOKEN}"))

            val rootJson = Json.parseToJsonElement(writtenText).jsonObject
            assertEquals("opencode", rootJson["theme"]!!.jsonPrimitive.content)
            val mcp = rootJson["mcp"]!!.jsonObject
            assertTrue("Existing MCP entry must be preserved", "custom_local_tool" in mcp)
            assertTrue("GitHub MCP entry must be registered", github.uniqueMcpKey in mcp)

            // Idempotent re-upsert does not duplicate entries
            val beforeCount = mcp.size
            assertTrue(
                manager.upsertConnector(
                    github,
                    ConnectorCredentialRecord(github.id, ConnectorAuthType.PersonalAccessToken, "ghp_rotated_token"),
                    false,
                ).isSuccess,
            )
            val afterMcp = Json.parseToJsonElement(manager.writeTargetConfigFile().readText()).jsonObject["mcp"]!!.jsonObject
            assertEquals(beforeCount, afterMcp.size)

            // Remove GitHub keeps existing custom_local_tool untouched
            assertTrue(manager.removeConnector("github").isSuccess)
            val removedMcp = Json.parseToJsonElement(manager.writeTargetConfigFile().readText()).jsonObject["mcp"]!!.jsonObject
            assertTrue("custom_local_tool" in removedMcp)
            assertFalse(github.uniqueMcpKey in removedMcp)

            // Rollback restores backup cleanly
            assertTrue(manager.rollbackLastBackup().isSuccess)
            val rolledBackMcp = Json.parseToJsonElement(manager.writeTargetConfigFile().readText()).jsonObject["mcp"]!!.jsonObject
            assertTrue(github.uniqueMcpKey in rolledBackMcp)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun oauthManagerCompletesPkceDcrRefreshRevokeAndRejectsCsrfMismatch() = runBlocking {
        var capturedChallenge: String? = null
        var receivedCodeVerifier: String? = null
        var revokedToken: String? = null
        val client = OkHttpClient()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"

        server.createContext("/.well-known/oauth-authorization-server") { ex ->
            val body = """
                {
                  "authorization_endpoint": "$baseUrl/authorize",
                  "token_endpoint": "$baseUrl/token",
                  "registration_endpoint": "$baseUrl/register",
                  "revocation_endpoint": "$baseUrl/revoke",
                  "scopes_supported": ["read", "write"]
                }
            """.trimIndent()
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        server.createContext("/register") { ex ->
            val body = """{"client_id": "dcr_client_123"}"""
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(201, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        server.createContext("/token") { ex ->
            val form = ex.requestBody.bufferedReader().readText()
            val params = form.split("&").associate { pair ->
                val parts = pair.split("=", limit = 2)
                parts[0] to java.net.URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
            }
            val grantType = params["grant_type"]
            val json = if (grantType == "authorization_code") {
                receivedCodeVerifier = params["code_verifier"]
                val expectedChallenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(receivedCodeVerifier!!.toByteArray(StandardCharsets.US_ASCII)),
                )
                assertEquals("PKCE S256 verifier must match authorize challenge", capturedChallenge, expectedChallenge)
                """{"access_token":"oauth_access_1","refresh_token":"oauth_refresh_1","token_type":"Bearer","expires_in":3600,"scope":"read write"}"""
            } else {
                assertEquals("refresh_token", grantType)
                """{"access_token":"oauth_access_2","refresh_token":"oauth_refresh_2","token_type":"Bearer","expires_in":3600}"""
            }
            val bytes = json.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        server.createContext("/revoke") { ex ->
            revokedToken = ex.requestBody.bufferedReader().readText()
            ex.sendResponseHeaders(200, -1)
            ex.close()
        }

        server.start()
        try {
            val baseConnector = ConnectorCatalog.findById("linear")!!
            val testConnector = baseConnector.copy(
                mcpSpec = null,
                oauthSpec = baseConnector.oauthSpec!!.copy(
                    wellKnownMetadataUrl = "$baseUrl/.well-known/oauth-authorization-server",
                    authorizationEndpoint = "",
                    tokenEndpoint = "",
                    registrationEndpoint = "",
                    revocationEndpoint = "",
                ),
            )

            // 1. Happy path: Discovery + DCR + PKCE + Token Exchange
            val happyOAuth = UniversalOAuthManager(
                httpClient = client,
                browserLauncher = object : OAuthBrowserLauncher {
                    override suspend fun openUrl(url: String) {
                        val uri = URI(url)
                        val query = uri.rawQuery.split("&").associate { pair ->
                            val p = pair.split("=", limit = 2)
                            p[0] to java.net.URLDecoder.decode(p.getOrElse(1) { "" }, "UTF-8")
                        }
                        capturedChallenge = query["code_challenge"]
                        assertEquals("S256", query["code_challenge_method"])
                        val redirect = query["redirect_uri"]!!
                        val state = query["state"]!!
                        client.newCall(
                            Request.Builder().url("$redirect?code=auth_code_xyz&state=$state").get().build(),
                        ).execute().close()
                    }
                },
                timeoutMillis = 5_000L,
                allowInsecureHttpForTests = true,
            )

            val cred = happyOAuth.authenticate(testConnector).getOrThrow()
            assertEquals("oauth_access_1", cred.accessToken)
            assertEquals("oauth_refresh_1", cred.refreshToken)
            assertEquals("dcr_client_123", cred.customClientId)
            assertNotNull(receivedCodeVerifier)

            // Refresh token works
            val refreshed = happyOAuth.refreshTokenIfNeeded(
                cred.copy(expiresAtMillis = 1L),
                nowMillis = 1_000_000L,
            ).getOrThrow()
            assertEquals("oauth_access_2", refreshed.accessToken)

            // Token revocation hits RFC 7009 endpoint
            happyOAuth.revokeToken(refreshed)
            assertTrue(revokedToken?.contains("oauth_refresh_2") == true)

            // 2. CSRF state mismatch rejects cleanly
            val csrfOAuth = UniversalOAuthManager(
                httpClient = client,
                browserLauncher = object : OAuthBrowserLauncher {
                    override suspend fun openUrl(url: String) {
                        val uri = URI(url)
                        val query = uri.rawQuery.split("&").associate { pair ->
                            val p = pair.split("=", limit = 2)
                            p[0] to java.net.URLDecoder.decode(p.getOrElse(1) { "" }, "UTF-8")
                        }
                        val redirect = query["redirect_uri"]!!
                        client.newCall(
                            Request.Builder().url("$redirect?code=auth_code_xyz&state=tampered_state").get().build(),
                        ).execute().close()
                    }
                },
                timeoutMillis = 1_500L,
                allowInsecureHttpForTests = true,
            )
            assertTrue(csrfOAuth.authenticate(testConnector).isFailure)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun marketplaceConnectsVerifiedTokenRejectsInvalidAndDisconnectsSafely() = runBlocking {
        val tempRoot = Files.createTempDirectory("redcode-mcp-mgr").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/user") { ex ->
            val auth = ex.requestHeaders.getFirst("Authorization").orEmpty()
            if (auth == "Bearer valid_pat_123") {
                val bytes = """{"login":"octocat"}""".toByteArray(StandardCharsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            } else {
                val bytes = """{"message":"Bad credentials"}""".toByteArray(StandardCharsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(401, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
        try {
            val sharedStore = SharedStore.inMemory()
            val verifier = ConnectorVerificationClient(allowInsecureHttpForTests = true)
            val github = ConnectorCatalog.findById("github")!!
            val endpoint = "http://127.0.0.1:${server.address.port}/user"

            // Custom verification via loopback URL
            val verifyFail = verifier.verifyConnection(
                github.copy(mcpSpec = github.mcpSpec!!.copy(verificationUrl = endpoint)),
                ConnectorCredentialRecord("github", ConnectorAuthType.PersonalAccessToken, "bad_token"),
            )
            assertTrue("Invalid credentials must be rejected", verifyFail.isFailure)

            val verifyOk = verifier.verifyConnection(
                github.copy(mcpSpec = github.mcpSpec!!.copy(verificationUrl = endpoint)),
                ConnectorCredentialRecord("github", ConnectorAuthType.PersonalAccessToken, "valid_pat_123"),
            )
            assertTrue(verifyOk.isSuccess)
            assertEquals("octocat", verifyOk.getOrThrow().accountLabel)

            val loopbackGithub = github.copy(mcpSpec = github.mcpSpec!!.copy(verificationUrl = endpoint))
            val manager = UniversalConnectorManager(
                storeProvider = { sharedStore },
                runtimeBaseDirProvider = { tempRoot },
                verifierOverride = verifier,
                findConnector = { id -> if (id == "github") loopbackGithub else ConnectorCatalog.findById(id) },
            )
            val stripeBlocked = manager.connect(
                ConnectorConnectInput(
                    connectorId = "stripe",
                    authType = ConnectorAuthType.ApiKey,
                    secretToken = "rk_live_test",
                    confirmFinancialWrites = false,
                ),
            )
            assertTrue(stripeBlocked.isFailure)

            // ComingSoon / Unsupported cannot connect falsely
            val adobeAttempt = manager.connect(
                ConnectorConnectInput(
                    connectorId = "adobe",
                    authType = ConnectorAuthType.OAuth2Pkce,
                ),
            )
            assertTrue(adobeAttempt.isFailure)

            // Invalid token through manager is rejected cleanly
            val invalidConnect = manager.connect(
                ConnectorConnectInput(
                    connectorId = "github",
                    authType = ConnectorAuthType.PersonalAccessToken,
                    secretToken = "bad_token",
                ),
            )
            assertTrue(invalidConnect.isFailure)

            // Valid token connects, registers in opencode.json without raw secret, and populates env map
            val connectedRecord = manager.connect(
                ConnectorConnectInput(
                    connectorId = "github",
                    authType = ConnectorAuthType.PersonalAccessToken,
                    secretToken = "valid_pat_123",
                ),
            ).getOrThrow()
            assertEquals(ConnectorConnectionStatus.Connected, connectedRecord.connectionStatus)
            assertEquals("octocat", connectedRecord.accountLabel)

            val envVars = manager.buildOpenCodeEnvVars()
            assertEquals("valid_pat_123", envVars["REDCODE_MCP_GITHUB_TOKEN"])

            // Clean disconnect leaves Disconnected state and clears secret env var
            val disc = manager.disconnect("github", revokeToken = false)
            assertTrue(disc.isSuccess)
            assertEquals(ConnectorConnectionStatus.Disconnected, manager.state.value.runtimeById["github"]?.connectionStatus)
            assertFalse("REDCODE_MCP_GITHUB_TOKEN" in manager.buildOpenCodeEnvVars())
        } finally {
            server.stop(0)
            tempRoot.deleteRecursively()
        }
    }
}
