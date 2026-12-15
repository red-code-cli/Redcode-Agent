package ai.opencode.server.config

import ai.opencode.core.dependencies.withDependenciesSuspending
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.SharedStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.CustomProviderProtocol
import ai.opencode.server.model.CustomProviderSaveResult
import ai.opencode.server.model.OpenCodeAgentConfig
import ai.opencode.server.model.OpenCodeAgentMode
import ai.opencode.server.model.OpenCodeConfigDocument
import ai.opencode.server.model.OpenCodeCredentialInfo
import ai.opencode.server.model.OpenCodeMcpConfig
import ai.opencode.server.model.OpenCodeMcpTransport
import ai.opencode.server.model.OpenCodePermissionEffect
import ai.opencode.server.model.OpenCodePermissionRule
import ai.opencode.server.model.OpenCodeProviderInfo
import ai.opencode.server.model.ProviderAuthCheckResult
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class OpenCodeConfigManagerTests {
    @get:Rule val isolation = TestIsolationRule()
    @get:Rule val tempDir = TemporaryFolder()

    private val server = OpenCodeServer(url = "http://127.0.0.1:4440", username = "", password = "")

    private fun hostBridgeFor(rootDir: File, onRestart: (() -> Unit)? = null): OpenCodeConfigHostBridge =
        object : OpenCodeConfigHostBridge {
            override fun resolveHostFile(server: OpenCodeServer, serverPath: String): File {
                val rel = serverPath.trimStart('/')
                return File(rootDir, rel)
            }

            override suspend fun restartServer(server: OpenCodeServer): Result<Unit> {
                onRestart?.invoke()
                return Result.success(Unit)
            }
        }

    @Test
    fun mcpCrudPreservesExistingConfigPreventsDuplicatesAndDiscoversRemoteTools() = runTest {
        val runtimeRoot = tempDir.newFolder("rootfs")
        val configServerPath = "/root/.config/opencode/opencode.json"
        val hostFile = File(runtimeRoot, "root/.config/opencode/opencode.json")
        hostFile.parentFile!!.mkdirs()
        hostFile.writeText(
            """
            {
              "${"$"}schema": "https://opencode.ai/config.json",
              "theme": "opencode",
              "mcp": {
                "servers": {
                  "existing-mcp": {
                    "type": "local",
                    "command": ["npx", "-y", "existing-server"]
                  }
                }
              }
            }
            """.trimIndent(),
        )

        val registeredPayloads = mutableListOf<OpenCodeMcpConfig>()
        val deletedNames = mutableListOf<String>()
        val mockMcpServer = MockWebServer()
        mockMcpServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Mcp-Session-Id", "sess-1")
                .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-11-25","capabilities":{}}}"""),
        )
        mockMcpServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"search_docs","description":"Search docs"},{"name":"fetch_item","description":"Fetch item"}]}}"""),
        )
        mockMcpServer.start()

        try {
            val sharedStore = SharedStore.inMemory()
            val manager = LiveOpenCodeConfigManager()
            val docs = listOf(OpenCodeConfigDocument(type = "document", path = configServerPath))

            withDependenciesSuspending({
                this[SharedStore] = sharedStore
                this[OpenCodeConfigHostBridge] = hostBridgeFor(runtimeRoot)
                this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                    configDocuments = { _, _ -> docs },
                    upsertMcpServer = { _, cfg, _ ->
                        registeredPayloads += cfg
                    },
                    removeMcpServer = { _, name, _ ->
                        deletedNames += name
                    },
                    reloadLocation = { _ -> true },
                )
            }) {
                val remoteEntry = OpenCodeMcpConfig(
                    name = "docs-mcp",
                    transport = OpenCodeMcpTransport.Remote,
                    url = mockMcpServer.url("/mcp").toString(),
                    headers = mapOf("Authorization" to "Bearer secret-token-123"),
                    enabled = true,
                )
                val saved = manager.saveMcpServer(server, remoteEntry, isEdit = false).getOrThrow()
                assertEquals(2, saved.mcpServers.size)
                assertTrue(saved.mcpServers.any { it.name == "existing-mcp" })
                val added = saved.mcpServers.first { it.name == "docs-mcp" }
                assertTrue(added.hasStoredSecrets)
                assertEquals("Bearer secret-token-123", added.headers["Authorization"])
                assertEquals(1, registeredPayloads.size)

                val dupResult = manager.saveMcpServer(server, remoteEntry, isEdit = false)
                assertTrue(dupResult.isFailure)

                val disabled = manager.setMcpEnabled(server, "docs-mcp", enabled = false).getOrThrow()
                assertFalse(disabled.mcpServers.first { it.name == "docs-mcp" }.enabled)
                val enabled = manager.setMcpEnabled(server, "docs-mcp", enabled = true).getOrThrow()
                assertTrue(enabled.mcpServers.first { it.name == "docs-mcp" }.enabled)

                val tools = manager.discoverMcpTools(server, added).getOrThrow()
                assertEquals(listOf("search_docs", "fetch_item"), tools.map { it.name })

                assertTrue(hostFile.readText().contains(""""theme": "opencode""""))
                assertTrue(hostFile.readText().contains("existing-mcp"))

                val afterDelete = manager.deleteMcpServer(server, "docs-mcp").getOrThrow()
                assertEquals(listOf("existing-mcp"), afterDelete.mcpServers.map { it.name })
                assertEquals(listOf("docs-mcp"), deletedNames)
            }
        } finally {
            mockMcpServer.shutdown()
        }
    }

    @Test
    fun configWriteRollsBackOnReloadFailureAndRecoversCorruptJson() = runTest {
        val runtimeRoot = tempDir.newFolder("rollback")
        val configServerPath = "/root/.config/opencode/opencode.json"
        val hostFile = File(runtimeRoot, "root/.config/opencode/opencode.json")
        hostFile.parentFile!!.mkdirs()
        val originalJson = """
            {
              "model": "openai/gpt-5",
              "agents": {
                "existing": {
                  "description": "Existing agent",
                  "mode": "primary"
                }
              }
            }
        """.trimIndent()
        hostFile.writeText(originalJson)

        val sharedStore = SharedStore.inMemory()
        val manager = LiveOpenCodeConfigManager()
        val docs = listOf(OpenCodeConfigDocument(type = "document", path = configServerPath))

        withDependenciesSuspending({
            this[SharedStore] = sharedStore
            this[OpenCodeConfigHostBridge] = hostBridgeFor(runtimeRoot)
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                configDocuments = { _, _ -> docs },
                reloadLocation = { _ -> throw OpenCodeClientError("Invalid config syntax") },
            )
        }) {
            val res = manager.saveAgent(
                server = server,
                agent = OpenCodeAgentConfig(
                    id = "broken-agent",
                    name = "broken-agent",
                    mode = OpenCodeAgentMode.Subagent,
                ),
                originalId = null,
                setAsDefault = false,
            )
            assertTrue(res.isFailure)
            assertTrue(hostFile.readText().contains("existing"))
            assertFalse(hostFile.readText().contains("broken-agent"))
        }

        val backupFile = File(hostFile.parentFile, "opencode.json.bak")
        backupFile.writeText(originalJson)
        hostFile.writeText("{ invalid json !!!")

        withDependenciesSuspending({
            this[SharedStore] = sharedStore
            this[OpenCodeConfigHostBridge] = hostBridgeFor(runtimeRoot)
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                configDocuments = { _, _ -> docs },
            )
        }) {
            val loaded = manager.loadState(server).getOrThrow()
            assertTrue(loaded.recoveredFromBackup)
            assertTrue(loaded.agents.any { it.id == "existing" })
            assertTrue(hostFile.readText().contains("openai/gpt-5"))
        }
    }

    @Test
    fun agentCrudSyncsDefaultAgentAndPreservesBuiltInAgents() = runTest {
        val runtimeRoot = tempDir.newFolder("agents")
        val configServerPath = "/root/.config/opencode/opencode.json"
        File(runtimeRoot, "root/.config/opencode").mkdirs()
        val sharedStore = SharedStore.inMemory()
        val manager = LiveOpenCodeConfigManager()
        val docs = listOf(OpenCodeConfigDocument(type = "document", path = configServerPath))

        withDependenciesSuspending({
            this[SharedStore] = sharedStore
            this[OpenCodeConfigHostBridge] = hostBridgeFor(runtimeRoot)
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                configDocuments = { _, _ -> docs },
                allAgents = { _, _ ->
                    listOf(
                        OpenCodeAgentConfig(
                            id = "build",
                            name = "build",
                            description = "Built-in",
                            mode = OpenCodeAgentMode.Primary,
                            isBuiltIn = true,
                        ),
                    )
                },
                reloadLocation = { _ -> true },
            )
        }) {
            val architect = OpenCodeAgentConfig(
                id = "architect",
                name = "architect",
                description = "System architect",
                mode = OpenCodeAgentMode.Primary,
                model = "anthropic/claude-sonnet-4-5",
                system = "Plan before coding.",
                temperature = 0.2,
                permissions = listOf(OpenCodePermissionRule("bash", "*", OpenCodePermissionEffect.Ask)),
            )
            val afterPrimary = manager.saveAgent(server, architect, originalId = null, setAsDefault = true).getOrThrow()
            assertEquals("architect", afterPrimary.defaultAgentID)
            assertEquals("architect", sharedStore.reference(SharedKeys.defaultAgentID).value)
            assertTrue(afterPrimary.agents.any { it.id == "build" })
            assertTrue(afterPrimary.agents.any { it.id == "architect" && it.isDefault })

            val reviewer = OpenCodeAgentConfig(
                id = "reviewer",
                name = "reviewer",
                description = "Code review subagent",
                mode = OpenCodeAgentMode.Subagent,
            )
            val afterSub = manager.saveAgent(server, reviewer, originalId = null, setAsDefault = false).getOrThrow()
            assertEquals(OpenCodeAgentMode.Subagent, afterSub.agents.first { it.id == "reviewer" }.mode)

            val afterDisable = manager.setAgentEnabled(server, "reviewer", enabled = false).getOrThrow()
            assertFalse(afterDisable.agents.first { it.id == "reviewer" }.enabled)

            val afterDelete = manager.deleteAgent(server, "reviewer").getOrThrow()
            assertNull(afterDelete.agents.firstOrNull { it.id == "reviewer" })
            assertNotNull(afterDelete.agents.firstOrNull { it.id == "architect" })
        }
    }

    @Test
    fun providerAuthValidatesInvalidKeyFetchesRealModelsAndDisconnectsOnlyTargetProvider() = runTest {
        val mockApi = MockWebServer()
        mockApi.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"invalid_api_key"}"""))
        mockApi.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"data":[{"id":"gpt-5.2","name":"GPT 5.2","context_length":200000,"capabilities":{"reasoning":true,"temperature":false}}]}"""),
        )
        mockApi.start()

        try {
            val savedCreds = mutableListOf<Pair<String, String>>()
            val deletedCredIds = mutableListOf<String>()
            val reloadCount = AtomicInteger(0)
            val manager = LiveOpenCodeConfigManager()

            withDependenciesSuspending({
                this[SharedStore] = SharedStore.inMemory()
                this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                    providers = { _, _ ->
                        listOf(
                            OpenCodeProviderInfo(
                                id = "openai",
                                integrationID = "openai",
                                name = "OpenAI",
                                baseURL = mockApi.url("/v1").toString().trimEnd('/'),
                            ),
                        )
                    },
                    connectManagedIntegrationKey = { _, id, key, _, _ ->
                        savedCreds += id to key
                    },
                    credentials = { _ ->
                        listOf(
                            OpenCodeCredentialInfo(id = "cred-openai-1", integrationID = "openai", label = "OpenAI"),
                            OpenCodeCredentialInfo(id = "cred-anthropic-1", integrationID = "anthropic", label = "Anthropic"),
                        )
                    },
                    deleteCredential = { _, id ->
                        deletedCredIds += id
                    },
                    reloadLocation = { _ ->
                        reloadCount.incrementAndGet()
                        true
                    },
                )
            }) {
                val invalid = manager.authenticateProviderAndFetchModels(server, "openai", "bad-key")
                assertTrue(invalid is ProviderAuthCheckResult.InvalidKey)
                assertTrue(savedCreds.isEmpty())

                val verified = manager.authenticateProviderAndFetchModels(server, "openai", "sk-valid-key")
                assertTrue(verified is ProviderAuthCheckResult.Verified)
                val models = (verified as ProviderAuthCheckResult.Verified).models
                assertEquals(listOf("gpt-5.2"), models.map { it.modelID })
                assertEquals(200_000, models.first().contextLimit)
                assertEquals(false, models.first().supportsTemperature)
                assertEquals(listOf("openai" to "sk-valid-key"), savedCreds)
                assertEquals(1, reloadCount.get())

                manager.disconnectProvider(server, "openai").getOrThrow()
                assertEquals(listOf("cred-openai-1"), deletedCredIds)
            }
        } finally {
            mockApi.shutdown()
        }
    }

    @Test
    fun customProviderSavesLatestModelsAndSkillsImportZipSafely() = runTest {
        val runtimeRoot = tempDir.newFolder("custom-provider-skills")
        val configServerPath = "/root/.config/redcode/redcode.json"
        val hostConfigFile = File(runtimeRoot, "root/.config/redcode/redcode.json")
        hostConfigFile.parentFile!!.mkdirs()
        hostConfigFile.writeText("{}")
        val docs = listOf(OpenCodeConfigDocument(type = "document", path = configServerPath))

        val mockEndpoint = MockWebServer()
        mockEndpoint.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"data":[{"id":"legacy-v1","created":100},{"id":"latest-v3","created":300},{"id":"mid-v2","created":200}]}""",
            ),
        )
        mockEndpoint.start()
        try {
            val manager = LiveOpenCodeConfigManager()
            val savedCreds = mutableListOf<Pair<String, String>>()
            withDependenciesSuspending({
                this[SharedStore] = SharedStore.inMemory()
                this[OpenCodeConfigHostBridge] = hostBridgeFor(runtimeRoot)
                this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                    configDocuments = { _, _ -> docs },
                    connectManagedIntegrationKey = { _, id, key, _, _ -> savedCreds += id to key },
                    reloadLocation = { _ -> true },
                )
            }) {
                val baseUrl = mockEndpoint.url("/v1").toString()
                val res = manager.saveCustomProvider(
                    server = server,
                    providerId = "myproxy",
                    displayName = "My Proxy",
                    baseUrl = baseUrl,
                    apiKey = "sk-proxy-123",
                    protocol = CustomProviderProtocol.OpenAICompatible,
                    models = emptyList(),
                )
                assertTrue(res is CustomProviderSaveResult.Saved)
                val saved = res as CustomProviderSaveResult.Saved
                assertEquals(listOf("latest-v3", "mid-v2", "legacy-v1"), saved.fetchedModels.map { it.modelID })
                assertEquals(listOf("myproxy" to "sk-proxy-123"), savedCreds)
                val writtenJson = hostConfigFile.readText()
                assertTrue(writtenJson.contains("\"providers\""))
                assertTrue(writtenJson.contains("\"myproxy\""))
                assertTrue(writtenJson.contains("\"latest-v3\""))

                // Custom skill create & Claude-style ZIP import
                val afterSkill = manager.saveCustomSkill(
                    server = server,
                    id = null,
                    name = "Security Review",
                    description = "Audit endpoints",
                    instructions = "## Steps\n1. Check auth",
                ).getOrThrow()
                assertTrue(afterSkill.skills.any { it.id == "security-review" })
                assertTrue(File(runtimeRoot, "root/.config/redcode/skills/security-review/SKILL.md").exists())

                val zipBytes = ByteArrayOutputStream().apply {
                    ZipOutputStream(this).use { zos ->
                        zos.putNextEntry(ZipEntry("claude-audit/SKILL.md"))
                        zos.write("---\nname: claude-audit\ndescription: Audit zip\n---\n\nCheck code.".toByteArray())
                        zos.closeEntry()
                    }
                }.toByteArray()
                val afterZip = manager.importSkillArchive(server, "claude-audit.zip", zipBytes).getOrThrow()
                assertTrue(afterZip.skills.any { it.id == "claude-audit" })

                // Reject zip slip cleanly
                val badZip = ByteArrayOutputStream().apply {
                    ZipOutputStream(this).use { zos ->
                        zos.putNextEntry(ZipEntry("../evil/SKILL.md"))
                        zos.write("x".toByteArray())
                        zos.closeEntry()
                    }
                }.toByteArray()
                assertTrue(manager.importSkillArchive(server, "evil.zip", badZip).isFailure)

                val afterDel = manager.deleteSkill(server, "claude-audit").getOrThrow()
                assertFalse(afterDel.skills.any { it.id == "claude-audit" })
            }
        } finally {
            mockEndpoint.shutdown()
        }
    }
}
